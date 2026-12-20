package de.chriscohnen.islandr.admin;

import de.chriscohnen.islandr.identity.EntraCertificateService;
import de.chriscohnen.islandr.identity.OidcProvider;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * entra-cert-auth, step 6: the hub's Entra certificate survives a backup and restore, so a hub
 * rebuilt from the bucket signs in again without anything being uploaded to Entra. A dump made
 * without private keys carries no part of it.
 */
@QuarkusTest
class EntraCertificateBackupTest {

    @Inject ConfigTables tables;
    @Inject EntraCertificateService certificates;

    @BeforeEach
    void setUp() {
        reset();
        QuarkusTransaction.requiringNew().run(() -> {
            OidcProvider p = OidcProvider.findById(OidcProvider.MICROSOFT);
            p.clientSecret = "the-secret";
        });
    }

    @AfterEach
    void tearDown() {
        reset();
    }

    private static void reset() {
        QuarkusTransaction.requiringNew().run(() -> {
            OidcProvider p = OidcProvider.findById(OidcProvider.MICROSOFT);
            p.authMethod = OidcProvider.AUTH_SECRET;
            p.clientSecret = null;
            p.certPem = null;
            p.certKeyPem = null;
            p.certNotAfter = null;
            p.nextCertPem = null;
            p.nextCertKeyPem = null;
            p.nextCertNotAfter = null;
        });
    }

    /** Read in a session of its own: the test thread's session would still hold what it saw before the reset. */
    private EntraCertificateService.Info freshInfo() {
        return QuarkusTransaction.requiringNew().call(() -> certificates.info());
    }

    private Map<String, Object> microsoftRow(Map<String, List<Map<String, Object>>> dump) {
        return dump.get("oidc_providers").stream()
                .filter(r -> OidcProvider.MICROSOFT.equals(r.get("provider_key"))).findFirst().orElseThrow();
    }

    @Test
    void aBackupWithKeysCarriesBothCertificatesAndTheMethod() {
        certificates.generate();
        certificates.prepareNext();
        certificates.setAuthMethod("certificate");

        Map<String, Object> row = microsoftRow(QuarkusTransaction.requiringNew().call(() -> tables.dump(true)));

        assertThat(row.get("auth_method")).isEqualTo("certificate");
        assertThat((String) row.get("cert_pem")).contains("BEGIN CERTIFICATE");
        assertThat((String) row.get("next_cert_pem")).contains("BEGIN CERTIFICATE");
        // Sealed with the hub's encryption key; the backup file is encrypted again on top of that.
        assertThat((String) row.get("cert_key_pem")).startsWith("enc$");
        assertThat((String) row.get("next_cert_key_pem")).startsWith("enc$");
    }

    @Test
    void afterARestoreTheHubSignsInWithTheSameCertificate() {
        certificates.generate();
        String renewal = certificates.prepareNext().next().sha256();
        certificates.setAuthMethod("certificate");
        EntraCertificateService.Info before = certificates.info();
        EntraCertificateService.Credential keyBefore = certificates.activeCredential();
        Map<String, List<Map<String, Object>>> dump = QuarkusTransaction.requiringNew().call(() -> tables.dump(true));

        reset(); // a new hub: nothing of it is there
        assertThat(freshInfo().active()).isNull();
        QuarkusTransaction.requiringNew().run(() ->
                tables.restore(Map.of("oidc_providers", dump.get("oidc_providers"))));

        EntraCertificateService.Info after = freshInfo();
        assertThat(after.authMethod()).isEqualTo("certificate");
        assertThat(after.active().sha256()).isEqualTo(before.active().sha256());
        assertThat(after.next().sha256()).isEqualTo(renewal);
        EntraCertificateService.Credential keyAfter =
                QuarkusTransaction.requiringNew().call(() -> certificates.activeCredential());
        assertThat(keyAfter.keyPem()).isEqualTo(keyBefore.keyPem());
    }

    @Test
    void aDumpWithoutKeysLeavesTheCertificateOutAltogether() {
        certificates.generate();
        certificates.prepareNext();
        certificates.setAuthMethod("certificate");

        Map<String, List<Map<String, Object>>> dump = QuarkusTransaction.requiringNew().call(() -> tables.dump(false));

        Map<String, Object> row = microsoftRow(dump);
        assertThat(row.keySet()).doesNotContainAnyElementsOf(ConfigTables.ENTRA_CERTIFICATE_COLUMNS);
        assertThat(dump.toString()).doesNotContain("PRIVATE KEY").doesNotContain("BEGIN CERTIFICATE");
    }
}
