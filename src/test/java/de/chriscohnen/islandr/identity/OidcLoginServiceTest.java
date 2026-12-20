package de.chriscohnen.islandr.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.chriscohnen.islandr.auth.Session;
import de.chriscohnen.islandr.user.User;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests the OIDC code-exchange + verify + user-upsert + avatar-cache pipeline.
 * The HTTP layer is replaced by FakeHttpFetcher; signing keys come from TestJwt.
 */
@QuarkusTest
class OidcLoginServiceTest {

    static final String TENANT = "11111111-2222-3333-4444-555555555555";
    static final String MS_CLIENT = "ms-client-id";
    static final String GOOGLE_CLIENT = "google-client-id";
    static final String REDIRECT_URI = "http://localhost:8080/api/v1/auth/oidc/microsoft/callback";

    @Inject OidcLoginService oidc;
    @Inject de.chriscohnen.islandr.webhook.WebhookService webhookSvc;
    @Inject FakeHttpFetcher http;
    @Inject OidcProviderService providers;
    @Inject EntraCertificateService certificates;
    @Inject de.chriscohnen.islandr.settings.SettingsService settingsSvc;

    private static int kidCounter;
    private TestJwt msJwt;
    private TestJwt googleJwt;

    @BeforeEach
    void resetAndConfigureProviders() {
        http.reset();
        // Unique kids per test — the JwksCache is app-scoped and keyed by (url, kid),
        // so reusing the same kid across tests would let an earlier test's public key
        // verify a later test's token signed with a different private key.
        kidCounter++;
        msJwt = new TestJwt("ms-test-kid-" + kidCounter);
        googleJwt = new TestJwt("google-test-kid-" + kidCounter);
        // Reset enabled state explicitly — singleton DB state survives between
        // tests and the new mutual-exclusion rule means activating one disables
        // the other, so we can't rely on activation order.
        disable("microsoft");
        disable("google");
        ensureAutoProvisionEnabled();
        configureMicrosoft();
        configureGoogle();
        http.stubJson(
                "https://login.microsoftonline.com/" + TENANT + "/discovery/v2.0/keys",
                200, msJwt.jwksJson());
        http.stubJson(
                "https://www.googleapis.com/oauth2/v3/certs",
                200, googleJwt.jwksJson());
    }

    @Test
    void callback_microsoft_happyPath_createsUserAndCachesGraphPhoto() {
        enable("microsoft");
        String idToken = msJwt.signIdToken(TestJwt.microsoftClaims(
                TENANT, MS_CLIENT, "ms-sub-1", "alice@firma.de", "Alice"));
        stubTokenExchange("https://login.microsoftonline.com/" + TENANT + "/oauth2/v2.0/token",
                idToken, "ms-access-token");
        http.stub("https://graph.microsoft.com/v1.0/me/photo/$value",
                200, new byte[] { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 1, 2, 3 },
                Map.of("content-type", "image/jpeg"));

        String state = "state-xyz";
        Session s = oidc.handleCallback("microsoft", "code-abc", state, state + ".test-nonce.test-verifier", REDIRECT_URI);

        assertThat(s.id).isNotBlank();
        assertThat(s.provider).isEqualTo("microsoft");
        assertThat(s.expiresAt).isAfter(Instant.now());

        User u = readUser(s.userId);
        assertThat(u).isNotNull();
        assertThat(u.email).isEqualTo("alice@firma.de");
        assertThat(u.oidcProvider).isEqualTo("microsoft");
        assertThat(u.oidcSubject).isEqualTo("ms-sub-1");
        assertThat(u.avatarBytes).hasSize(6);
        assertThat(u.avatarContentType).isEqualTo("image/jpeg");
    }

