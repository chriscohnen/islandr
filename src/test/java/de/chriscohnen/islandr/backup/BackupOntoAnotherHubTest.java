package de.chriscohnen.islandr.backup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import de.chriscohnen.islandr.admin.ConfigService;
import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.crypto.EncryptionService;
import de.chriscohnen.islandr.crypto.HubEncryption;
import de.chriscohnen.islandr.identity.OidcProvider;
import de.chriscohnen.islandr.peer.Peer;
import de.chriscohnen.islandr.settings.Settings;
import de.chriscohnen.islandr.user.User;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.net.InetSocketAddress;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;

/**
 * BR-055: a backup is restored on another server, which has an {@code ISLANDR_ENCRYPTION_KEY} of its
 * own. The three values Islandr keeps encrypted (a stored device key, the key of the Entra
 * certificate, the Google service account) arrive there readable, encrypted with the new key, and
 * whatever cannot be read is named.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class BackupOntoAnotherHubTest {

    private static final String MAIL = "backup-other-hub@example.test";
    private static final String DEVICE_KEY = "cHJpdmF0ZS1rZXktb2YtdGhlLWRldmljZS0xMjM0NTY=";
    private static final String CERT_KEY = "-----BEGIN PRIVATE KEY----- entra";
    private static final String GOOGLE = "{\"type\":\"service_account\",\"k\":\"google\"}";

    private static final EncryptionService OLD = HubEncryption.withKey(1);
    private static final EncryptionService NEW = HubEncryption.withKey(2);

    @Inject ConfigService config;
    @Inject ObjectMapper mapper;

    private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    private HttpServer bucket;
    private String retentionBefore;
    private String peerId;

    @BeforeEach
    void anOldHubWithAllThreeValues() throws Exception {
        bucket = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        bucket.createContext("/", ex -> {
            String path = ex.getRequestURI().getRawPath();
            byte[] out = new byte[0];
            if (ex.getRequestMethod().equals("PUT")) objects.put(path, ex.getRequestBody().readAllBytes());
            else out = objects.get(path);
            ex.sendResponseHeaders(200, out.length == 0 ? -1 : out.length);
            if (out.length > 0) ex.getResponseBody().write(out);
            ex.close();
        });
        bucket.start();
        QuarkusMock.installMockForType(OLD, EncryptionService.class);
        store(OLD.encrypt(DEVICE_KEY), OLD.encrypt(CERT_KEY), OLD.encrypt(GOOGLE));
    }

    private void store(String deviceKey, String certKey, String google) {
        QuarkusTransaction.requiringNew().run(() -> {
            // keys other test classes left behind belong to neither of the two hubs here
            Peer.update("privateKeyPem = null where privateKeyPem like 'enc$%'");
            User.delete("email", MAIL);
            User u = User.createNew("Other Hub", MAIL);
            u.persist();
            Peer p = Peer.createNew(u.id, "laptop", "BackupOtherHub00000000000000000000000000000=", "10.99.55.1");
            p.privateKeyPem = deviceKey;
            p.persist();
            peerId = p.id;
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            if (retentionBefore == null) retentionBefore = s.privateKeyRetention;
            s.privateKeyRetention = "encrypted";
            s.googleWsServiceAccountJson = google;
            OidcProvider ms = OidcProvider.findById(OidcProvider.MICROSOFT);
            ms.certKeyPem = certKey;
            ms.nextCertKeyPem = null;
        });
    }

    @AfterEach
    void tidyUp() {
        bucket.stop(0);
        QuarkusTransaction.requiringNew().run(() -> {
            BackupConfig.deleteAll();
            User.delete("email", MAIL);
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            s.privateKeyRetention = retentionBefore;
            s.googleWsServiceAccountJson = null;
            OidcProvider ms = OidcProvider.findById(OidcProvider.MICROSOFT);
            ms.certKeyPem = null;
        });
    }

    // ── the bucket ──────────────────────────────────────────────────────

    private String conn() {
        return "{\"endpoint\":\"http://127.0.0.1:" + bucket.getAddress().getPort() + "\",\"region\":\"auto\",\"bucket\":\"bucket\","
                + "\"prefix\":\"\",\"accessKey\":\"AKID\",\"secretKey\":\"SECRET\"}";
    }

    private record Backup(String name, String key) {}

    private Backup backUp() {
        given().contentType("application/json").body(conn()).when().put("/api/v1/admin/backup/config").then().statusCode(200);
        String key = given().contentType("application/json").body("{\"replace\":true}")
                .when().post("/api/v1/admin/backup/key").then().statusCode(200).extract().path("key");
        String name = given().contentType("application/json").when().post("/api/v1/admin/backup/run")
                .then().statusCode(200).extract().path("name");
        return new Backup(name, key);
    }

    private ValidatableResponse restore(Backup b) {
        return given().contentType("application/json")
                .body("{\"conn\":" + conn() + ",\"name\":\"" + b.name() + "\",\"key\":\"" + b.key() + "\"}")
                .when().post("/api/v1/admin/backup/restore").then().statusCode(200);
    }

    private byte[] opened(Backup b) {
        return BackupCrypto.open(objects.get("/bucket/" + b.name()), BackupCrypto.parseKey(b.key()));
    }

    /** What the database holds now, in the order device key, certificate key, Google account. */
    private String[] stored() {
        return QuarkusTransaction.requiringNew().call(() -> new String[] {
                Peer.<Peer>findById(peerId).privateKeyPem,
                OidcProvider.<OidcProvider>findById(OidcProvider.MICROSOFT).certKeyPem,
                Settings.<Settings>findById(Settings.SINGLETON_ID).googleWsServiceAccountJson});
    }

    // ── the way there ───────────────────────────────────────────────────

    @Test
    void aHubWithItsOwnKeyReadsAllThree_andStoresThemEncrypted() {
        Backup b = backUp();
        QuarkusMock.installMockForType(NEW, EncryptionService.class);

        restore(b).body("unreadable", aMapWithSize(0));

        String[] now = stored();
        assertThat(now).allSatisfy(v -> assertThat(v).startsWith("enc$"));
        assertThat(now).extracting(NEW::decrypt).containsExactly(DEVICE_KEY, CERT_KEY, GOOGLE);
        given().when().get("/api/v1/peers/" + peerId + "/conf").then().statusCode(200)
                .body("conf", containsString("PrivateKey = " + DEVICE_KEY));
    }

    @Test
    void theFileSaysThatAnOlderIslandrCannotReadIt() throws Exception {
        JsonNode file = mapper.readTree(opened(backUp()));

        assertThat(file.get("version").asText()).isEqualTo("4");
        assertThat(file.get("tables").toString()).contains(DEVICE_KEY).doesNotContain("enc$");
    }

    /** The download from the settings is not encrypted itself, so nothing in it may become readable. */
    @Test
    void theExportFromTheSettingsKeepsTheValuesEncrypted() {
        String export = given().when().get("/api/v1/admin/config/export?includePrivateKeys=true")
                .then().statusCode(200).body("version", is("3")).extract().asString();

        assertThat(export).contains("enc$").doesNotContain(DEVICE_KEY).doesNotContain("BEGIN PRIVATE KEY----- entra");
    }

    // ── what cannot be read ─────────────────────────────────────────────

    /** A backup made before 1.9.0 holds the values the way the old hub's database did. */
    private Backup olderBackup() throws Exception {
        String key = BackupCrypto.formatKey(BackupCrypto.generateKey());
        String name = "islandr-backups/islandr-old-20260101T000000Z-1.8.0.islbak";
        byte[] json = mapper.writeValueAsBytes(QuarkusTransaction.requiringNew().call(() -> config.export(true)));
        objects.put("/bucket/" + name, BackupCrypto.seal(json, BackupCrypto.parseKey(key), new LinkedHashMap<>(Map.of("format", 1)), mapper));
        return new Backup(name, key);
    }

    @Test
    void anOlderBackupOnAnotherHub_namesWhatItCannotRead_andKeepsItForTheOldKey() throws Exception {
        String[] before = stored();
        Backup b = olderBackup();
        QuarkusMock.installMockForType(NEW, EncryptionService.class);

        restore(b).body("unreadable", is(Map.of("peers.private_key_pem", 1, "oidc_providers.cert_key_pem", 1,
                "settings.google_ws_service_account_json", 1)));

        assertThat(stored()).as("with the old key in place they can still be read").containsExactly(before);
    }

    @Test
    void anOlderBackupOnAHubWithTheSameKey_isAsReadableAsBefore() throws Exception {
        String[] before = stored();

        restore(olderBackup()).body("unreadable", aMapWithSize(0));

        assertThat(stored()).containsExactly(before);
    }

    /** "encrypted" promises that no device key lies readable in the database; without a key it is not stored at all. */
    @Test
    void aHubWithoutAKey_doesNotStoreDeviceKeysReadable() {
        Backup b = backUp();
        QuarkusMock.installMockForType(HubEncryption.withoutKey(), EncryptionService.class);

        restore(b).body("unreadable", is(Map.of("peers.private_key_pem", 1)));

        assertThat(stored()).as("the other two are stored as such a hub always stores them")
                .containsExactly(null, CERT_KEY, GOOGLE);
    }

    @Test
    void aValueTheOldHubCouldNotReadItself_doesNotStopTheBackup() {
        String foreign = HubEncryption.withKey(9).encrypt(DEVICE_KEY);
        store(foreign, OLD.encrypt(CERT_KEY), OLD.encrypt(GOOGLE));
        Backup b = backUp();
        QuarkusMock.installMockForType(NEW, EncryptionService.class);

        restore(b).body("unreadable", is(Map.of("peers.private_key_pem", 1)));

        assertThat(stored()[0]).isEqualTo(foreign);
    }

    // ── afterwards ──────────────────────────────────────────────────────

    @Test
    void askingForAnUnreadableKey_saysWhyInsteadOfFailing() {
        QuarkusMock.installMockForType(NEW, EncryptionService.class);

        given().when().get("/api/v1/peers/" + peerId + "/conf").then().statusCode(409)
                .body(containsString("ISLANDR_ENCRYPTION_KEY"));
    }

    @Test
    void aDeviceWithAnUnreadableKeyCanStillBeEdited() {
        String[] before = stored();
        QuarkusMock.installMockForType(NEW, EncryptionService.class);

        given().contentType("application/json").body("{\"name\":\"renamed\"}")
                .when().put("/api/v1/peers/" + peerId).then().statusCode(200)
                .body("peer.name", is("renamed"))
                .body("privateKey", nullValue());

        assertThat(stored()).as("the key stays for the day the old encryption key is back").containsExactly(before);
    }

    @Test
    void switchingToPlaintextWithAnUnreadableKey_isRefusedWithTheReason() {
        QuarkusMock.installMockForType(NEW, EncryptionService.class);
        Map<String, Object> settings = given().when().get("/api/v1/settings").then().extract().as(new io.restassured.common.mapper.TypeRef<>() {});
        settings.put("privateKeyRetention", "plaintext");

        given().contentType("application/json").body(settings).when().put("/api/v1/settings").then().statusCode(409)
                .body(containsString("ISLANDR_ENCRYPTION_KEY"));
    }
}
