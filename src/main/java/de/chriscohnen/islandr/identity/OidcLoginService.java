package de.chriscohnen.islandr.identity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.chriscohnen.islandr.audit.AuditService;
import de.chriscohnen.islandr.auth.Session;
import de.chriscohnen.islandr.auth.SessionService;
import de.chriscohnen.islandr.settings.SettingsService;
import de.chriscohnen.islandr.user.User;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * End-to-end OIDC login orchestration. Avoids quarkus-oidc deliberately so
 * provider config can live in the DB (GUI-editable) — see ADR / PRD §Identity.
 *
 * <p>State CSRF protection: the {@code state} param is a random 32-byte token
 * also stored in an HttpOnly cookie. On callback, the two must match.
 */
@ApplicationScoped
public class OidcLoginService {

    private static final org.jboss.logging.Logger LOG = org.jboss.logging.Logger.getLogger(OidcLoginService.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    @Inject OidcProviderRegistry registry;
    @Inject ClientAuth clientAuth;
    @Inject IdTokenVerifier idTokens;
    @Inject AvatarFetcher avatars;
    @Inject SessionService sessions;
    @Inject HttpFetcher http;
    @Inject SettingsService settings;
    @Inject AuditService audit;
    @Inject de.chriscohnen.islandr.user.UserEvents userEvents;

    // Lazily initialised — see SessionService for the same native-image reason.
    private volatile SecureRandom rng;

    /** @param cookieValue what the browser must hand back on the callback:
     *         {@code <state>.<nonce>.<code_verifier>}, kept in an HttpOnly cookie. */
    public record AuthorizeRedirect(String url, String cookieValue) {}

    public AuthorizeRedirect buildAuthorizeUrl(String providerKey, String redirectUri) {
        ResolvedOidcProvider p = enabledOrThrow(providerKey);
        String state = randomToken();
        String nonce = randomToken();
        String verifier = randomToken();
        Map<String, String> params = new LinkedHashMap<>();
        params.put("client_id", p.clientId());
        params.put("response_type", "code");
        params.put("redirect_uri", redirectUri);
        params.put("response_mode", "query");
        params.put("scope", p.scopes());
        params.put("state", state);
        params.put("nonce", nonce);
        params.put("code_challenge", pkceChallenge(verifier));
        params.put("code_challenge_method", "S256");
        return new AuthorizeRedirect(p.endpoints().authorize() + "?" + encodeQuery(params),
                state + "." + nonce + "." + verifier);
    }

    /**
     * Full callback handling. The session record returned is already persisted.
     * Throws {@link BadRequestException} when state mismatches, code missing,
     * or the email domain is not on the provider's allowlist.
     *
     * <p>The provider is asked before and after the transaction, never inside it: a slow
     * answer would otherwise make every other change on the hub wait for this login.
     */
    public Session handleCallback(String providerKey, String code, String state,
                                  String cookieValue, String redirectUri) {
        // <state>.<nonce>.<code_verifier>, written by buildAuthorizeUrl. A cookie of
        // any other shape (a login started before this check existed, or a forged
        // one) is no login: start again.
        String[] parts = cookieValue == null ? new String[0] : cookieValue.split("\\.", -1);
        if (state == null || parts.length != 3 || !constantTimeEquals(state, parts[0])) {
            throw new BadRequestException("state mismatch (CSRF protection)");
        }
        String nonce = parts[1];
        String codeVerifier = parts[2];
        if (code == null || code.isBlank()) throw new BadRequestException("missing authorization code");

        ResolvedOidcProvider p = enabledOrThrow(providerKey);

        TokenResponse tokens = exchangeCode(p, code, redirectUri, codeVerifier);
        IdTokenVerifier.Claims claims = idTokens.verify(tokens.idToken(), p);
        // Binds the ID token to this browser's login attempt (replay / token injection).
        String tokenNonce = claims.raw() == null ? null : claims.raw().path("nonce").asText(null);
        if (tokenNonce == null || !constantTimeEquals(nonce, tokenNonce)) {
            throw new BadRequestException("ID-Token nonce mismatch");
        }
        if (claims.email() == null || claims.email().isBlank()) {
            throw new BadRequestException("ID-Token has no email claim — cannot identify user");
        }
        if (!domainAllowed(p, claims.email())) {
            throw new BadRequestException("email domain not in allowlist for " + p.key());
        }

        Session s = QuarkusTransaction.joiningExisting().call(() -> signIn(p, claims));
        try {
            cacheAvatar(p, s.userId, claims, tokens.accessToken());
        } catch (RuntimeException e) {
            LOG.warnf("photo of user %s not updated: %s", s.userId, e.getMessage());
        }
        return s;
    }

    private Session signIn(ResolvedOidcProvider p, IdTokenVerifier.Claims claims) {
        // Treat null as true — null can occur on rows created before V17 migration
        boolean autoProvision = settings.get().oidcAutoProvision;
        UpsertResult upsert = upsertUser(p, claims, autoProvision);
        User u = upsert.user();
        // The OIDC path never checked this at all: a disabled user could sign
        // in here even though the local-password path refused them, and after
        // #53 the same is true of an expired access window. The IdP only
        // proves who they are, not that Islandr still grants them access.
        if (!u.accessAllowedAt(java.time.Instant.now())) {
            throw new ForbiddenException("access for this account is disabled or has expired");
        }
        Session s = sessions.create(p.kind(), u.name, u.id, p.isCustom() ? p.key() : null);

        // Auto-provisioning a fresh org user is a privileged event — the
        // domain allowlist (or the IdP consent setup) just opened a new
        // account into Islandr. Log it before the login row so the timeline
        // reads "user provisioned, then logged in".
        if (upsert.provisioned()) {
            audit.logCreate(claims.email(), "user.provision_oidc", "User:" + u.id,
                    java.util.Map.of(
                            "name", u.name,
                            "email", u.email,
                            "oidcProvider", p.key(),
                            "oidcSubject", u.oidcSubject));
        }
        audit.logEvent(claims.email(), "auth.login_oidc", "Session:" + claims.email() + " (" + s.id + ")",
                java.util.Map.of("provider", p.key(), "userId", u.id));
        return s;
    }

    record UpsertResult(User user, boolean provisioned) {}

    // -- helpers ------------------------------------------------------------

    private ResolvedOidcProvider enabledOrThrow(String key) {
        ResolvedOidcProvider p = registry.find(key).orElseThrow(
                () -> new BadRequestException("unknown provider: " + key));
        if (!p.enabled()) throw new BadRequestException("provider not enabled: " + key);
        if (p.clientId() == null || !clientAuth.hasCredential(p)) {
            throw new BadRequestException("provider missing credentials: " + key);
        }
        return p;
    }

    record TokenResponse(String idToken, String accessToken) {}

    private TokenResponse exchangeCode(ResolvedOidcProvider p, String code, String redirectUri, String codeVerifier) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("code", code);
        form.put("redirect_uri", redirectUri);
        form.put("code_verifier", codeVerifier);
        form.put("client_id", p.clientId());
        form.putAll(clientAuth.fields(p, p.endpoints().token()));
        try {
            HttpFetcher.Response r = http.postForm(p.endpoints().token(), form, null);
            if (r.status() != 200) {
                throw new IllegalStateException("token exchange failed: HTTP " + r.status() + " — " + r.text());
            }
            JsonNode body = JSON.readTree(r.body());
            String idToken = body.path("id_token").asText(null);
            String accessToken = body.path("access_token").asText(null);
            if (idToken == null) throw new IllegalStateException("token response missing id_token");
            return new TokenResponse(idToken, accessToken);
        } catch (java.io.IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("token endpoint unreachable: " + ex.getMessage(), ex);
        }
    }