    @Test
    void callback_microsoft_storesTheObjectId_soTheAccountStatusCanBeLookedUp() {
        enable("microsoft");
        java.util.Map<String, Object> claims = TestJwt.microsoftClaims(
                TENANT, MS_CLIENT, "ms-sub-oid", "dora@firma.de", "Dora");
        claims.put("oid", "44444444-4444-4444-4444-444444444444");
        stubTokenExchange("https://login.microsoftonline.com/" + TENANT + "/oauth2/v2.0/token",
                msJwt.signIdToken(claims), "ms-access-token");
        http.stub("https://graph.microsoft.com/v1.0/me/photo/$value", 404, new byte[0], null);

        Session s = oidc.handleCallback("microsoft", "code-oid", "st", "st.test-nonce.test-verifier", REDIRECT_URI);

        assertThat(readUser(s.userId).oidcObjectId).isEqualTo("44444444-4444-4444-4444-444444444444");
    }

    @Test
    void callback_microsoft_noPhotoFromGraph_userStillCreated() {
        enable("microsoft");
        String idToken = msJwt.signIdToken(TestJwt.microsoftClaims(
                TENANT, MS_CLIENT, "ms-sub-2", "bob@firma.de", "Bob"));
        stubTokenExchange("https://login.microsoftonline.com/" + TENANT + "/oauth2/v2.0/token",
                idToken, "ms-access-token");
        http.stub("https://graph.microsoft.com/v1.0/me/photo/$value", 404, new byte[0], null);

        Session s = oidc.handleCallback("microsoft", "code-2", "st", "st.test-nonce.test-verifier", REDIRECT_URI);
        User u = readUser(s.userId);
        assertThat(u.avatarBytes).isNull();
    }

    /** A PNG signature plus four bytes. Since oidc-avatar-ssrf-xss a fetched
     *  avatar is kept only if its bytes are an image, so stubs carry a real
     *  header rather than arbitrary bytes. */
    private static final byte[] PICTURE_PNG =
            { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 1, 2, 3, 4 };

    /** oidc-avatar-ssrf-xss, end to end: a picture claim pointing inside the
     *  hub's reach still logs the user in — the avatar is best-effort — but
     *  the hub never requests that address. */
    @Test
    void callback_pictureClaimPointingInside_isNotFetched_userStillLogsIn() {
        enable("google");
        String pictureUrl = "https://10.8.0.1:8443/api/v1/settings";
        String idToken = googleJwt.signIdToken(TestJwt.googleClaims(
                GOOGLE_CLIENT, "google-sub-ssrf", "mallory@firma.de", "Mallory", pictureUrl));
        stubTokenExchange("https://oauth2.googleapis.com/token", idToken, "g-access-token");
        http.stub(pictureUrl, 200, PICTURE_PNG, Map.of("content-type", "image/png"));

        Session s = oidc.handleCallback("google", "code-ssrf", "st", "st.test-nonce.test-verifier",
                "http://localhost:8080/api/v1/auth/oidc/google/callback");

        assertThat(s.id).isNotBlank();
        assertThat(readUser(s.userId).avatarBytes).isNull();
        assertThat(FakeHttpFetcher.calls).noneMatch(c -> c.url().startsWith("https://10.8.0.1"));
    }

    @Test
    void callback_google_happyPath_fetchesPictureFromUrl() {
        enable("google");
        String pictureUrl = "https://lh3.googleusercontent.com/a/photo123";
        String idToken = googleJwt.signIdToken(TestJwt.googleClaims(
                GOOGLE_CLIENT, "google-sub-1", "carol@firma.de", "Carol", pictureUrl));
        stubTokenExchange("https://oauth2.googleapis.com/token", idToken, "g-access-token");
        http.stub(pictureUrl, 200, PICTURE_PNG, Map.of("content-type", "image/png"));

        Session s = oidc.handleCallback("google", "code-g1", "st", "st.test-nonce.test-verifier",
                "http://localhost:8080/api/v1/auth/oidc/google/callback");

        User u = readUser(s.userId);
        assertThat(u.oidcProvider).isEqualTo("google");
        assertThat(u.avatarContentType).isEqualTo("image/png");
        assertThat(u.avatarBytes).hasSize(PICTURE_PNG.length);
    }

