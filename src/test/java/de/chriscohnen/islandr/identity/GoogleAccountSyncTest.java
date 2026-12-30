package de.chriscohnen.islandr.identity;

import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.settings.Settings;
import de.chriscohnen.islandr.user.User;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * google-auto-disable (BR-056): an account suspended or archived in Google Workspace is switched off
 * here, with its devices, under the same rules as the Entra comparison. Google is answered by
 * {@link FakeHttpFetcher}; the directory is read with the service account of the import.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class GoogleAccountSyncTest {

    private static final String TOKEN_URL = "https://oauth2.googleapis.com/token";
    private static final String DIRECTORY = "https://admin.googleapis.com/admin/directory/v1/users?domain=example.com"
            + "&maxResults=500&projection=basic"
            + "&fields=users(primaryEmail,name/fullName,suspended,archived,thumbnailPhotoUrl),nextPageToken";
    private static final String SYNC = "/api/v1/identity/providers/google/sync";

    private static String serviceAccount;

    @Inject GoogleAccountSync sync;
    @Inject FakeHttpFetcher http;

    private final List<String> created = new ArrayList<>();
    private boolean enabledBefore;

    @BeforeAll
    static void makeServiceAccount() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        String pem = "-----BEGIN PRIVATE KEY-----\\n"
                + Base64.getEncoder().encodeToString(g.generateKeyPair().getPrivate().getEncoded())
                + "\\n-----END PRIVATE KEY-----\\n";
        serviceAccount = "{\"client_email\":\"sync@project.iam.gserviceaccount.com\",\"private_key\":\"" + pem + "\"}";
    }

    @BeforeEach
    void setUp() {
        http.reset();
        http.postFormStub(TOKEN_URL, 200, "{\"access_token\":\"directory-token\"}", null);
        importAccess(serviceAccount);
        QuarkusTransaction.requiringNew().run(() -> {
            // Google-linked users left over from other test classes would be compared too.
            User.update("oidcProvider = null, oidcSubject = null where oidcProvider = 'google'");
            OidcProvider p = google();
            enabledBefore = p.enabled;
            p.enabled = true;
            p.syncAccountStatus = true;
            p.syncIntervalMinutes = 5;
            p.lastSyncAt = null;
            p.lastSyncStatus = null;
            p.lastSyncMessage = null;
            p.lastSyncDisabled = 0;
            p.lastSyncNotFound = 0;
        });
    }

    @AfterEach
    void tearDown() {
        for (String id : created) given().when().delete("/api/v1/users/" + id);
        created.clear();
        importAccess(null);
        QuarkusTransaction.requiringNew().run(() -> {
            google().syncAccountStatus = false;
            google().enabled = enabledBefore;
        });
    }

    private static OidcProvider google() { return OidcProvider.findById(OidcProvider.GOOGLE); }

    private static void importAccess(String json) {
        QuarkusTransaction.requiringNew().run(() -> {
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            s.googleWsServiceAccountJson = json;
            s.googleWsImpersonationEmail = json == null ? null : "admin@example.com";
        });
    }

    private record Person(String id, String email) {}

    /** A user as the import or an admin creates one: no sign-in yet, so not linked to anything. */
    private Person person() {
        String email = "gws-" + UUID.randomUUID() + "@example.com";
        String id = given().contentType("application/json")
                .body("{ \"name\": \"Google Test\", \"email\": \"%s\" }".formatted(email))
                .when().post("/api/v1/users").then().statusCode(201).extract().path("id");
        created.add(id);
        return new Person(id, email);
    }

    private Person linked() { return linkedTo("google"); }

    private Person linkedTo(String provider) {
        Person p = person();
        QuarkusTransaction.requiringNew().run(() -> {
            User u = User.findById(p.id());
            u.oidcProvider = provider;
            u.oidcSubject = "sub-" + p.id();
        });
        return p;
    }

    private String peerOf(Person p) {
        String ip = given().when().get("/api/v1/peers/next-ip").then().statusCode(200).extract().path("assignedIp");
        return given().contentType("application/json")
                .body("{ \"name\": \"laptop\", \"assignedIp\": \"%s\" }".formatted(ip))
                .when().post("/api/v1/users/" + p.id() + "/peers")
                .then().statusCode(201).extract().path("peer.id");
    }

    private static String account(String email, String more) {
        return "{\"primaryEmail\":\"%s\",\"name\":{\"fullName\":\"X\"}%s}".formatted(email, more);
    }
    private static String active(Person p)    { return account(p.email(), ",\"suspended\":false,\"archived\":false"); }
    private static String suspended(Person p) { return account(p.email(), ",\"suspended\":true,\"archived\":false"); }

    private void directoryHolds(String... accounts) {
        http.stubJson(DIRECTORY, 200, "{\"users\":[" + String.join(",", accounts) + "]}");
    }

    private boolean enabled(Person p) {
        return given().when().get("/api/v1/users/" + p.id()).then().statusCode(200).extract().path("enabled");
    }

    @Test
    void aSuspendedAccount_isDisabled_withItsDevices_andTheAuditSaysWhy() {
        Person gone = linked(), fine = linked();
        String peer = peerOf(gone);
        directoryHolds(suspended(gone), active(fine));

        AccountSync.Result r = sync.run();

        assertThat(r.status()).isEqualTo("ok");
        assertThat(r.checked()).isEqualTo(2);
        assertThat(r.disabled()).isEqualTo(1);
        assertThat(r.notFound()).isZero();
        assertThat(enabled(gone)).isFalse();
        assertThat(enabled(fine)).isTrue();
        given().when().get("/api/v1/peers/" + peer).then().statusCode(200).body("enabled", equalTo(false));
        String details = given().when().get("/api/v1/audit?limit=50").then().statusCode(200).extract().asString();
        assertThat(details).contains("google-sync").contains("account suspended").contains("system:google-sync");
    }

    @Test
    void anArchivedAccount_isDisabled_evenIfItIsNotSuspendedAsWell() {
        Person p = linked();
        directoryHolds(account(p.email(), ",\"suspended\":false,\"archived\":true"));

        assertThat(sync.run().disabled()).isEqualTo(1);
        assertThat(enabled(p)).isFalse();
    }

    @Test
    void anAccountThatIsNotInTheDirectory_staysOn_andIsCounted() {
        Person absent = linked(), fine = linked();
        directoryHolds(active(fine));

        AccountSync.Result r = sync.run();

        assertThat(r.status()).isEqualTo("ok");
        assertThat(r.checked()).isEqualTo(1);
        assertThat(r.notFound()).isEqualTo(1);
        assertThat(enabled(absent)).isTrue();
        assertThat(QuarkusTransaction.requiringNew().call(() -> google().lastSyncNotFound)).isEqualTo(1);
        given().when().get("/api/v1/identity/providers/google").then().statusCode(200).body("lastSyncNotFound", equalTo(1));
    }

    @Test
    void anImportedUserWhoNeverSignedIn_isComparedToo() {
        Person imported = person();
        String peer = peerOf(imported);
        directoryHolds(suspended(imported));

        assertThat(sync.run().disabled()).isEqualTo(1);
        assertThat(enabled(imported)).isFalse();
        given().when().get("/api/v1/peers/" + peer).then().statusCode(200).body("enabled", equalTo(false));
    }

    @Test
    void aLocalUser_isLeftAlone_andNotCountedAsMissing() {
        Person withPassword = person(), unknownToGoogle = person(), known = linked();
        QuarkusTransaction.requiringNew().run(() -> ((User) User.findById(withPassword.id())).passwordHash = "x");
        directoryHolds(suspended(withPassword), active(known));

        AccountSync.Result r = sync.run();

        assertThat(r.disabled()).isZero();
        assertThat(r.notFound()).isZero();
        assertThat(enabled(withPassword)).isTrue();
        assertThat(enabled(unknownToGoogle)).isTrue();
    }

    @Test
    void aUserOfAnotherProvider_isLeftAlone() {
        Person p = linkedTo("microsoft");
        directoryHolds(suspended(p));

        assertThat(sync.run().disabled()).isZero();
        assertThat(enabled(p)).isTrue();
    }

    @Test
    void theAddressIsComparedWithoutCase() {
        Person upperThere = linked(), upperHere = linked();
        QuarkusTransaction.requiringNew().run(() ->
                ((User) User.findById(upperHere.id())).email = upperHere.email().replace("gws-", "GWS-"));
        directoryHolds(account(upperThere.email().toUpperCase(), ",\"suspended\":true"), suspended(upperHere));

        assertThat(sync.run().disabled()).isEqualTo(2);
    }

    @Test
    void everyPageOfTheDirectoryIsRead() {
        Person first = linked(), second = linked();
        http.stubJson(DIRECTORY, 200, "{\"users\":[" + active(first) + "],\"nextPageToken\":\"p2\"}");
        http.stubJson(DIRECTORY + "&pageToken=p2", 200, "{\"users\":[" + suspended(second) + "]}");

        AccountSync.Result r = sync.run();

        assertThat(r.checked()).isEqualTo(2);
        assertThat(enabled(second)).isFalse();
    }

    @Test
    void aPageThatFails_changesNothing() {
        Person first = linked();
        http.stubJson(DIRECTORY, 200, "{\"users\":[" + suspended(first) + "],\"nextPageToken\":\"p2\"}");
        http.stubJson(DIRECTORY + "&pageToken=p2", 503, "{}");

        assertThat(sync.run().status()).isEqualTo("failed");
        assertThat(enabled(first)).isTrue();
    }

    @Test
    void aRefusedToken_changesNothing_andNamesGooglesReason() {
        Person p = linked();
        directoryHolds(suspended(p));
        http.postFormStub(TOKEN_URL, 401, "{\n  \"error\": \"unauthorized_client\",\n"
                + "  \"error_description\": \"Client is unauthorized to retrieve access tokens using this method.\"\n}", null);

        AccountSync.Result r = sync.run();

        assertThat(r.status()).isEqualTo("failed");
        assertThat(r.message()).contains("Client is unauthorized").contains("401").doesNotContain("{").doesNotContain("\n");
        assertThat(enabled(p)).isTrue();
    }

    @Test
    void aRefusedDirectory_changesNothing_andNamesGooglesReason() {
        Person p = linked();
        http.stubJson(DIRECTORY, 403, "{\"error\":{\"code\":403,\"message\":\"Not Authorized to access this resource/api\"}}");

        AccountSync.Result r = sync.run();

        assertThat(r.status()).isEqualTo("failed");
        assertThat(r.message()).contains("Not Authorized to access this resource/api").doesNotContain("{");
        assertThat(enabled(p)).isTrue();
    }

    @Test
    void anEmptyDirectory_isAnError_notAWorldWithoutAccounts() {
        linked();
        http.stubJson(DIRECTORY, 200, "{}");

        assertThat(sync.run().status()).isEqualTo("failed");
    }

    @Test
    void aServiceAccountThisHubCannotRead_isNamed() {
        linked();
        importAccess("enc$" + Base64.getEncoder().encodeToString(new byte[60]));

        AccountSync.Result r = sync.run();

        assertThat(r.status()).isEqualTo("failed");
        assertThat(r.message()).contains("ISLANDR_ENCRYPTION_KEY");
    }

    @Test
    void aMassBlock_isRecorded_notApplied() {
        List<Person> all = new ArrayList<>();
        for (int i = 0; i < 6; i++) all.add(linked());
        directoryHolds(all.stream().map(GoogleAccountSyncTest::suspended).toArray(String[]::new));

        AccountSync.Result r = sync.run();

        assertThat(r.status()).isEqualTo("blocked");
        assertThat(r.disabled()).isZero();
        for (Person p : all) assertThat(enabled(p)).isTrue();
    }

    /** Whoever is not in the directory was not checked, so they do not make a mass block look small. */
    @Test
    void accountsThatWereNotFound_doNotHideAMassBlock() {
        List<Person> all = new ArrayList<>();
        for (int i = 0; i < 5; i++) all.add(linked());
        for (int i = 0; i < 6; i++) linked(); // absent
        directoryHolds(all.stream().map(GoogleAccountSyncTest::suspended).toArray(String[]::new));

        assertThat(sync.run().status()).isEqualTo("blocked");
    }

    @Test
    void anAccountActiveAgainInGoogle_staysOffHere() {
        Person p = linked();
        directoryHolds(suspended(p));
        sync.run();
        directoryHolds(active(p));
        sync.run();

        assertThat(enabled(p)).isFalse();
    }

    @Test
    void withoutTheImportAccess_nothingRuns_andTheEndpointSaysSo() {
        importAccess(null);

        assertThat(sync.run()).isNull();
        assertThat(sync.due(Instant.now())).isFalse();
        assertThat(FakeHttpFetcher.calls).isEmpty();
        given().when().post(SYNC).then().statusCode(409).body(containsString("service account"));
    }

    /** After a move to another provider, closing the old Google accounts must not switch people off here. */
    @Test
    void onceGoogleIsNoLongerTheActiveProvider_nothingRuns() {
        Person p = linked();
        directoryHolds(suspended(p));
        QuarkusTransaction.requiringNew().run(() -> google().enabled = false);

        assertThat(sync.run()).isNull();
        assertThat(sync.due(Instant.now())).isFalse();
        assertThat(enabled(p)).isTrue();
    }

    @Test
    void withTheSyncOff_nothingRuns() {
        QuarkusTransaction.requiringNew().run(() -> google().syncAccountStatus = false);

        assertThat(sync.run()).isNull();
        assertThat(sync.due(Instant.now())).isFalse();
        given().when().post(SYNC).then().statusCode(409);
    }

    @Test
    void theSettingIsSaved_theRunRecorded_andTheOtherProviderUntouched() {
        Instant microsoftBefore = QuarkusTransaction.requiringNew().call(() ->
                ((OidcProvider) OidcProvider.findById(OidcProvider.MICROSOFT)).lastSyncAt);
        given().contentType("application/json").body(Map.of("syncAccountStatus", true, "syncIntervalMinutes", 15))
                .when().put("/api/v1/identity/providers/google").then().statusCode(200)
                .body("syncAccountStatus", equalTo(true)).body("syncIntervalMinutes", equalTo(15));
        directoryHolds(active(linked()));

        given().when().post(SYNC).then().statusCode(200).body("status", equalTo("ok")).body("checked", equalTo(1));

        assertThat(sync.due(Instant.now())).isFalse();
        assertThat(sync.due(Instant.now().plusSeconds(15 * 60 + 1))).isTrue();
        assertThat(QuarkusTransaction.requiringNew().call(() -> google().lastSyncStatus)).isEqualTo("ok");
        assertThat(QuarkusTransaction.requiringNew().call(() ->
                ((OidcProvider) OidcProvider.findById(OidcProvider.MICROSOFT)).lastSyncAt)).isEqualTo(microsoftBefore);
    }
}
