package de.chriscohnen.islandr.identity;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The signed JWT the hub presents to Microsoft Entra ID in place of a client secret
 * ({@code client_assertion_type = urn:ietf:params:oauth:client-assertion-type:jwt-bearer}).
 * Pure JDK {@code java.security} and Jackson, no JOSE library, as the ACME client
 * does in {@code acme/Jws}.
 *
 * <p>RS256 ({@code SHA256withRSA}) rather than PS256: it needs no signature
 * parameters, which keeps it unproblematic in the native image. Entra's own
 * documentation names PS256 while a Microsoft answer says RS256 is expected; which
 * one a tenant takes is answered by the tenant, so switching is this one constant.
 */
public final class ClientAssertion {

    private static final String ALGORITHM = "RS256";
    private static final String JCA_ALGORITHM = "SHA256withRSA";
    /** Entra allows at most ten minutes between {@code nbf} and {@code exp}; five leave room for clock skew. */
    private static final long LIFETIME_SECONDS = 300;

    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();
    private static final ObjectMapper JSON = new ObjectMapper();

    private ClientAssertion() {}

    /**
     * @param clientId  the app registration's application (client) id; becomes {@code iss} and {@code sub}
     * @param audience  the tenant's token endpoint, {@code aud}
     * @param certPem   the certificate Entra has on the app registration
     * @param keyPem    its private key, PKCS#8 PEM
     * @param now       issue time, a parameter so tests can pin it
     * @throws IllegalArgumentException if either PEM is unusable or the key is not RSA; the
     *         message never contains key material
     */
    public static String create(String clientId, String audience, String certPem, String keyPem, Instant now) {
        X509Certificate cert = certificate(certPem);
        PrivateKey key = privateKey(keyPem);

        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", ALGORITHM);
        header.put("typ", "JWT");
        header.put("x5t#S256", thumbprint(cert));

        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("aud", audience);
        claims.put("iss", clientId);
        claims.put("sub", clientId);
        claims.put("jti", UUID.randomUUID().toString());
        claims.put("nbf", now.getEpochSecond());
        claims.put("iat", now.getEpochSecond());
        claims.put("exp", now.getEpochSecond() + LIFETIME_SECONDS);

        try {
            String signingInput = B64URL.encodeToString(JSON.writeValueAsBytes(header))
                    + "." + B64URL.encodeToString(JSON.writeValueAsBytes(claims));
            Signature signer = Signature.getInstance(JCA_ALGORITHM);
            signer.initSign(key);
            signer.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signingInput + "." + B64URL.encodeToString(signer.sign());
        } catch (Exception e) {
            throw new IllegalArgumentException("the client assertion could not be signed");
        }
    }

    /** Base64url of SHA-256 over the DER certificate: the {@code x5t#S256} header. */
    static String thumbprint(X509Certificate cert) {
        try {
            return B64URL.encodeToString(MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()));
        } catch (Exception e) {
            throw new IllegalArgumentException("the certificate could not be read");
        }
    }

    private static X509Certificate certificate(String pem) {
        try {
            X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
            if (!(cert.getPublicKey() instanceof RSAPublicKey)) {
                throw new IllegalArgumentException("Entra ID accepts RSA certificates only");
            }
            return cert;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("the certificate could not be read");
        }
    }

    private static PrivateKey privateKey(String pem) {
        try {
            String body = pem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
            return KeyFactory.getInstance("RSA")
                    .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(body)));
        } catch (Exception e) {
            // No detail from the cause: a parser message can quote the input.
            throw new IllegalArgumentException("the private key could not be read");
        }
    }
}
