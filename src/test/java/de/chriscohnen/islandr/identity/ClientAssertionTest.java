package de.chriscohnen.islandr.identity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.chriscohnen.islandr.tls.SelfSignedCert;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The signed token the hub sends to Entra ID instead of a client secret
 * (entra-cert-auth, step 2). Entra's rules: header carries the certificate's
 * SHA-256 thumbprint as {@code x5t#S256}; {@code iss} and {@code sub} are the
 * client id, {@code aud} the token endpoint, {@code jti} is unique, and the token
 * lives for minutes, not hours.
 */
class ClientAssertionTest {

    private static final String CLIENT_ID = "11111111-2222-3333-4444-555555555555";
    private static final String AUDIENCE =
            "https://login.microsoftonline.com/contoso.onmicrosoft.com/oauth2/v2.0/token";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static SelfSignedCert.Material material;

    @BeforeAll
    static void generate() throws Exception {
        material = SelfSignedCert.generateRsa("Islandr hub", 2048, 730);
    }

    @Test
    void theSignatureVerifiesWithTheCertificatesPublicKey() throws Exception {
        String jwt = ClientAssertion.create(CLIENT_ID, AUDIENCE, material.certPem(), material.keyPem(), Instant.now());

        String[] parts = jwt.split("\\.");
        assertThat(parts).hasSize(3);
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(parse(material.certPem()).getPublicKey());
        verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertThat(verifier.verify(Base64.getUrlDecoder().decode(parts[2]))).isTrue();
    }

    @Test
    void theHeaderNamesTheAlgorithmAndTheCertificateThumbprint() throws Exception {
        String jwt = ClientAssertion.create(CLIENT_ID, AUDIENCE, material.certPem(), material.keyPem(), Instant.now());

        JsonNode header = part(jwt, 0);
        assertThat(header.get("alg").asText()).isEqualTo("RS256");
        assertThat(header.get("typ").asText()).isEqualTo("JWT");
        byte[] der = parse(material.certPem()).getEncoded();
        String thumbprint = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(MessageDigest.getInstance("SHA-256").digest(der));
        assertThat(header.get("x5t#S256").asText()).isEqualTo(thumbprint);
    }

    @Test
    void theClaimsIdentifyTheAppAndTheTokenEndpoint() throws Exception {
        Instant now = Instant.parse("2026-12-05T12:00:00Z");
        String jwt = ClientAssertion.create(CLIENT_ID, AUDIENCE, material.certPem(), material.keyPem(), now);

        JsonNode claims = part(jwt, 1);
        assertThat(claims.get("iss").asText()).isEqualTo(CLIENT_ID);
        assertThat(claims.get("sub").asText()).isEqualTo(CLIENT_ID);
        assertThat(claims.get("aud").asText()).isEqualTo(AUDIENCE);
        assertThat(claims.get("nbf").asLong()).isEqualTo(now.getEpochSecond());
        assertThat(claims.get("iat").asLong()).isEqualTo(now.getEpochSecond());
    }

    @Test
    void theTokenLivesFiveMinutes_wellInsideTheTenEntraAllows() throws Exception {
        Instant now = Instant.parse("2026-12-05T12:00:00Z");
        String jwt = ClientAssertion.create(CLIENT_ID, AUDIENCE, material.certPem(), material.keyPem(), now);

        JsonNode claims = part(jwt, 1);
        assertThat(claims.get("exp").asLong() - claims.get("nbf").asLong()).isEqualTo(300);
    }

    @Test
    void everyAssertionHasItsOwnId() throws Exception {
        Instant now = Instant.now();
        String first = part(ClientAssertion.create(CLIENT_ID, AUDIENCE, material.certPem(), material.keyPem(), now), 1)
                .get("jti").asText();
        String second = part(ClientAssertion.create(CLIENT_ID, AUDIENCE, material.certPem(), material.keyPem(), now), 1)
                .get("jti").asText();

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void aCertificateThatIsNotRsaIsRefused() throws Exception {
        SelfSignedCert.Material ec = SelfSignedCert.generate(java.util.List.of("hub.example"), 30);

        assertThatThrownBy(() -> ClientAssertion.create(CLIENT_ID, AUDIENCE, ec.certPem(), ec.keyPem(), Instant.now()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void garbageInPlaceOfAKeyIsRefusedWithoutEchoingIt() {
        assertThatThrownBy(() -> ClientAssertion.create(CLIENT_ID, AUDIENCE, material.certPem(), "not a key", Instant.now()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("not a key");
    }

    private static JsonNode part(String jwt, int index) throws Exception {
        return JSON.readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[index]));
    }

    private static X509Certificate parse(String pem) throws Exception {
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
    }
}
