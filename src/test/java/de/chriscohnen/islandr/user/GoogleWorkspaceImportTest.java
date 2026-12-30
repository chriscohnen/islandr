package de.chriscohnen.islandr.user;

import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.identity.FakeHttpFetcher;
import de.chriscohnen.islandr.settings.Settings;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.security.KeyPairGenerator;
import java.util.Base64;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/** The preview of the directory import: what it calls new, and what it says when Google refuses. */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class GoogleWorkspaceImportTest {

    private static final String TOKEN_URL = "https://oauth2.googleapis.com/token";
    private static final String DIRECTORY = "https://admin.googleapis.com/admin/directory/v1/users?domain=example.com"
            + "&maxResults=500&projection=basic"
            + "&fields=users(primaryEmail,name/fullName,suspended,archived,thumbnailPhotoUrl),nextPageToken";

    @Inject FakeHttpFetcher http;

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        String key = Base64.getEncoder().encodeToString(g.generateKeyPair().getPrivate().getEncoded());
        access("{\"client_email\":\"sync@project.iam.gserviceaccount.com\",\"private_key\":\"" + key + "\"}", "admin@example.com");
        http.reset();
        http.postFormStub(TOKEN_URL, 200, "{\"access_token\":\"directory-token\"}", null);
    }

    @AfterEach
    void tearDown() { access(null, null); }

    private static void access(String json, String email) {
        QuarkusTransaction.requiringNew().run(() -> {
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            s.googleWsServiceAccountJson = json;
            s.googleWsImpersonationEmail = email;
        });
    }

    @Test
    void suspendedAndArchivedAccountsAreNotOfferedAsNew() {
        http.stubJson(DIRECTORY, 200, """
                {"users":[{"primaryEmail":"gwsi-a@example.com","suspended":false,"archived":false},
                          {"primaryEmail":"gwsi-b@example.com","suspended":true,"archived":false},
                          {"primaryEmail":"gwsi-c@example.com","suspended":false,"archived":true}]}""");

        given().when().get("/api/v1/users/import/google").then().statusCode(200)
                .body("users[0].status", equalTo("new"))
                .body("users[1].status", equalTo("suspended"))
                .body("users[2].status", equalTo("suspended"));
    }

    @Test
    void aRefusalIsShownInGooglesWords_withoutTheJsonAroundThem() {
        http.stubJson(DIRECTORY, 403, "{\"error\":{\"code\":403,\"message\":\"Not Authorized to access this resource/api\"}}");

        given().when().get("/api/v1/users/import/google").then().statusCode(502)
                .body("error", allOf(containsString("Not Authorized to access this resource/api"), not(containsString("{"))));
    }
}
