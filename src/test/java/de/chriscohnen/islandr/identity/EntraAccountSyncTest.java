package de.chriscohnen.islandr.identity;

import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.user.User;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

/**
 * entra-auto-disable: an account blocked or deleted in Entra ID is switched off here, with its
 * devices — and nothing is switched off on doubt. Microsoft is answered by {@link FakeHttpFetcher};
 * what is asserted is what the sync does with each kind of answer.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class EntraAccountSyncTest {

    private static final String TENANT = "33333333-3333-3333-3333-333333333333";
    private static final String TOKEN_URL = "https://login.microsoftonline.com/" + TENANT + "/oauth2/v2.0/token";
    private static final String BATCH_URL = "https://graph.microsoft.com/v1.0/$batch";

    @Inject EntraAccountSync sync;
    @Inject FakeHttpFetcher http;
    @Inject EntraCertificateService certificates;

    private final List<String> created = new ArrayList<>();
    private boolean enabledBefore;

    @BeforeEach
    void setUp() {
        http.reset();
        http.postFormStub(TOKEN_URL, 200, "{\"access_token\":\"graph-token\"}", null);
        QuarkusTransaction.requiringNew().run(() -> {
            // Microsoft-linked users left over from other test classes would be asked about too.
            User.update("oidcProvider = null, oidcObjectId = null where oidcProvider = 'microsoft'");
            OidcProvider p = OidcProvider.findById(OidcProvider.MICROSOFT);
            p.tenantId = TENANT;
            p.clientId = "client";
            p.clientSecret = "secret";
            enabledBefore = p.enabled;
            p.enabled = true;
            p.syncAccountStatus = true;
            p.syncIntervalMinutes = 5;
            p.lastSyncAt = null;
            p.lastSyncStatus = null;
            p.lastSyncMessage = null;
            p.lastSyncDisabled = 0;
        });
    }

    @AfterEach
    void tearDown() {
        for (String id : created) given().when().delete("/api/v1/users/" + id);
        created.clear();
        QuarkusTransaction.requiringNew().run(() -> {
            OidcProvider p = OidcProvider.findById(OidcProvider.MICROSOFT);
            p.syncAccountStatus = false;
            p.enabled = enabledBefore;
            p.tenantId = null;
            p.clientId = null;
            p.clientSecret = null;
        });
    }

    /** A user linked to Microsoft; {@code objectId} null means not seen since the sync arrived. */
    private String linkedUser(String objectId) {
        String id = given().contentType("application/json")
                .body("{ \"name\": \"Entra Test\", \"email\": \"entra-%s@example.com\" }".formatted(UUID.randomUUID()))
                .when().post("/api/v1/users").then().statusCode(201).extract().path("id");
        created.add(id);
        QuarkusTransaction.requiringNew().run(() -> {
            User u = User.findById(id);
            u.oidcProvider = "microsoft";
            u.oidcSubject = "sub-" + id;
            u.oidcObjectId = objectId;
        });
        return id;
    }

    private String peerOf(String userId) {
        String ip = given().when().get("/api/v1/peers/next-ip").then().statusCode(200).extract().path("assignedIp");
        return given().contentType("application/json")
                .body("{ \"name\": \"laptop\", \"assignedIp\": \"%s\" }".formatted(ip))
                .when().post("/api/v1/users/" + userId + "/peers")
                .then().statusCode(201).extract().path("peer.id");
    }

    /**
     * Graph's answer to the batch: {@code perUser} gives status and body for the named users, every
     * other Microsoft-linked user is an enabled account. One body fits both lookup shapes (by object
     * id and by e-mail address).
     */
    private void graphAnswers(Map<String, String> perUser) {
        List<String> parts = new ArrayList<>();
        List<User> all = QuarkusTransaction.requiringNew().call(() -> User.<User>list("oidcProvider = 'microsoft'"));
        for (User u : all) {
            String answer = perUser.getOrDefault(u.id, "200|{\"accountEnabled\":true,\"value\":[]}");
            String[] split = answer.split("\\|", 2);
            parts.add("{\"id\":\"%s\",\"status\":%s,\"body\":%s}".formatted(u.id, split[0], split[1]));
        }
        http.postBodyStub(BATCH_URL, 200, "{\"responses\":[" + String.join(",", parts) + "]}", null);
    }

    private static String blocked() { return "200|{\"accountEnabled\":false}"; }

    private boolean enabled(String userId) {
        return given().when().get("/api/v1/users/" + userId).then().statusCode(200).extract().path("enabled");
    }

    @Test
    void aBlockedAccount_isDisabled_withItsDevices() {
        String blockedUser = linkedUser("oid-blocked");
        String fine = linkedUser("oid-fine");
        String peer = peerOf(blockedUser);
        graphAnswers(Map.of(blockedUser, blocked()));

        EntraAccountSync.Result r = sync.run();

        assertThat(r.status()).isEqualTo("ok");
        assertThat(r.disabled()).isEqualTo(1);
        assertThat(enabled(blockedUser)).isFalse();
        assertThat(enabled(fine)).isTrue();
        given().when().get("/api/v1/peers/" + peer).then().statusCode(200).body("enabled", equalTo(false));
    }

    @Test
    void aDeletedAccount_isDisabled() {
        String gone = linkedUser("oid-gone");
        graphAnswers(Map.of(gone, "404|{\"error\":{\"code\":\"Request_ResourceNotFound\"}}"));

        assertThat(sync.run().disabled()).isEqualTo(1);
        assertThat(enabled(gone)).isFalse();
    }

    @Test
    void anAccountFoundByAddress_storesItsObjectId_andIsNeverDisabledForBeingAbsent() {
        String found = linkedUser(null);
        String absent = linkedUser(null);
        graphAnswers(Map.of(
                found, "200|{\"value\":[{\"id\":\"oid-found\",\"accountEnabled\":true}]}",
                absent, "200|{\"value\":[]}"));

        EntraAccountSync.Result r = sync.run();

        assertThat(r.status()).isEqualTo("ok");
        assertThat(r.disabled()).isZero();
        assertThat(enabled(absent)).isTrue();
        String stored = QuarkusTransaction.requiringNew().call(() -> ((User) User.findById(found)).oidcObjectId);
        assertThat(stored).isEqualTo("oid-found");
    }

    @Test
    void anAccountFoundByAddress_butBlocked_isDisabled() {
        String user = linkedUser(null);
        graphAnswers(Map.of(user, "200|{\"value\":[{\"id\":\"oid-x\",\"accountEnabled\":false}]}"));

        assertThat(sync.run().disabled()).isEqualTo(1);
        assertThat(enabled(user)).isFalse();
    }

    @Test
    void aRefusedLookup_changesNothing_andSaysWhy() {
        String blockedUser = linkedUser("oid-blocked");
        String refused = linkedUser("oid-refused");
        graphAnswers(Map.of(blockedUser, blocked(), refused, "403|{\"error\":{\"code\":\"Authorization_RequestDenied\"}}"));

        EntraAccountSync.Result r = sync.run();

        assertThat(r.status()).isEqualTo("failed");
        assertThat(r.message()).contains("User.Read.All");
        assertThat(enabled(blockedUser)).isTrue();
    }

    @Test
    void anUnreachableGraph_changesNothing() {
        String user = linkedUser("oid-a");
        // no batch stub: the fake answers 404 to the whole request
        EntraAccountSync.Result r = sync.run();

        assertThat(r.status()).isEqualTo("failed");
        assertThat(enabled(user)).isTrue();
    }

    @Test
    void withACertificate_theTokenRequestCarriesAnAssertionAndNoSecret() {
        QuarkusTransaction.requiringNew().run(() -> {
            OidcProvider p = OidcProvider.findById(OidcProvider.MICROSOFT);
            p.clientSecret = null;
        });
        certificates.generate();
        certificates.setAuthMethod("certificate");
        linkedUser("oid-cert"); // with nobody to ask about, the run ends before any token is needed
        try {
            sync.run();

            assertThat(FakeHttpFetcher.calls).anySatisfy(c -> {
                assertThat(c.url()).isEqualTo(TOKEN_URL);
                assertThat(c.form()).containsKey("client_assertion")
                        .containsEntry("client_assertion_type", ClientAuth.ASSERTION_TYPE)
                        .doesNotContainKey("client_secret");
            });
        } finally {
            QuarkusTransaction.requiringNew().run(() -> {
                OidcProvider p = OidcProvider.findById(OidcProvider.MICROSOFT);
                p.authMethod = OidcProvider.AUTH_SECRET;
                p.certPem = null;
                p.certKeyPem = null;
                p.certNotAfter = null;
            });
        }
    }

    @Test
    void aRefusedToken_changesNothing() {
        String user = linkedUser("oid-a");
        http.postFormStub(TOKEN_URL, 401, "{\"error\":\"invalid_client\",\"error_description\":\"AADSTS7000215: bad\"}", null);

        EntraAccountSync.Result r = sync.run();

        assertThat(r.status()).isEqualTo("failed");
        assertThat(r.message()).contains("AADSTS7000215");
        assertThat(enabled(user)).isTrue();
    }

    @Test
    void aMassBlock_isRecorded_notApplied() {
        List<String> users = new ArrayList<>();
        for (int i = 0; i < 6; i++) users.add(linkedUser("oid-" + i));
        Map<String, String> all = new java.util.HashMap<>();
        for (String u : users) all.put(u, blocked());
        graphAnswers(all);

        EntraAccountSync.Result r = sync.run();

        assertThat(r.status()).isEqualTo("blocked");
        assertThat(r.disabled()).isZero();
        for (String u : users) assertThat(enabled(u)).isTrue();
    }

    @Test
    void anAccountReEnabledInEntra_staysOffHere() {
        String user = linkedUser("oid-a");
        graphAnswers(Map.of(user, blocked()));
        sync.run();
        assertThat(enabled(user)).isFalse();

        graphAnswers(Map.of(user, "200|{\"accountEnabled\":true,\"value\":[]}"));
        sync.run();

        assertThat(enabled(user)).isFalse();
    }

    @Test
    void aUserWithoutMicrosoftLink_isNeverAskedAbout() {
        String local = given().contentType("application/json")
                .body("{ \"name\": \"Local\", \"email\": \"local-%s@example.com\" }".formatted(UUID.randomUUID()))
                .when().post("/api/v1/users").then().statusCode(201).extract().path("id");
        created.add(local);
        String linked = linkedUser("oid-a");
        graphAnswers(Map.of());

        sync.run();

        String sent = FakeHttpFetcher.calls.stream().filter(c -> c.rawBody() != null)
                .map(FakeHttpFetcher.Call::rawBodyText).reduce("", String::concat);
        assertThat(sent).contains(linked).doesNotContain(local);
    }

    @Test
    void theRun_isRecordedOnTheProvider() {
        linkedUser("oid-a");
        graphAnswers(Map.of());

        sync.run();

        OidcProvider p = QuarkusTransaction.requiringNew().call(() -> OidcProvider.findById(OidcProvider.MICROSOFT));
        assertThat(p.lastSyncAt).isNotNull();
        assertThat(p.lastSyncStatus).isEqualTo("ok");
    }

    @Test
    void withTheSyncOff_nothingRuns_andNothingIsAsked() {
        linkedUser("oid-a");
        QuarkusTransaction.requiringNew().run(() ->
                ((OidcProvider) OidcProvider.findById(OidcProvider.MICROSOFT)).syncAccountStatus = false);

        assertThat(sync.run()).isNull();
        assertThat(sync.due(java.time.Instant.now())).isFalse();
        assertThat(FakeHttpFetcher.calls).isEmpty();
    }

    /** After a move to another provider, closing the old Entra accounts must not switch people off here. */
    @Test
    void onceMicrosoftIsNoLongerTheActiveProvider_nothingRuns() {
        String user = linkedUser("oid-a");
        graphAnswers(Map.of(user, blocked()));
        QuarkusTransaction.requiringNew().run(() ->
                ((OidcProvider) OidcProvider.findById(OidcProvider.MICROSOFT)).enabled = false);

        assertThat(sync.run()).isNull();
        assertThat(sync.due(java.time.Instant.now())).isFalse();
        assertThat(FakeHttpFetcher.calls).isEmpty();
        assertThat(enabled(user)).isTrue();
    }

    @Test
    void aRun_isDueOnlyOnceTheIntervalHasPassed() {
        assertThat(sync.due(java.time.Instant.now())).isTrue();
        QuarkusTransaction.requiringNew().run(() ->
                ((OidcProvider) OidcProvider.findById(OidcProvider.MICROSOFT)).lastSyncAt = java.time.Instant.now());
        assertThat(sync.due(java.time.Instant.now())).isFalse();
        assertThat(sync.due(java.time.Instant.now().plusSeconds(301))).isTrue();
    }

    @Test
    void theSyncEndpoint_runsItNow_andIsConflictWhileOff() {
        linkedUser("oid-a");
        graphAnswers(Map.of());

        given().when().post("/api/v1/identity/providers/microsoft/sync")
                .then().statusCode(200).body("status", equalTo("ok"));

        QuarkusTransaction.requiringNew().run(() ->
                ((OidcProvider) OidcProvider.findById(OidcProvider.MICROSOFT)).syncAccountStatus = false);
        given().when().post("/api/v1/identity/providers/microsoft/sync").then().statusCode(409);
    }
}
