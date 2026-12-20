package de.chriscohnen.islandr.identity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import de.chriscohnen.islandr.audit.AuditService;
import de.chriscohnen.islandr.user.User;
import de.chriscohnen.islandr.user.UserAccessService;
import de.chriscohnen.islandr.user.UserEvents;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A user whose Entra ID account is blocked or deleted loses the VPN too (entra-auto-disable).
 *
 * <p>Before this, Entra only stopped the portal sign-in: the devices kept tunnelling until an
 * admin disabled the person here as well. This asks Microsoft Graph for the status of every
 * enabled Microsoft-linked user and disables the ones it reports blocked or gone, by the same
 * route a manual disable takes ({@link UserAccessService#withdrawPeerAccess}).
 *
 * <p>The rules that keep it from doing harm:
 * <ul>
 *   <li><b>Nothing happens on doubt.</b> A token that cannot be had, a Graph error, a 403 (the
 *       permission was removed) or a malformed answer abort the whole run. An unreachable
 *       Microsoft never means "everyone is gone".</li>
 *   <li><b>A mass block is not applied.</b> When five or more accounts, and more than half of
 *       those checked, come back blocked at once, that is a broken setup far more often than a
 *       mass dismissal; the run records it and changes nothing.</li>
 *   <li><b>Only an account looked up by object id can count as deleted.</b> A user not yet seen
 *       since the sync arrived is found by e-mail address instead; no match there may be a changed
 *       address, so that user is left alone, and a match stores the object id for next time.</li>
 *   <li><b>Re-enabled in Entra is not re-enabled here.</b> The sync only ever switches off.</li>
 * </ul>
 *
 * <p>The HTTP calls run outside any transaction: SQLite takes the write lock for the whole of one,
 * and Graph can be slow.
 */
@ApplicationScoped
public class EntraAccountSync {

    private static final Logger LOG = Logger.getLogger(EntraAccountSync.class);
    public static final String SYSTEM_ACTOR = "system:entra-sync";

    public static final String OK = "ok";
    public static final String FAILED = "failed";
    public static final String BLOCKED = "blocked";

    private static final String GRAPH = "https://graph.microsoft.com/v1.0";
    /** Graph accepts 20 requests in one {@code $batch}. */
    private static final int BATCH_SIZE = 20;
    private static final int MASS_BLOCK_MIN = 5;

    private static final ObjectMapper JSON = new ObjectMapper();

    @Inject HttpFetcher http;
    @Inject ClientAuth clientAuth;
    @Inject UserAccessService access;
    @Inject UserEvents events;
    @Inject AuditService audit;

    /** What one run found. {@code status} is {@link #OK}, {@link #FAILED} or {@link #BLOCKED}. */
    public record Result(String status, String message, int checked, int disabled) {}

    /** One user to look up. {@code objectId} is null for a user not seen since the sync arrived. */
    private record Candidate(String userId, String name, String email, String objectId) {}

    /** What Graph said about one candidate. {@code resolvedObjectId} is set by an e-mail lookup. */
    private record Verdict(Candidate candidate, boolean disable, String reason, String resolvedObjectId) {}

    /** Whether the sync is switched on and has what it needs to run. */
    public boolean configured() {
        return QuarkusTransaction.requiringNew().call(() -> {
            OidcProvider p = OidcProvider.findById(OidcProvider.MICROSOFT);
            return usable(p);
        });
    }

    /** Whether a scheduled run is due now. */
    public boolean due(Instant now) {
        return QuarkusTransaction.requiringNew().call(() -> {
            OidcProvider p = OidcProvider.findById(OidcProvider.MICROSOFT);
            if (!usable(p)) return false;
            return p.lastSyncAt == null
                    || !p.lastSyncAt.plusSeconds(60L * Math.max(1, p.syncIntervalMinutes)).isAfter(now);
        });
    }

    /** Runs one comparison and records how it went. Returns null when the sync is not set up. */
    public Result run() {
        OidcProvider config = QuarkusTransaction.requiringNew().call(() -> {
            OidcProvider p = OidcProvider.findById(OidcProvider.MICROSOFT);
            if (!usable(p)) return null;
            OidcProvider copy = new OidcProvider();
            copy.providerKey = p.providerKey;
            copy.tenantId = p.tenantId;
            copy.clientId = p.clientId;
            copy.clientSecret = p.clientSecret;
            // A detached copy for use outside the transaction; never persisted. The key stays sealed.
            copy.authMethod = p.authMethod;
            copy.certPem = p.certPem;
            copy.certKeyPem = p.certKeyPem;
            return copy;
        });
        if (config == null) return null;

        Result result;
        try {
            result = compare(config);
        } catch (RuntimeException | java.io.IOException e) {
            LOG.warnf("Entra account sync failed: %s", e.getMessage());
            result = new Result(FAILED, "Could not compare accounts: " + e.getMessage(), 0, 0);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            result = new Result(FAILED, "Interrupted", 0, 0);
        }
        record(result);
        return result;
    }

    private Result compare(OidcProvider config) throws java.io.IOException, InterruptedException {
        List<Candidate> candidates = QuarkusTransaction.requiringNew().call(() -> {
            List<Candidate> out = new ArrayList<>();
            for (User u : User.<User>list("oidcProvider = ?1 and enabled = true and oidcCustomProviderId is null",
                    OidcProvider.MICROSOFT)) {
                out.add(new Candidate(u.id, u.name, u.email, u.oidcObjectId));
            }
            return out;
        });
        if (candidates.isEmpty()) return new Result(OK, "No Microsoft-linked users to check.", 0, 0);

        String token = token(config);
        List<Verdict> verdicts = new ArrayList<>();
        for (int from = 0; from < candidates.size(); from += BATCH_SIZE) {
            verdicts.addAll(askGraph(token, candidates.subList(from, Math.min(from + BATCH_SIZE, candidates.size()))));
        }

        List<Verdict> toDisable = verdicts.stream().filter(Verdict::disable).toList();
        if (toDisable.size() >= MASS_BLOCK_MIN && toDisable.size() * 2 > verdicts.size()) {
            String message = toDisable.size() + " of " + verdicts.size() + " accounts came back blocked or deleted"
                    + " at once. Nothing was changed: that looks like a setup problem, not a dismissal.";
            QuarkusTransaction.requiringNew().run(() -> audit.logEvent(SYSTEM_ACTOR, "user.entra_sync_blocked",
                    "OidcProvider:" + OidcProvider.MICROSOFT,
                    Map.of("reported", String.valueOf(toDisable.size()), "checked", String.valueOf(verdicts.size()))));
            return new Result(BLOCKED, message, verdicts.size(), 0);
        }

        int disabled = QuarkusTransaction.requiringNew().call(() -> apply(verdicts));
        String message = disabled == 0
                ? "All " + verdicts.size() + " accounts are in order."
                : disabled + " account(s) switched off.";
        return new Result(OK, message, verdicts.size(), disabled);
    }

    // -- Graph ----------------------------------------------------------------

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
                return new Verdict(c, !enabled, enabled ? null : "account blocked", null);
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
        if (!found.isArray() || found.size() != 1) return new Verdict(c, false, null, null);
        JsonNode account = found.get(0);
        String id = account.path("id").asText(null);
        boolean enabled = !account.path("accountEnabled").isBoolean() || account.path("accountEnabled").booleanValue();
        return new Verdict(c, !enabled, enabled ? null : "account blocked", id);
    }

    private static String lookupFilter(String email) {
        String quoted = email.replace("'", "''");
        return "userPrincipalName eq '" + quoted + "' or mail eq '" + quoted + "'";
    }

    // -- applying --------------------------------------------------------------

    private int apply(List<Verdict> verdicts) {
        int disabled = 0;
        for (Verdict v : verdicts) {
            User u = User.findById(v.candidate().userId());
            if (u == null) continue;
            if (v.resolvedObjectId() != null && u.oidcObjectId == null) u.oidcObjectId = v.resolvedObjectId();
            if (!v.disable() || !u.enabled) continue;

            u.enabled = false;
            audit.logEvent(SYSTEM_ACTOR, "user.disable", "User:" + u.name + " (" + u.id + ")",
                    Map.of("via", "entra-sync", "reason", v.reason()));
            events.enabledChanged(u, SYSTEM_ACTOR, UserEvents.SOURCE_OIDC);
            access.withdrawPeerAccess(u.id);
            disabled++;
        }
        return disabled;
    }

    private void record(Result r) {
        QuarkusTransaction.requiringNew().run(() -> {
            OidcProvider p = OidcProvider.findById(OidcProvider.MICROSOFT);
            if (p == null) return;
            p.lastSyncAt = Instant.now();
            p.lastSyncStatus = r.status();
            p.lastSyncMessage = r.message() == null ? null : r.message().substring(0, Math.min(500, r.message().length()));
            p.lastSyncDisabled = r.disabled();
        });
    }

    private static boolean usable(OidcProvider p) {
        return p != null && p.syncAccountStatus
                && !isBlank(p.tenantId) && !isBlank(p.clientId) && ClientAuth.hasCredential(p);
    }

    private static boolean isBlank(String s) { return s == null || s.isBlank(); }

    private static String enc(String s) {
        return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
