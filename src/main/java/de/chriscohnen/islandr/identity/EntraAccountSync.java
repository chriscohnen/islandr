package de.chriscohnen.islandr.identity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import de.chriscohnen.islandr.user.User;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The comparison with Entra ID (entra-auto-disable): asks Microsoft Graph for the status of every
 * enabled Microsoft-linked user. The rules are in {@link AccountSync}; one is special to Entra:
 * <b>only an account looked up by object id can count as deleted.</b> A user not yet seen since the
 * sync arrived is found by e-mail address instead; no match there may be a changed address, so that
 * user is left alone, and a match stores the object id for next time.
 */
@ApplicationScoped
public class EntraAccountSync extends AccountSync<OidcProvider> {

    private static final String GRAPH = "https://graph.microsoft.com/v1.0";
    /** Graph accepts 20 requests in one {@code $batch}. */
    private static final int BATCH_SIZE = 20;

    private static final ObjectMapper JSON = new ObjectMapper();

    @Inject HttpFetcher http;
    @Inject ClientAuth clientAuth;

    @Override protected String provider() { return OidcProvider.MICROSOFT; }
    @Override protected String providerName() { return "Entra"; }
    @Override protected String via() { return "entra-sync"; }

    /** A detached copy for use outside the transaction; never persisted. The key stays sealed. */
    @Override
    protected OidcProvider accessTo(OidcProvider p) {
        if (isBlank(p.tenantId) || isBlank(p.clientId) || !ClientAuth.hasCredential(p)) return null;
        OidcProvider copy = new OidcProvider();
        copy.providerKey = p.providerKey;
        copy.tenantId = p.tenantId;
        copy.clientId = p.clientId;
        copy.clientSecret = p.clientSecret;
        copy.authMethod = p.authMethod;
        copy.certPem = p.certPem;
        copy.certKeyPem = p.certKeyPem;
        return copy;
    }

    @Override
    protected List<Candidate> candidates() {
        return User.<User>list("oidcProvider = ?1 and enabled = true and oidcCustomProviderId is null", OidcProvider.MICROSOFT)
                .stream().map(u -> new Candidate(u.id, u.email, u.oidcObjectId, true)).toList();
    }

    @Override
    protected List<Verdict> ask(OidcProvider config, List<Candidate> candidates) throws java.io.IOException, InterruptedException {
        String token = token(config);
        List<Verdict> verdicts = new ArrayList<>();
        for (int from = 0; from < candidates.size(); from += BATCH_SIZE) {
            verdicts.addAll(askGraph(token, candidates.subList(from, Math.min(from + BATCH_SIZE, candidates.size()))));
        }
        return verdicts;
    }

    private String token(OidcProvider config) throws java.io.IOException, InterruptedException {
        String tokenUrl = "https://login.microsoftonline.com/" + enc(config.tenantId.trim()) + "/oauth2/v2.0/token";
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "client_credentials");
        form.put("client_id", config.clientId.trim());
        form.putAll(clientAuth.fields(config, tokenUrl));
        form.put("scope", "https://graph.microsoft.com/.default");
        HttpFetcher.Response r = http.postForm(tokenUrl, form, Map.of());
        if (r.status() != 200) {
            String code = MicrosoftConfigCheck.codeIn(r.text());
            throw new IllegalStateException("Microsoft refused the app's token request (HTTP " + r.status()
                    + (code == null ? "" : ", " + code) + ")");
        }
        String token = JSON.readTree(r.text()).path("access_token").asText(null);
        if (token == null || token.isBlank()) throw new IllegalStateException("Microsoft sent no access token");
        return token;
    }

    private List<Verdict> askGraph(String token, List<Candidate> batch) throws java.io.IOException, InterruptedException {
        ObjectNode body = JSON.createObjectNode();
        ArrayNode requests = body.putArray("requests");
        Map<String, Candidate> byId = new LinkedHashMap<>();
        for (Candidate c : batch) {
            byId.put(c.userId(), c);
            ObjectNode req = requests.addObject();
            req.put("id", c.userId());
            req.put("method", "GET");
            req.put("url", c.objectId() != null
                    ? "/users/" + enc(c.objectId()) + "?$select=id,accountEnabled"
                    : "/users?$select=id,accountEnabled&$filter=" + enc(lookupFilter(c.email())));
        }
        HttpFetcher.Response r = http.postBody(GRAPH + "/$batch", JSON.writeValueAsBytes(body), "application/json",
                Map.of("Authorization", "Bearer " + token, "Accept", "application/json"));
        if (r.status() != 200) {
            throw new IllegalStateException("Microsoft Graph answered HTTP " + r.status()
                    + (r.status() == 401 || r.status() == 403 ? " — is the permission User.Read.All granted?" : ""));
        }
        JsonNode responses = JSON.readTree(r.text()).path("responses");
        if (!responses.isArray()) throw new IllegalStateException("Microsoft Graph sent an unexpected answer");

        Map<String, Verdict> verdicts = new LinkedHashMap<>();
        for (JsonNode item : responses) {
            Candidate c = byId.get(item.path("id").asText());
            if (c == null) continue;
            verdicts.put(c.userId(), verdict(c, item.path("status").asInt(), item.path("body")));
        }
        if (verdicts.size() != batch.size()) {
            throw new IllegalStateException("Microsoft Graph left " + (batch.size() - verdicts.size())
                    + " of " + batch.size() + " accounts unanswered");
        }
        return new ArrayList<>(verdicts.values());
    }

    private static Verdict verdict(Candidate c, int status, JsonNode body) {
        if (c.objectId() != null) {
            if (status == 200 && body.path("accountEnabled").isBoolean()) {
                boolean enabled = body.path("accountEnabled").booleanValue();
                return new Verdict(c, true, enabled ? null : "account blocked", null);
            }
            if (status == 404) return new Verdict(c, true, "account deleted", null);
            throw new IllegalStateException("Microsoft Graph answered HTTP " + status + " for an account"
                    + (status == 403 ? " — is the permission User.Read.All granted?" : ""));
        }
        // Found by address: no match may be a changed address, so it never disables.
        if (status != 200) {
            throw new IllegalStateException("Microsoft Graph answered HTTP " + status + " for an account lookup"
                    + (status == 403 ? " — is the permission User.Read.All granted?" : ""));
        }
        JsonNode found = body.path("value");
        if (!found.isArray() || found.size() != 1) return Verdict.notFound(c);
        JsonNode account = found.get(0);
        String id = account.path("id").asText(null);
        boolean enabled = !account.path("accountEnabled").isBoolean() || account.path("accountEnabled").booleanValue();
        return new Verdict(c, true, enabled ? null : "account blocked", id);
    }

    private static String lookupFilter(String email) {
        String quoted = email.replace("'", "''");
        return "userPrincipalName eq '" + quoted + "' or mail eq '" + quoted + "'";
    }

    private static String enc(String s) {
        return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