    @Test
    void callback_google_gravatarEnabled_prefersGravatarOverIdpPicture() {
        // With the gravatar toggle on, an OIDC user with a Gravatar should
        // get the Gravatar bytes (not the Google picture). Users curate
        // Gravatar deliberately; the Workspace photo is often stale.
        setGravatarEnabled(true);
        enable("google");
        String pictureUrl = "https://lh3.googleusercontent.com/a/photo-google";
        String idToken = googleJwt.signIdToken(TestJwt.googleClaims(
                GOOGLE_CLIENT, "google-sub-grav", "dave@firma.de", "Dave", pictureUrl));
        stubTokenExchange("https://oauth2.googleapis.com/token", idToken, "g-access-token");
        // Google's picture is PICTURE_PNG; Gravatar's is 9 bytes. We
        // assert on the size so we know which source wrote the cache.
        http.stub(pictureUrl, 200, PICTURE_PNG, Map.of("content-type", "image/png"));
        // md5("dave@firma.de") — Gravatar URL the AvatarFetcher will call.
        String gravatarUrl = "https://www.gravatar.com/avatar/"
                + de.chriscohnen.islandr.identity.AvatarFetcher.md5Hex("dave@firma.de") + "?s=200&d=404";
        http.stub(gravatarUrl, 200, new byte[] { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 9, 9, 9, 9, 9, 9 },
                Map.of("content-type", "image/jpeg"));

        Session s = oidc.handleCallback("google", "code-grav", "st", "st.test-nonce.test-verifier",
                "http://localhost:8080/api/v1/auth/oidc/google/callback");

        User u = readUser(s.userId);
        assertThat(u.avatarBytes).hasSize(9);
        assertThat(u.avatarSource).isEqualTo("gravatar");
    }

    @Test
    void callback_google_gravatarEnabledButNoGravatar_fallsBackToIdpPicture() {
        // Toggle on but Gravatar returns 404 → OIDC picture should still cache.
        setGravatarEnabled(true);
        enable("google");
        String pictureUrl = "https://lh3.googleusercontent.com/a/photo-fallback";
        String idToken = googleJwt.signIdToken(TestJwt.googleClaims(
                GOOGLE_CLIENT, "google-sub-fb", "erin@firma.de", "Erin", pictureUrl));
        stubTokenExchange("https://oauth2.googleapis.com/token", idToken, "g-access-token");
        http.stub(pictureUrl, 200, PICTURE_PNG, Map.of("content-type", "image/png"));
        String gravatarUrl = "https://www.gravatar.com/avatar/"
                + de.chriscohnen.islandr.identity.AvatarFetcher.md5Hex("erin@firma.de") + "?s=200&d=404";
        http.stub(gravatarUrl, 404, new byte[0], null);

        Session s = oidc.handleCallback("google", "code-fb", "st", "st.test-nonce.test-verifier",
                "http://localhost:8080/api/v1/auth/oidc/google/callback");

        User u = readUser(s.userId);
        assertThat(u.avatarBytes).hasSize(PICTURE_PNG.length);
        assertThat(u.avatarSource).isEqualTo("oidc");
    }

    @Test
    void callback_emailDomainNotAllowed_rejected() {
        enable("microsoft");
        String idToken = msJwt.signIdToken(TestJwt.microsoftClaims(
                TENANT, MS_CLIENT, "ms-sub-bad", "eve@evil.com", "Eve"));
        stubTokenExchange("https://login.microsoftonline.com/" + TENANT + "/oauth2/v2.0/token",
                idToken, "ms-access-token");

        assertThatThrownBy(() -> oidc.handleCallback("microsoft", "c", "s", "s.test-nonce.test-verifier", REDIRECT_URI))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("allowlist");
    }