    private UpsertResult upsertUser(ResolvedOidcProvider p, IdTokenVerifier.Claims claims, boolean autoProvision) {
        // First try (provider, subject[, customProviderId]) — stable across
        // email changes in the IdP. "custom" alone doesn't disambiguate
        // between two different admin-configured IdPs, so that lookup is
        // additionally scoped to which one (p.key()).
        User u = p.isCustom()
                ? User.findByOidc(p.kind(), claims.subject(), p.key())
                : User.findByOidc(p.kind(), claims.subject());
        boolean provisioned = false;
        boolean emailTrusted = emailTrusted(p, claims);
        if (u == null) {
            // Fallback: an admin-created local user with this email gets linked
            // on first OIDC login — but only on a confirmed address, and only
            // an account not linked yet (oidc-email-link-verified). Otherwise
            // anyone able to register that address at the provider would take
            // the account over, and a second provider login could re-point an
            // existing link at itself.
            User byEmail = User.find("email", claims.email()).firstResult();
            if (byEmail != null) {
                if (!emailTrusted) {
                    throw new BadRequestException("the identity provider has not confirmed the e-mail address "
                            + claims.email() + " — an account with it exists, but it is not linked on an "
                            + "unconfirmed address");
                }
                if (byEmail.oidcSubject != null) {
                    throw new BadRequestException("the account for " + claims.email()
                            + " is already linked to another sign-in and is not re-linked automatically");
                }
                u = byEmail;
                u.oidcProvider = p.kind();
                u.oidcSubject = claims.subject();
                u.oidcCustomProviderId = p.isCustom() ? p.key() : null;
            }
        }
        if (u == null && !autoProvision) {
            throw new BadRequestException("no account found for " + claims.email()
                    + " — sign-up is disabled; an admin must create the account first");
        }
        if (u == null && !emailTrusted) {
            // The domain allowlist the caller checked looked at this address —
            // a claimed one. Provisioning on it would let anyone with an
            // account at the provider mint an Islandr account in any domain.
            throw new BadRequestException("the identity provider has not confirmed the e-mail address "
                    + claims.email() + " — no account is created on an unconfirmed address");
        }
        if (u == null) {
            // Auto-provision new user. Domain allowlist was already enforced by caller.
            u = User.createNew(displayName(claims), claims.email());
            u.oidcProvider = p.kind();
            u.oidcSubject = claims.subject();
            u.oidcCustomProviderId = p.isCustom() ? p.key() : null;
            u.preferredLocale = claims.locale();
            u.persist();
            provisioned = true;
            userEvents.created(u, "oidc:" + p.key(), de.chriscohnen.islandr.user.UserEvents.SOURCE_OIDC);
        } else {
            java.util.List<String> changed = new java.util.ArrayList<>();
            // Keep display name fresh if the IdP one differs.
            String fresh = displayName(claims);
            if (fresh != null && !fresh.equals(u.name)) { u.name = fresh; changed.add("name"); }
            // Adopt a changed address only if it is confirmed and nobody else
            // has it: two accounts must never share one e-mail, or the next
            // e-mail lookup picks whichever comes first.
            if (!claims.email().equals(u.email) && emailTrusted) {
                final String userId = u.id;
                boolean taken = User.count("email = ?1 and id <> ?2", claims.email(), userId) > 0;
                if (taken) {
                    LOG.warnf("OIDC login for user %s reports %s, which another account has — keeping %s",
                            userId, claims.email(), u.email);
                } else {
                    u.email = claims.email();
                    changed.add("email");
                }
            }
            // Only seed locale from IdP if the user has no stored preference yet.
            if (u.preferredLocale == null && claims.locale() != null) {
                u.preferredLocale = claims.locale();
            }
            userEvents.updated(u, "oidc:" + p.key(), de.chriscohnen.islandr.user.UserEvents.SOURCE_OIDC, changed);
        }
        // Graph finds an account by its object id, not by the per-app sign-in subject
        // (entra-auto-disable). Microsoft puts it in the ID token as `oid`.
        if (p.isMicrosoft() && claims.raw() != null) {
            String oid = claims.raw().path("oid").asText(null);
            if (oid != null && !oid.isBlank() && !oid.equals(u.oidcObjectId)) u.oidcObjectId = oid;
        }
        return new UpsertResult(u, provisioned);
    }

