package de.chriscohnen.islandr.identity;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * entra-cert-auth, step 3: the hub's certificate for Entra ID, its second slot for a renewal
 * with overlap, and the choice between certificate and secret. The key must never show in
 * what the console is given.
 */
@QuarkusTest
class EntraCertificateServiceTest {

    @Inject EntraCertificateService service;
    @Inject OidcProviderService providers;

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

    @Test
    void generatingFillsTheFirstSlotAndLeavesTheMethodAlone() {
        EntraCertificateService.Info info = service.generate();

        assertThat(info.active()).isNotNull();
        assertThat(info.active().sha256()).matches("([0-9A-F]{2}:){31}[0-9A-F]{2}");
        assertThat(info.active().sha1()).matches("([0-9A-F]{2}:){19}[0-9A-F]{2}");
        assertThat(info.active().notAfter()).isAfter(java.time.Instant.now().plusSeconds(700L * 86400));
        assertThat(info.next()).isNull();
        // The admin switches deliberately, after the certificate is in Entra.
        assertThat(info.authMethod()).isEqualTo(OidcProvider.AUTH_SECRET);
    }

    @Test
    void aSecondGenerateIsRefusedSoNothingBreaksSilently() {
        service.generate();

        assertThatThrownBy(() -> service.generate()).isInstanceOf(BadRequestException.class);
    }

    @Test
    void theKeyIsSealedInTheDatabaseAndComesBackForSigning() {
        service.generate();

        String stored = QuarkusTransaction.requiringNew().call(
                () -> OidcProvider.<OidcProvider>findById(OidcProvider.MICROSOFT).certKeyPem);
        // The test profile configures an encryption key.
        assertThat(stored).startsWith("enc$").doesNotContain("PRIVATE KEY");
        EntraCertificateService.Credential credential = service.activeCredential();
        assertThat(credential.keyPem()).contains("BEGIN PRIVATE KEY");
        assertThat(credential.certPem()).contains("BEGIN CERTIFICATE");
    }

    @Test
    void whatTheConsoleIsGivenCarriesNoKey() {
        EntraCertificateService.Info info = service.generate();

        assertThat(info.toString()).doesNotContain("PRIVATE KEY").doesNotContain("enc$");
        assertThat(service.certificatePem(false)).contains("BEGIN CERTIFICATE").doesNotContain("PRIVATE KEY");
    }

    @Test
    void preparingARenewalNeedsACertificateToRenew() {
        assertThatThrownBy(() -> service.prepareNext()).isInstanceOf(BadRequestException.class);
    }

    @Test
    void theRenewalSitsInTheSecondSlotWhileTheFirstKeepsSigningIn() {
        EntraCertificateService.Info first = service.generate();

        EntraCertificateService.Info renewing = service.prepareNext();

        assertThat(renewing.next()).isNotNull();
        assertThat(renewing.next().sha256()).isNotEqualTo(first.active().sha256());
        assertThat(renewing.active().sha256()).isEqualTo(first.active().sha256());
        assertThat(service.nextCredential().keyPem()).contains("BEGIN PRIVATE KEY");
    }

    @Test
    void preparingAgainReplacesAnUnusedRenewal() {
        service.generate();
        String once = service.prepareNext().next().sha256();

        String twice = service.prepareNext().next().sha256();

        assertThat(twice).isNotEqualTo(once);
    }

    @Test
    void switchingMakesTheRenewalTheActiveCertificateAndEmptiesTheSecondSlot() {
        service.generate();
        String renewal = service.prepareNext().next().sha256();

        EntraCertificateService.Info switched = service.switchToNext();

        assertThat(switched.active().sha256()).isEqualTo(renewal);
        assertThat(switched.next()).isNull();
        assertThat(service.activeCredential().certPem()).isNotNull();
    }

    @Test
    void switchingWithoutARenewalIsRefused() {
        service.generate();

        assertThatThrownBy(() -> service.switchToNext()).isInstanceOf(BadRequestException.class);
    }

    @Test
    void discardingTheRenewalLeavesTheActiveCertificate() {
        String active = service.generate().active().sha256();
        service.prepareNext();

        EntraCertificateService.Info info = service.discardNext();

        assertThat(info.next()).isNull();
        assertThat(info.active().sha256()).isEqualTo(active);
    }

    @Test
    void theCertificateMethodNeedsACertificate() {
        assertThatThrownBy(() -> service.setAuthMethod("certificate")).isInstanceOf(BadRequestException.class);

        service.generate();
        assertThat(service.setAuthMethod("certificate").authMethod()).isEqualTo("certificate");
    }

    @Test
    void theSecretMethodNeedsASecret() {
        service.generate();
        service.setAuthMethod("certificate");
        service.removeSecret();

        assertThatThrownBy(() -> service.setAuthMethod("secret")).isInstanceOf(BadRequestException.class);
    }

    @Test
    void microsoftCanBeEnabledWithACertificateAndNoSecret() {
        service.generate();
        service.setAuthMethod("certificate");
        service.removeSecret();
        QuarkusTransaction.requiringNew().run(() -> {
            OidcProvider p = OidcProvider.findById(OidcProvider.MICROSOFT);
            p.clientId = "client";
            p.tenantId = "tenant";
        });
        try {
            QuarkusTransaction.requiringNew().run(() -> providers.update("microsoft",
                    new OidcProviderDto.UpdateRequest(true, null, null, null, null), "test"));

            assertThat(QuarkusTransaction.requiringNew().call(
                    () -> OidcProvider.<OidcProvider>findById(OidcProvider.MICROSOFT).enabled)).isTrue();
        } finally {
            QuarkusTransaction.requiringNew().run(() -> {
                OidcProvider p = OidcProvider.findById(OidcProvider.MICROSOFT);
                p.enabled = false;
                p.clientId = null;
                p.tenantId = null;
            });
        }
    }

    @Test
    void anUnknownMethodIsRefused() {
        assertThatThrownBy(() -> service.setAuthMethod("magic")).isInstanceOf(BadRequestException.class);
    }

    @Test
    void theSecretCanGoOnlyWhileTheCertificateSignsIn() {
        service.generate();

        assertThatThrownBy(() -> service.removeSecret()).isInstanceOf(BadRequestException.class);

        service.setAuthMethod("certificate");
        EntraCertificateService.Info info = service.removeSecret();
        assertThat(info.secretSet()).isFalse();
        assertThat(info.authMethod()).isEqualTo("certificate");
    }
}