    @Test
    void callback_emptyAllowlist_acceptsAnyDomain() {
        // Family-Gmail style: operator leaves allowedDomains blank and relies
        // on the Google consent screen (External + test-users) to gate logins.
        // Backend must NOT add an extra email-domain filter in that case.
        clearMicrosoftAllowlist();
        enable("microsoft");
        String idToken = msJwt.signIdToken(TestJwt.microsoftClaims(
                TENANT, MS_CLIENT, "ms-sub-anyone", "anyone@whatever.example", "Anyone"));
        stubTokenExchange("https://login.microsoftonline.com/" + TENANT + "/oauth2/v2.0/token",
                idToken, "ms-access-token");
        http.stub("https://graph.microsoft.com/v1.0/me/photo/$value", 404, new byte[0], null);

        Session s = oidc.handleCallback("microsoft", "c", "s", "s.test-nonce.test-verifier", REDIRECT_URI);
        User u = readUser(s.userId);
        assertThat(u.email).isEqualTo("anyone@whatever.example");
    }

    @Test
    void callback_stateMismatch_rejected() {
        assertThatThrownBy(() -> oidc.handleCallback("microsoft", "c", "state-a", "state-b.test-nonce.test-verifier", REDIRECT_URI))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("state mismatch");
    }

    @Test
    void callback_disabledProvider_rejected() {
        // BeforeEach configures credentials but leaves microsoft disabled.
        assertThatThrownBy(() -> oidc.handleCallback("microsoft", "c", "s", "s.test-nonce.test-verifier", REDIRECT_URI))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("not enabled");
    }

    @Test
    void buildAuthorizeUrl_includesRequiredParams() {
        enable("microsoft");
        OidcLoginService.AuthorizeRedirect a = oidc.buildAuthorizeUrl("microsoft", REDIRECT_URI);
        assertThat(a.url())
                .startsWith("https://login.microsoftonline.com/" + TENANT + "/oauth2/v2.0/authorize?")
                .contains("client_id=" + MS_CLIENT)
                .contains("response_type=code")
                .contains("state=")
                .contains("scope=");
        assertThat(a.cookieValue()).isNotBlank();
    }

    // -- oidc-nonce-pkce ------------------------------------------------------