    /**
     * Whether the login's e-mail address may link or create an account.
     * Microsoft sends no {@code email_verified}; its issuer is checked against
     * the configured tenant, so the address comes from a directory this hub's
     * admin chose to trust. Google and custom providers must say
     * {@code email_verified: true} — a missing claim counts as unconfirmed.
     */
    static boolean emailTrusted(ResolvedOidcProvider p, IdTokenVerifier.Claims claims) {
        return p.isMicrosoft() || claims.emailVerified();
    }

    private void cacheAvatar(ResolvedOidcProvider p, String userId, IdTokenVerifier.Claims claims, String accessToken) {
        // Precedence: if the Gravatar toggle is on AND the user has a Gravatar
        // for this email, that wins over the IdP picture. Reason: users
        // actively curate Gravatar (it's "my public face"), while OIDC photos
        // are often a forgotten Workspace upload. If no Gravatar, fall back
        // to the OIDC-provided photo (MS Graph or Google).
        AvatarFetcher.Avatar a = null;
        String source = null;
        if (settings.get().gravatarEnabled) {
            a = avatars.fetchGravatar(claims.email());
            if (a != null) source = "gravatar";
        }
        if (a == null) {
            if (p.isMicrosoft()) {
                a = avatars.fetchMicrosoft(accessToken);
            } else {
                // Google/custom: try the ID-Token's picture claim first; if
                // missing, fall back to the userinfo endpoint (some Workspace
                // setups — and plenty of generic OIDC providers — expose
                // 'picture' only via userinfo, not directly in the token).
                a = avatars.fetchByUrl(claims.pictureUrl());
                if (a == null && p.endpoints().userInfo() != null) {
                    String pic = avatars.fetchUserinfoPictureUrl(p.endpoints().userInfo(), accessToken);
                    if (pic != null) a = avatars.fetchByUrl(pic);
                }
            }
            if (a != null) source = "oidc";
        }
        AvatarFetcher.Avatar found = a;
        String from = source;
        QuarkusTransaction.joiningExisting().run(() -> storeAvatar(userId, found, from));
    }

