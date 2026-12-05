package de.chriscohnen.islandr.tls;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The RSA certificate the hub presents to Microsoft Entra ID in place of a client
 * secret (entra-cert-auth, step 1). Entra accepts RSA only, so the EC certificate
 * of the console cannot serve.
 *
 * <p>As in {@link SelfSignedCertTest}, the output is read back with the JDK's own
 * X.509 parser: the party that must accept it is Microsoft, not this class.
 */
class SelfSignedCertRsaTest {

    @Test
    void theCertificateParsesAndVerifiesAgainstItself() throws Exception {
        SelfSignedCert.Material m = SelfSignedCert.generateRsa("Islandr hub", 2048, 730);

        X509Certificate cert = parse(m.certPem());
        cert.verify(cert.getPublicKey());
        cert.checkValidity();
        assertThat(cert.getSigAlgName()).isEqualToIgnoringCase("SHA256withRSA");
        assertThat(cert.getSubjectX500Principal()).isEqualTo(cert.getIssuerX500Principal());
        assertThat(cert.getSubjectX500Principal().getName()).isEqualTo("CN=Islandr hub");
    }

    @Test
    void theKeyHasTheRequestedSize() throws Exception {
        SelfSignedCert.Material m = SelfSignedCert.generateRsa("Islandr hub", 3072, 730);

        RSAPublicKey key = (RSAPublicKey) parse(m.certPem()).getPublicKey();
        assertThat(key.getModulus().bitLength()).isEqualTo(3072);
    }

    @Test
    void thePrivateKeyBelongsToTheCertificate() throws Exception {
        SelfSignedCert.Material m = SelfSignedCert.generateRsa("Islandr hub", 2048, 730);
        X509Certificate cert = parse(m.certPem());
        PrivateKey key = privateKey(m.keyPem());

        byte[] data = "assertion".getBytes(StandardCharsets.UTF_8);
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(key);
        signer.update(data);
        byte[] signature = signer.sign();

        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(cert.getPublicKey());
        verifier.update(data);
        assertThat(verifier.verify(signature)).isTrue();
    }

    @Test
    void theValidityMatchesTheRequestedDaysAndStartsBackdated() throws Exception {
        SelfSignedCert.Material m = SelfSignedCert.generateRsa("Islandr hub", 2048, 730);
        X509Certificate cert = parse(m.certPem());

        // Backdated by an hour, so a hub whose clock runs slightly behind Entra's
        // is not rejected the minute the certificate exists.
        assertThat(cert.getNotBefore().toInstant()).isBefore(Instant.now());
        long days = ChronoUnit.DAYS.between(cert.getNotBefore().toInstant(), cert.getNotAfter().toInstant());
        assertThat(days).isEqualTo(730);
        assertThat(m.notAfter().getEpochSecond()).isEqualTo(cert.getNotAfter().toInstant().getEpochSecond());
    }

    @Test
    void theFingerprintIsTheSha256OfTheDerCertificate() throws Exception {
        SelfSignedCert.Material m = SelfSignedCert.generateRsa("Islandr hub", 2048, 730);

        assertThat(m.sha256Fingerprint())
                .isEqualTo(SelfSignedCert.fingerprint(parse(m.certPem()).getEncoded()));
    }

    @Test
    void twoCertificatesNeverShareAKeyOrASerial() throws Exception {
        X509Certificate a = parse(SelfSignedCert.generateRsa("Islandr hub", 2048, 730).certPem());
        X509Certificate b = parse(SelfSignedCert.generateRsa("Islandr hub", 2048, 730).certPem());

        assertThat(a.getPublicKey()).isNotEqualTo(b.getPublicKey());
        assertThat(a.getSerialNumber()).isNotEqualTo(b.getSerialNumber());
    }

    @Test
    void aKeySmallerThan2048BitsIsRefused() {
        assertThatThrownBy(() -> SelfSignedCert.generateRsa("Islandr hub", 1024, 730))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aBlankNameIsRefused() {
        assertThatThrownBy(() -> SelfSignedCert.generateRsa(" ", 2048, 730))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static X509Certificate parse(String pem) throws Exception {
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
    }

    private static PrivateKey privateKey(String pem) throws Exception {
        String body = pem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        return KeyFactory.getInstance("RSA")
                .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(body)));
    }
}
