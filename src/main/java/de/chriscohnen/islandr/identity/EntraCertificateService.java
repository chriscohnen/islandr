package de.chriscohnen.islandr.identity;

import de.chriscohnen.islandr.crypto.EncryptionService;
import de.chriscohnen.islandr.tls.SelfSignedCert;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;

/**
 * The hub's certificate for signing in to Microsoft Entra ID (entra-cert-auth). The hub makes the
 * key pair itself and hands out only the certificate; the private key stays in the database, as
 * {@code enc$…} when an encryption key is configured. A second slot holds the replacement, so a
 * renewal runs with both certificates registered in Entra and no sign-in fails in between.
 *
 * <p>Nothing here returns a key to a caller except {@link #activeCredential}, which the token
 * requests use and which no HTTP response may carry.
 */
@ApplicationScoped
public class EntraCertificateService {

    /** Microsoft recommends 2048; more is allowed and costs only a second at generation. */
    static final int KEY_BITS = 3072;
    /** As long as the longest client secret Entra allows. */
    static final int VALIDITY_DAYS = 730;
    private static final String SUBJECT = "Islandr hub";

    @Inject EncryptionService encryption;

    /** One certificate as the console shows it: thumbprints and expiry, never the key. */
    public record Slot(String sha256, String sha1, Instant notAfter) {}

    /** What the Identity page needs; carries no key material. */
    public record Info(String authMethod, boolean secretSet, Slot active, Slot next) {}

    /** The pair a token request signs with. */
    public record Credential(String certPem, String keyPem) {}

    public Info info() {
        OidcProvider p = microsoft();
        return new Info(p.authMethod, p.clientSecret != null && !p.clientSecret.isBlank(),
                slot(p.certPem, p.certNotAfter), slot(p.nextCertPem, p.nextCertNotAfter));
    }

    /** First certificate: refused when one exists, because replacing it silently would break sign-in. */
    @Transactional
    public Info generate() {
        OidcProvider p = microsoft();
        if (p.certPem != null) {
            throw new BadRequestException("a certificate exists already; prepare a new one to replace it");
        }
        SelfSignedCert.Material m = create();
        p.certPem = m.certPem();
        p.certKeyPem = seal(m.keyPem());
        p.certNotAfter = m.notAfter();
        return info();
    }

    /** Fills the second slot, replacing an earlier unused replacement. */
    @Transactional
    public Info prepareNext() {
        OidcProvider p = microsoft();
        if (p.certPem == null) {
            throw new BadRequestException("there is no certificate to replace; generate one first");
        }
        SelfSignedCert.Material m = create();
        p.nextCertPem = m.certPem();
        p.nextCertKeyPem = seal(m.keyPem());
        p.nextCertNotAfter = m.notAfter();
        return info();
    }

    /** Makes the replacement the certificate in use; the old one is gone from the hub. */
    @Transactional
    public Info switchToNext() {
        OidcProvider p = microsoft();
        if (p.nextCertPem == null) {
            throw new BadRequestException("no replacement certificate is prepared");
        }
        p.certPem = p.nextCertPem;
        p.certKeyPem = p.nextCertKeyPem;
        p.certNotAfter = p.nextCertNotAfter;
        clearNext(p);
        return info();
    }

    @Transactional
    public Info discardNext() {
        clearNext(microsoft());
        return info();
    }

    /** Chooses what the hub sends; refused when the chosen method has nothing to send. */
    @Transactional
    public Info setAuthMethod(String method) {
        OidcProvider p = microsoft();
        if (OidcProvider.AUTH_CERTIFICATE.equals(method)) {
            if (p.certPem == null) throw new BadRequestException("generate a certificate first");
        } else if (OidcProvider.AUTH_SECRET.equals(method)) {
            if (p.clientSecret == null || p.clientSecret.isBlank()) {
                throw new BadRequestException("there is no client secret to sign in with");
            }
        } else {
            throw new BadRequestException("unknown sign-in method: " + method);
        }
        p.authMethod = method;
        return info();
    }

    /** Deletes the stored secret; only while the certificate is what signs in. */
    @Transactional
    public Info removeSecret() {
        OidcProvider p = microsoft();
        if (!OidcProvider.AUTH_CERTIFICATE.equals(p.authMethod)) {
            throw new BadRequestException("the secret is what signs in; switch to the certificate first");
        }
        p.clientSecret = null;
        return info();
    }

    /** The certificate file for upload to Entra: public part only. */
    public String certificatePem(boolean next) {
        OidcProvider p = microsoft();
        String pem = next ? p.nextCertPem : p.certPem;
        if (pem == null) throw new BadRequestException("no such certificate");
        return pem;
    }

    /** Certificate and key in use, decrypted; {@code null} when none exists. */
    public Credential activeCredential() {
        OidcProvider p = microsoft();
        return p.certPem == null ? null : new Credential(p.certPem, unseal(p.certKeyPem));
    }

    /** The replacement, for the "check" step before switching; {@code null} when none is prepared. */
    public Credential nextCredential() {
        OidcProvider p = microsoft();
        return p.nextCertPem == null ? null : new Credential(p.nextCertPem, unseal(p.nextCertKeyPem));
    }

    private static OidcProvider microsoft() {
        return OidcProvider.findById(OidcProvider.MICROSOFT);
    }

    private static void clearNext(OidcProvider p) {
        p.nextCertPem = null;
        p.nextCertKeyPem = null;
        p.nextCertNotAfter = null;
    }

    private static SelfSignedCert.Material create() {
        try {
            return SelfSignedCert.generateRsa(SUBJECT, KEY_BITS, VALIDITY_DAYS);
        } catch (Exception e) {
            throw new IllegalStateException("the certificate could not be generated", e);
        }
    }

    private String seal(String keyPem) {
        return encryption.isConfigured() ? encryption.encrypt(keyPem) : keyPem;
    }

    private String unseal(String stored) {
        return encryption.isEncrypted(stored) ? encryption.decrypt(stored) : stored;
    }

    private static Slot slot(String pem, Instant notAfter) {
        if (pem == null) return null;
        try {
            X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
            byte[] der = cert.getEncoded();
            return new Slot(SelfSignedCert.fingerprint(der), hex("SHA-1", der), notAfter);
        } catch (Exception e) {
            throw new IllegalStateException("the stored certificate cannot be read", e);
        }
    }

    /** Colon-separated uppercase hex, the form the Entra portal shows for the SHA-1 thumbprint. */
    private static String hex(String algorithm, byte[] der) throws Exception {
        byte[] digest = MessageDigest.getInstance(algorithm).digest(der);
        StringBuilder out = new StringBuilder();
        for (byte b : digest) {
            if (out.length() > 0) out.append(':');
            out.append(String.format("%02X", b));
        }
        return out.toString();
    }
}