    @Test
    void buildAuthorizeUrl_carriesNonceAndPkceS256Challenge() throws Exception {
        enable("microsoft");
        OidcLoginService.AuthorizeRedirect a = oidc.buildAuthorizeUrl("microsoft", REDIRECT_URI);

        String[] parts = a.cookieValue().split("\\.");
        assertThat(parts).hasSize(3);
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(parts[2].getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        String challenge = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        assertThat(a.url())
                .contains("state=" + parts[0])
                .contains("nonce=" + parts[1])
                .contains("code_challenge=" + challenge)
                .contains("code_challenge_method=S256");
    }

    @Test
    void callback_microsoftWithACertificate_sendsAnAssertionInsteadOfTheSecret() {
        enable("microsoft");
        String tokenUrl = "https://login.microsoftonline.com/" + TENANT + "/oauth2/v2.0/token";
        stubTokenExchange(tokenUrl, msJwt.signIdToken(TestJwt.microsoftClaims(
                TENANT, MS_CLIENT, "ms-sub-cert", "cert@firma.de", "Cora")), "tok");
        certificates.generate();
        certificates.setAuthMethod("certificate");
        try {
            oidc.handleCallback("microsoft", "c", "s", "s.test-nonce.v", REDIRECT_URI);

            assertThat(FakeHttpFetcher.calls).anySatisfy(c -> {
                assertThat(c.url()).isEqualTo(tokenUrl);
                assertThat(c.form()).containsKey("client_assertion")
                        .containsEntry("client_assertion_type", ClientAuth.ASSERTION_TYPE)
                        .doesNotContainKey("client_secret")
                        .containsEntry("code_verifier", "v");
            });
        } finally {
            clearCertificate();
        }
    }

    @Transactional
    void clearCertificate() {
        OidcProvider p = OidcProvider.findById(OidcProvider.MICROSOFT);
        p.authMethod = OidcProvider.AUTH_SECRET;
        p.certPem = null;
        p.certKeyPem = null;
        p.certNotAfter = null;
    }

    @Test
    void callback_tokenRequestCarriesTheCodeVerifier() {
        enable("microsoft");
        String tokenUrl = "https://login.microsoftonline.com/" + TENANT + "/oauth2/v2.0/token";
        stubTokenExchange(tokenUrl, msJwt.signIdToken(TestJwt.microsoftClaims(
                TENANT, MS_CLIENT, "ms-sub-pkce", "pkce@firma.de", "Pia")), "tok");

        oidc.handleCallback("microsoft", "c", "s", "s.test-nonce.the-verifier", REDIRECT_URI);

        assertThat(FakeHttpFetcher.calls).anySatisfy(c -> {
            assertThat(c.url()).isEqualTo(tokenUrl);
            assertThat(c.form()).containsEntry("code_verifier", "the-verifier");
        });
    }

    @Test
    void callback_idTokenWithWrongNonce_rejected() {
        enable("microsoft");
        java.util.Map<String, Object> claims = TestJwt.microsoftClaims(TENANT, MS_CLIENT, "sub-n1", "n1@firma.de", "N");
        claims.put("nonce", "somebody-elses-nonce");
        stubTokenExchange("https://login.microsoftonline.com/" + TENANT + "/oauth2/v2.0/token",
                msJwt.signIdToken(claims), "tok");

        assertThatThrownBy(() -> oidc.handleCallback("microsoft", "c", "s", "s.test-nonce.v", REDIRECT_URI))
                .isInstanceOf(jakarta.ws.rs.BadRequestException.class)
                .hasMessageContaining("nonce");
    }

    @Test
    void callback_idTokenWithoutNonce_rejected() {
        enable("microsoft");
        java.util.Map<String, Object> claims = TestJwt.microsoftClaims(TENANT, MS_CLIENT, "sub-n2", "n2@firma.de", "N");
        claims.remove("nonce");
        stubTokenExchange("https://login.microsoftonline.com/" + TENANT + "/oauth2/v2.0/token",
                msJwt.signIdToken(claims), "tok");

        assertThatThrownBy(() -> oidc.handleCallback("microsoft", "c", "s", "s.test-nonce.v", REDIRECT_URI))
                .isInstanceOf(jakarta.ws.rs.BadRequestException.class)
                .hasMessageContaining("nonce");
    }

    @Test
    void callback_cookieWithoutNonceAndVerifier_rejected() {
        enable("microsoft");
        assertThatThrownBy(() -> oidc.handleCallback("microsoft", "c", "s", "s", REDIRECT_URI))
                .isInstanceOf(jakarta.ws.rs.BadRequestException.class);
    }

    @Test
    void callback_existingLocalUserSameEmail_linkedToOidc() {
        enable("microsoft");
        createLocalUser("Dan Local", "dan@firma.de");
        String idToken = msJwt.signIdToken(TestJwt.microsoftClaims(
                TENANT, MS_CLIENT, "ms-sub-dan", "dan@firma.de", "Dan Microsoft"));
        stubTokenExchange("https://login.microsoftonline.com/" + TENANT + "/oauth2/v2.0/token",
                idToken, "ms-access-token");
        http.stub("https://graph.microsoft.com/v1.0/me/photo/$value", 404, new byte[0], null);

        Session s = oidc.handleCallback("microsoft", "c", "s", "s.test-nonce.test-verifier", REDIRECT_URI);
        User u = readUser(s.userId);
        assertThat(u.oidcSubject).isEqualTo("ms-sub-dan");
        assertThat(u.name).isEqualTo("Dan Microsoft");  // refreshed from token
    }

    // -- webhook-user-events ----------------------------------------------------

    private String userHookUrl;

    private void subscribeToUserEvents() {
        de.chriscohnen.islandr.webhook.WebhookTestCleanup.deleteAllWebhooks();
        userHookUrl = "https://hook.example.com/oidc-users-" + System.nanoTime();
        io.quarkus.narayana.jta.QuarkusTransaction.requiringNew().run(() ->
                webhookSvc.create(new de.chriscohnen.islandr.webhook.WebhookDto.CreateRequest(userHookUrl, null,
                        de.chriscohnen.islandr.webhook.WebhookEventType.ALL, null, null, null, null), "admin"));
        http.postBodyStub(userHookUrl, 200, "ok", null);
    }

    private java.util.List<String> userHookBodies() {
        return http.calls.stream().filter(c -> c.url().equals(userHookUrl)).map(c -> c.rawBodyText()).toList();
    }

    private void awaitUserHook(int n) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline && userHookBodies().size() < n) Thread.sleep(50);
    }

    private void msLogin(String sub, String email, String name) {
        String idToken = msJwt.signIdToken(TestJwt.microsoftClaims(TENANT, MS_CLIENT, sub, email, name));
        stubTokenExchange("https://login.microsoftonline.com/" + TENANT + "/oauth2/v2.0/token",
                idToken, "ms-access-token");
        http.stub("https://graph.microsoft.com/v1.0/me/photo/$value", 404, new byte[0], null);
        oidc.handleCallback("microsoft", "c", "s", "s.test-nonce.test-verifier", REDIRECT_URI);
    }

    @Test
    void userEvents_firstLoginCreates_plainLoginIsSilent_renameUpdates() throws Exception {
        enable("microsoft");
        subscribeToUserEvents();
        try {
            msLogin("ms-sub-hook", "hook@firma.de", "Hook One");
            awaitUserHook(1);
            assertThat(userHookBodies()).hasSize(1);
            assertThat(userHookBodies().get(0)).contains("\"user.created\"").contains("\"source\":\"oidc\"")
                    .contains("hook@firma.de");

            msLogin("ms-sub-hook", "hook@firma.de", "Hook One");   // nothing changed
            Thread.sleep(300);
            assertThat(userHookBodies()).hasSize(1);

            msLogin("ms-sub-hook", "hook@firma.de", "Hook Renamed");
            awaitUserHook(2);
            assertThat(userHookBodies().get(1)).contains("\"user.updated\"").contains("\"changedFields\":[\"name\"]");
        } finally {
            de.chriscohnen.islandr.webhook.WebhookTestCleanup.deleteAllWebhooks();
        }
    }

    // -- oidc-email-link-verified ---------------------------------------------
    // An identity provider says which e-mail address a login has. Unless it
    // also says the address is confirmed, anyone who can register with it at
    // that provider (self-run Keycloak, Auth0 without verification) could
    // take over the Islandr account that has it — an admin's included.

    private String googleToken(String sub, String email, Object emailVerified) {
        java.util.Map<String, Object> c = TestJwt.googleClaims(GOOGLE_CLIENT, sub, email, "Someone", null);
        if (emailVerified == null) c.remove("email_verified"); else c.put("email_verified", emailVerified);
        return googleJwt.signIdToken(c);
    }

    private Session googleLogin(String idToken) {
        stubTokenExchange("https://oauth2.googleapis.com/token", idToken, "g-access-token");
        return oidc.handleCallback("google", "code", "st", "st.test-nonce.test-verifier",
                "http://localhost:8080/api/v1/auth/oidc/google/callback");
    }

    @Test
    void anUnconfirmedEmail_doesNotLinkAnExistingAccount() {
        enable("google");
        createLocalUser("Admin Local", "admin-unverified@firma.de");

        assertThatThrownBy(() -> googleLogin(googleToken("attacker-sub-1", "admin-unverified@firma.de", null)))
                .isInstanceOf(jakarta.ws.rs.BadRequestException.class)
                .hasMessageContaining("not confirmed");

        assertThat(findUserByEmail("admin-unverified@firma.de").oidcSubject).isNull();
    }

    @Test
    void anEmailMarkedUnverified_doesNotLinkEither() {
        enable("google");
        createLocalUser("Admin Local", "admin-false@firma.de");

        assertThatThrownBy(() -> googleLogin(googleToken("attacker-sub-2", "admin-false@firma.de", false)))
                .isInstanceOf(jakarta.ws.rs.BadRequestException.class);

        assertThat(findUserByEmail("admin-false@firma.de").oidcSubject).isNull();
    }

    /** Some providers send the claim as a string. "true" counts; nothing else does. */
    @Test
    void aConfirmedEmailAsString_links() {
        enable("google");
        createLocalUser("Fay Local", "fay@firma.de");

        Session s = googleLogin(googleToken("google-sub-fay", "fay@firma.de", "true"));

        assertThat(readUser(s.userId).oidcSubject).isEqualTo("google-sub-fay");
    }

    @Test
    void aConfirmedEmail_ofAnAccountLinkedToSomeoneElse_isRefused_andTheLinkStays() {
        enable("google");
        createLinkedUser("Gus", "gus@firma.de", "google", "google-sub-gus-original");

        assertThatThrownBy(() -> googleLogin(googleToken("google-sub-gus-other", "gus@firma.de", true)))
                .isInstanceOf(jakarta.ws.rs.BadRequestException.class)
                .hasMessageContaining("already linked");

        assertThat(findUserByEmail("gus@firma.de").oidcSubject).isEqualTo("google-sub-gus-original");
    }

    /** Microsoft sends no email_verified. The tenant binding carries it: the
     *  issuer is checked against the configured tenant, so the address comes
     *  from a directory this hub's admin chose to trust. */
    @Test
    void microsoftWithoutTheClaim_stillLinksAnUnlinkedAccount() {
        enable("microsoft");
        createLocalUser("Hal Local", "hal@firma.de");
        String idToken = msJwt.signIdToken(TestJwt.microsoftClaims(
                TENANT, MS_CLIENT, "ms-sub-hal", "hal@firma.de", "Hal"));
        stubTokenExchange("https://login.microsoftonline.com/" + TENANT + "/oauth2/v2.0/token",
                idToken, "ms-access-token");
        http.stub("https://graph.microsoft.com/v1.0/me/photo/$value", 404, new byte[0], null);

        Session s = oidc.handleCallback("microsoft", "c", "s", "s.test-nonce.test-verifier", REDIRECT_URI);

        assertThat(readUser(s.userId).oidcSubject).isEqualTo("ms-sub-hal");
    }

    @Test
    void anUnconfirmedEmail_doesNotProvisionAnAccount() {
        enable("google");
        ensureAutoProvisionEnabled();

        assertThatThrownBy(() -> googleLogin(googleToken("google-sub-new", "nobody-yet@firma.de", null)))
                .isInstanceOf(jakarta.ws.rs.BadRequestException.class);

        assertThat(findUserByEmail("nobody-yet@firma.de")).isNull();
    }

    /** A linked user whose provider now reports another user's address keeps
     *  their own — two accounts never end up sharing one e-mail. */
    @Test
    void aLinkedUser_doesNotTakeOverAnotherUsersEmail() {
        enable("google");
        createLocalUser("Ida", "ida@firma.de");
        createLinkedUser("Jon", "jon@firma.de", "google", "google-sub-jon");

        Session s = googleLogin(googleToken("google-sub-jon", "ida@firma.de", true));

        assertThat(readUser(s.userId).email).isEqualTo("jon@firma.de");
        assertThat(findUserByEmail("ida@firma.de").name).isEqualTo("Ida");
    }

    /** The provider switch, done the intended way: an admin releases the old
     *  link (DELETE /users/{id}/oidc-link, here as its effect), and the next
     *  login on a confirmed address takes the account over legitimately. */
    @Test
    void afterTheLinkIsReleased_aConfirmedLoginLinksTheAccountAgain() {
        enable("google");
        createLinkedUser("Kim", "kim@firma.de", "google", "google-sub-kim-old");
        releaseLink("kim@firma.de");

        Session s = googleLogin(googleToken("google-sub-kim-new", "kim@firma.de", true));

        assertThat(readUser(s.userId).oidcSubject).isEqualTo("google-sub-kim-new");
    }

    @Transactional
    void releaseLink(String email) {
        User u = User.find("email", email).firstResult();
        u.oidcProvider = null;
        u.oidcSubject = null;
        u.oidcCustomProviderId = null;
    }

    // -- helpers --------------------------------------------------------------

    // Provider-Credentials werden im BeforeEach gesetzt, aber NICHT aktiviert.
    // Tests aktivieren genau den Provider, den sie brauchen — das Backend
    // erzwingt jetzt mutual exclusion (nur einer enabled=true gleichzeitig).
    @Transactional
    void configureMicrosoft() {
        providers.update("microsoft", new OidcProviderDto.UpdateRequest(
                null, MS_CLIENT, "ms-secret", TENANT, "firma.de"), "test");
    }

    @Transactional
    void clearMicrosoftAllowlist() {
        // Empty string in the DTO is treated as "set to empty" by OidcProviderService
        // (normaliseDomains turns blank into null). That's the family-Gmail setup.
        providers.update("microsoft", new OidcProviderDto.UpdateRequest(
                null, null, null, null, ""), "test");
    }

    @Transactional
    void configureGoogle() {
        providers.update("google", new OidcProviderDto.UpdateRequest(
                null, GOOGLE_CLIENT, "g-secret", null, "firma.de"), "test");
    }

    @Transactional
    void enable(String key) {
        providers.update(key, new OidcProviderDto.UpdateRequest(
                true, null, null, null, null), "test");
    }

    @Transactional
    void disable(String key) {
        providers.update(key, new OidcProviderDto.UpdateRequest(
                false, null, null, null, null), "test");
    }

    @Transactional
    void ensureAutoProvisionEnabled() {
        settingsSvc.get().oidcAutoProvision = true;
    }

    @Transactional
    void setGravatarEnabled(boolean enabled) {
        // Bypass the DTO (which would force re-validating all WG fields)
        // and tweak the singleton row directly.
        de.chriscohnen.islandr.settings.Settings s = settingsSvc.get();
        s.gravatarEnabled = enabled;
    }

    @Transactional
    void disableMicrosoft() {
        providers.update("microsoft", new OidcProviderDto.UpdateRequest(
                false, null, null, null, null), "test");
    }

    @Transactional
    void createLocalUser(String name, String email) {
        User u = User.createNew(name, email);
        u.persist();
    }

    @Transactional
    void createLinkedUser(String name, String email, String provider, String subject) {
        User u = User.createNew(name, email);
        u.oidcProvider = provider;
        u.oidcSubject = subject;
        u.persist();
    }

    @Transactional
    User findUserByEmail(String email) {
        return User.find("email", email).firstResult();
    }

    @Transactional
    User readUser(String id) {
        return User.findById(id);
    }

    private void stubTokenExchange(String tokenUrl, String idToken, String accessToken) {
        try {
            String body = new ObjectMapper().writeValueAsString(
                    Map.of("id_token", idToken, "access_token", accessToken, "token_type", "Bearer"));
            http.postFormStub(tokenUrl, 200, body, null);
        } catch (Exception ex) { throw new IllegalStateException(ex); }
    }
}
