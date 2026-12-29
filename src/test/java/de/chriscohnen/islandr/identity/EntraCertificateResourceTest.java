package de.chriscohnen.islandr.identity;

import de.chriscohnen.islandr.audit.AuditLog;
import de.chriscohnen.islandr.auth.AdminSessionExtension;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

/**
 * entra-cert-auth, step 5 (REST): the console drives the certificate through these endpoints.
 * What it gets back, and what lands in the audit log, never contains a key.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class EntraCertificateResourceTest {

    private static final String BASE = "/api/v1/identity/providers/microsoft/certificate";

    @Inject FakeHttpFetcher http;

    @BeforeEach
    void setUp() {
        http.reset();
        reset();
        QuarkusTransaction.requiringNew().run(() -> {
            OidcProvider p = OidcProvider.findById(OidcProvider.MICROSOFT);
            p.clientSecret = "the-secret";
            p.clientId = "client";
            p.tenantId = "44444444-4444-4444-4444-444444444444";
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
            p.clientId = null;
            p.tenantId = null;
            p.certPem = null;
            p.certKeyPem = null;
            p.certNotAfter = null;
            p.nextCertPem = null;
            p.nextCertKeyPem = null;
            p.nextCertNotAfter = null;
        });
    }

    @Test
    void nothingIsThereAtFirst() {
        given().when().get(BASE).then().statusCode(200)
                .body("authMethod", org.hamcrest.Matchers.equalTo("secret"))
                .body("secretSet", org.hamcrest.Matchers.equalTo(true))
                .body("active", nullValue())
                .body("next", nullValue());
    }

    @Test
    void generatingAnswersWithThumbprintsAndNoKey() {
        String body = given().when().post(BASE + "/generate").then().statusCode(200)
                .body("active.sha256", notNullValue())
                .body("active.sha1", notNullValue())
                .body("active.notAfter", notNullValue())
                .extract().asString();

        assertThat(body).doesNotContain("PRIVATE KEY").doesNotContain("enc$").doesNotContain("keyPem");
    }

    @Test
    void aSecondGenerateIsRefused() {
        given().when().post(BASE + "/generate").then().statusCode(200);

        given().when().post(BASE + "/generate").then().statusCode(400);
    }

    @Test
    void theDownloadIsTheCertificateOnly() {
        given().when().post(BASE + "/generate").then().statusCode(200);

        given().when().get(BASE + "/download").then().statusCode(200)
                .header("Content-Disposition", containsString("islandr-entra.pem"))
                .body(containsString("BEGIN CERTIFICATE"))
                .body(not(containsString("PRIVATE KEY")));
    }

    @Test
    void theReplacementRunsThroughPrepareAndSwitch() {
        String first = given().when().post(BASE + "/generate").path("active.sha256");

        String next = given().when().post(BASE + "/prepare").then().statusCode(200)
                .extract().path("next.sha256");
        assertThat(next).isNotEqualTo(first);

        given().when().get(BASE + "/download?next=true").then().statusCode(200)
                .header("Content-Disposition", containsString("islandr-entra-next.pem"));

        given().when().post(BASE + "/switch").then().statusCode(200)
                .body("active.sha256", org.hamcrest.Matchers.equalTo(next))
                .body("next", nullValue());
    }

    @Test
    void discardingTheReplacementKeepsTheCertificateInUse() {
        String first = given().when().post(BASE + "/generate").path("active.sha256");
        given().when().post(BASE + "/prepare").then().statusCode(200);

        given().when().delete(BASE + "/next").then().statusCode(200)
                .body("next", nullValue())
                .body("active.sha256", org.hamcrest.Matchers.equalTo(first));
    }

    @Test
    void theMethodAndTheSecretFollowTheRules() {
        given().contentType("application/json").body("{\"method\":\"certificate\"}")
                .when().put(BASE + "/method").then().statusCode(400);
        given().when().delete(BASE + "/secret").then().statusCode(400);

        given().when().post(BASE + "/generate").then().statusCode(200);
        given().contentType("application/json").body("{\"method\":\"certificate\"}")
                .when().put(BASE + "/method").then().statusCode(200)
                .body("authMethod", org.hamcrest.Matchers.equalTo("certificate"));
        given().when().delete(BASE + "/secret").then().statusCode(200)
                .body("secretSet", org.hamcrest.Matchers.equalTo(false));
    }

    /** The overview reads the provider, not the certificate: it must not call a removed secret missing. */
    @Test
    void theProviderSaysWhenTheCertificateIsInUse() {
        String provider = "/api/v1/identity/providers/microsoft";
        given().when().post(BASE + "/generate").then().statusCode(200);
        given().when().get(provider).then().statusCode(200)
                .body("certificateInUse", org.hamcrest.Matchers.equalTo(false));

        given().contentType("application/json").body("{\"method\":\"certificate\"}")
                .when().put(BASE + "/method").then().statusCode(200);
        given().when().delete(BASE + "/secret").then().statusCode(200);

        given().when().get(provider).then().statusCode(200)
                .body("certificateInUse", org.hamcrest.Matchers.equalTo(true))
                .body("clientSecretSet", org.hamcrest.Matchers.equalTo(false));
    }

    @Test
    void checkingAsksMicrosoftWithAnAssertion() {
        String tokenUrl = "https://login.microsoftonline.com/44444444-4444-4444-4444-444444444444/oauth2/v2.0/token";
        http.postFormStub(tokenUrl, 200, "{\"access_token\":\"x\"}", null);
        given().when().post(BASE + "/generate").then().statusCode(200);

        given().when().post(BASE + "/check").then().statusCode(200)
                .body("field", org.hamcrest.Matchers.equalTo("certificate"))
                .body("status", org.hamcrest.Matchers.equalTo("ok"));
        assertThat(FakeHttpFetcher.calls).anySatisfy(c -> {
            assertThat(c.url()).isEqualTo(tokenUrl);
            assertThat(c.form()).containsKey("client_assertion").doesNotContainKey("client_secret");
        });
    }

    @Test
    void checkingTheReplacementNeedsOne() {
        given().when().post(BASE + "/generate").then().statusCode(200);

        given().when().post(BASE + "/check?next=true").then().statusCode(400);
    }

    @Test
    void theAuditLogNamesWhatHappenedAndHoldsNoKey() {
        given().when().post(BASE + "/generate").then().statusCode(200);
        given().when().post(BASE + "/prepare").then().statusCode(200);

        List<AuditLog> rows = QuarkusTransaction.requiringNew().call(() ->
                AuditLog.<AuditLog>list("action like 'oidc_provider.certificate_%'"));
        assertThat(rows).extracting(r -> r.action)
                .contains("oidc_provider.certificate_generate", "oidc_provider.certificate_prepare");
        assertThat(rows).allSatisfy(r -> assertThat(String.valueOf(r.metaJson))
                .doesNotContain("PRIVATE KEY").doesNotContain("enc$"));
    }

    @Test
    void withoutASessionNothingIsAnswered() {
        RequestSpecification before = RestAssured.requestSpecification;
        RestAssured.requestSpecification = null;
        try {
            given().when().get(BASE).then().statusCode(401);
            given().when().post(BASE + "/generate").then().statusCode(401);
        } finally {
            RestAssured.requestSpecification = before;
        }
    }
}