    private void storeAvatar(String userId, AvatarFetcher.Avatar a, String source) {
        User u = User.findById(userId);
        if (u == null) return;
        if (a == null) {
            // Neither source returned bytes. If we previously had a Gravatar
            // cached and Gravatar just went away (deleted), clear the cache
            // so the frontend falls back to initials rather than showing a
            // stale photo. Don't touch an OIDC-sourced cache — that one
            // wasn't supposed to be refreshed by this branch anyway.
            if ("gravatar".equals(u.avatarSource) && settings.get().gravatarEnabled) {
                u.avatarBytes = null;
                u.avatarContentType = null;
                u.avatarEtag = null;
                u.avatarFetchedAt = null;
                u.avatarSource = null;
            }
            return;
        }
        // Unchanged content from the same source — skip the write. (source
        // is non-null in this branch because we only ever set `a` together
        // with `source` above, but make it explicit so static analysis agrees.)
        String src = source == null ? "oidc" : source;
        if (u.avatarEtag != null && u.avatarEtag.equals(a.etag()) && src.equals(u.avatarSource)) return;
        u.avatarBytes = a.bytes();
        u.avatarContentType = a.contentType();
        u.avatarEtag = a.etag();
        u.avatarFetchedAt = Instant.now();
        u.avatarSource = src;
    }

    private static String displayName(IdTokenVerifier.Claims c) {
        if (c.name() != null && !c.name().isBlank()) return c.name();
        return c.email();
    }

    private boolean domainAllowed(ResolvedOidcProvider p, String email) {
        // Empty allowlist = "trust whatever the OAuth consent screen lets through".
        // The real first-line filter is the IdP's own consent setup itself:
        // Workspace 'Internal' or explicit test-users for Gmail-family deployments
        // (and the equivalent org/app assignment on Okta/Auth0/Keycloak, etc.)
        // already block unwanted accounts before the callback ever fires. The
        // allowlist is a second, email-domain-based layer for setups that span
        // multiple domains and want to further restrict.
        if (p.allowedDomains() == null || p.allowedDomains().isBlank()) return true;
        int at = email.indexOf('@');
        if (at < 0) return false;
        String domain = email.substring(at + 1).toLowerCase(Locale.ROOT);
        return Arrays.asList(p.allowedDomains().toLowerCase(Locale.ROOT).split(",")).contains(domain);
    }

    private String randomToken() {
        byte[] buf = new byte[32];
        rng().nextBytes(buf);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }

    private SecureRandom rng() {
        SecureRandom r = rng;
        if (r == null) {
            synchronized (this) {
                r = rng;
                if (r == null) {
                    r = new SecureRandom();
                    rng = r;
                }
            }
        }
        return r;
    }

    /** PKCE S256: base64url(SHA-256(verifier)), RFC 7636. */
    static String pkceChallenge(String verifier) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(d);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        return java.security.MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String encodeQuery(Map<String, String> params) {
        StringBuilder sb = new StringBuilder();
        params.forEach((k, v) -> {
            if (sb.length() > 0) sb.append('&');
            sb.append(URLEncoder.encode(k, StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(v == null ? "" : v, StandardCharsets.UTF_8));
        });
        return sb.toString();
    }
}
