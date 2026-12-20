package de.chriscohnen.islandr.admin;

import de.chriscohnen.islandr.audit.AuditLog;
import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.identity.OidcProvider;
import de.chriscohnen.islandr.peer.Peer;
import de.chriscohnen.islandr.user.User;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * rev-export-secrets: the export "without private keys" left every other secret in: pre-shared
 * keys, client secrets, password hashes, webhook secrets, API key hashes. Without the flag the
 * file now carries none of them, and with it all of them (it is the backup).
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class ExportWithoutSecretsTest {

    @Inject ConfigTables tables;
    @Inject ConfigService configService;

    private String tag;

    @BeforeEach
    void seed() {
        tag = UUID.randomUUID().toString().substring(0, 8);
        QuarkusTransaction.requiringNew().run(() -> {
            User u = User.createNew("Secrets " + tag, "secrets-" + tag + "@example.test");
            u.passwordHash = "hash-" + tag;
            u.persist();
            Peer p = Peer.createNew(u.id, "dev-" + tag, "Key" + tag + "00000000000000000000000000000000=", "10.79.0." + (1 + (int) (Math.random() * 250)));
            p.presharedKey = "psk-" + tag;
            p.privateKeyPem = "priv-" + tag;
            p.persist();
            OidcProvider g = OidcProvider.findById(OidcProvider.MICROSOFT);
            g.clientSecret = "secret-" + tag;
        });
    }

    @AfterEach
    void clean() {
        QuarkusTransaction.requiringNew().run(() -> {
            Peer.delete("name", "dev-" + tag);
            User.delete("email", "secrets-" + tag + "@example.test");
            OidcProvider g = OidcProvider.findById(OidcProvider.MICROSOFT);
            g.clientSecret = null;
        });
    }

    private static boolean anyRowHas(List<Map<String, Object>> rows, String column) {
        return rows != null && rows.stream().anyMatch(r -> r.get(column) != null);
    }

    @Test
    void withoutTheFlagNoSecretColumnCarriesAValue() {
        Map<String, List<Map<String, Object>>> dump = tables.dump(false);

        assertThat(anyRowHas(dump.get("peers"), "preshared_key")).isFalse();
        assertThat(anyRowHas(dump.get("peers"), "private_key_pem")).isFalse();
        assertThat(anyRowHas(dump.get("users"), "password_hash")).isFalse();
        assertThat(anyRowHas(dump.get("oidc_providers"), "client_secret")).isFalse();
        assertThat(anyRowHas(dump.get("oidc_custom_providers"), "client_secret")).isFalse();
    }

    @Test
    void preSharedKeysHaveASwitchOfTheirOwn_theHubAndTheDevicesMustHoldTheSameOne() {
        Map<String, List<Map<String, Object>>> dump = tables.dump(false, true);

        assertThat(anyRowHas(dump.get("peers"), "preshared_key")).as("kept for a restore that has to keep devices working").isTrue();
        assertThat(anyRowHas(dump.get("peers"), "private_key_pem")).isFalse();
        assertThat(anyRowHas(dump.get("users"), "password_hash")).isFalse();
    }

    @Test
    void theExportEndpointKeepsPreSharedKeysUnlessAskedNotTo() {
        String kept = given().when().get("/api/v1/admin/config/export").then().statusCode(200).extract().asString();
        String dropped = given().queryParam("includePresharedKeys", "false")
                .when().get("/api/v1/admin/config/export").then().statusCode(200).extract().asString();

        assertThat(kept).contains("psk-" + tag);
        assertThat(dropped).doesNotContain("psk-" + tag);
    }

    @Test
    void withoutTheFlagTheTablesThatAreAllCredentialsAreLeftOut() {
        Map<String, List<Map<String, Object>>> dump = tables.dump(false);

        assertThat(dump).doesNotContainKeys("api_keys", "api_key_scopes", "webhooks", "webauthn_credentials");
    }

    @Test
    void withTheFlagTheFileIsTheCompleteBackup() {
        Map<String, List<Map<String, Object>>> dump = tables.dump(true);

        assertThat(anyRowHas(dump.get("peers"), "preshared_key")).isTrue();
        assertThat(anyRowHas(dump.get("peers"), "private_key_pem")).isTrue();
        assertThat(anyRowHas(dump.get("users"), "password_hash")).isTrue();
        assertThat(anyRowHas(dump.get("oidc_providers"), "client_secret")).isTrue();
        assertThat(dump).containsKeys("api_keys", "api_key_scopes", "webhooks", "webauthn_credentials");
    }

    @Test
    void theOlderSectionsOfTheFileAreCleanToo() {
        ConfigExportDto.Export file = QuarkusTransaction.requiringNew().call(() -> configService.export(false));

        assertThat(file.peers()).allSatisfy(p -> {
            assertThat(p.privateKeyPem()).isNull();
            assertThat(p.presharedKey()).isNull();
        });
        assertThat(file.oidcProviders()).allSatisfy(o -> assertThat(o.clientSecret()).isNull());
        assertThat(file.oidcCustomProviders()).allSatisfy(o -> assertThat(o.clientSecret()).isNull());
        assertThat(file.apiKeys()).isEmpty();
    }

    @Test
    void anExportIsAuditedWithWhetherItCarriedSecrets() {
        given().queryParam("includePrivateKeys", "true").when().get("/api/v1/admin/config/export").then().statusCode(200);

        List<AuditLog> rows = QuarkusTransaction.requiringNew().call(() ->
                AuditLog.<AuditLog>list("action = 'config.export' order by createdAt desc"));
        assertThat(rows).isNotEmpty();
        assertThat(rows.get(0).metaJson).contains("\"complete\":true");
    }

    @Test
    void anImportIsAudited() {
        given().contentType("application/json").body("{\"version\":\"3\",\"tables\":{}}")
                .when().post("/api/v1/admin/config/import").then().statusCode(200);

        List<AuditLog> rows = QuarkusTransaction.requiringNew().call(() ->
                AuditLog.<AuditLog>list("action = 'config.import'"));
        assertThat(rows).isNotEmpty();
    }
}
