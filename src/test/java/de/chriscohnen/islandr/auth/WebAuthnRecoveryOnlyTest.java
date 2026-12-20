package de.chriscohnen.islandr.auth;

import de.chriscohnen.islandr.user.User;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;

/**
 * F7: a security key opens the recovery identity, so only that identity may
 * enrol one, and the keys count only while the identity is switched on.
 */
@QuarkusTest
class WebAuthnRecoveryOnlyTest {

    private static final String HOST = "hub.islandr.internal";

    @Inject SessionService sessions;
    @Inject AdminBootstrap adminBootstrap;

    private String oidcAdminCookie;
    private String recoveryCookie;

    @BeforeEach
    @AfterEach
    @Transactional
    void wipe() {
        WebAuthnCredential.deleteAll();
    }

    @BeforeEach
    @Transactional
    void sessionsForBothKinds() {
        User u = User.createNew("Adina OrgAdmin", "adina-" + UUID.randomUUID() + "@firma.de");
        u.isAdmin = true;
        u.persist();
        oidcAdminCookie = sessions.create(Session.MICROSOFT, u.email, u.id).id;
        recoveryCookie = sessions.create(Session.LOCAL, adminBootstrap.userName(), null).id;
    }

    @Test
    void anOidcAdminCannotStartEnrolment() {
        given().cookie(SessionFilter.COOKIE_NAME, oidcAdminCookie).header("Host", HOST)
                .contentType("application/json").body("{}")
                .when().post("/api/v1/auth/webauthn/register/challenge")
                .then().statusCode(403);
    }

    @Test
    void anOidcAdminCannotFinishEnrolment() {
        given().cookie(SessionFilter.COOKIE_NAME, oidcAdminCookie).header("Host", HOST)
                .header("Origin", "https://" + HOST)
                .contentType("application/json").body("{\"response\": {\"id\": \"x\"}}")
                .when().post("/api/v1/auth/webauthn/register/verify")
                .then().statusCode(403);
    }

    @Test
    void theRecoveryAdminCanStartEnrolment() {
        given().cookie(SessionFilter.COOKIE_NAME, recoveryCookie).header("Host", HOST)
                .contentType("application/json").body("{}")
                .when().post("/api/v1/auth/webauthn/register/challenge")
                .then().statusCode(200).body("challenge", notNullValue());
    }

    @Test
    void anOidcAdminStillSeesAndRemovesKeys() {
        given().cookie(SessionFilter.COOKIE_NAME, oidcAdminCookie)
                .when().get("/api/v1/auth/webauthn").then().statusCode(200);
        given().cookie(SessionFilter.COOKIE_NAME, oidcAdminCookie)
                .when().delete("/api/v1/auth/webauthn/unknown").then().statusCode(404);
    }

    @Test
    void availabilityTellsTheConsoleWhoMayRegister() {
        given().cookie(SessionFilter.COOKIE_NAME, oidcAdminCookie).header("Host", HOST)
                .when().get("/api/v1/auth/webauthn/availability")
                .then().statusCode(200).body("canRegister", is(false));
        given().cookie(SessionFilter.COOKIE_NAME, recoveryCookie).header("Host", HOST)
                .when().get("/api/v1/auth/webauthn/availability")
                .then().statusCode(200).body("canRegister", is(true));
        given().header("Host", HOST)
                .when().get("/api/v1/auth/webauthn/availability")
                .then().statusCode(200).body("canRegister", is(false));
    }

    @Test
    void withoutAPasswordNoSessionIsTheRecoveryIdentity() {
        AdminBootstrap off = new AdminBootstrap();
        off.configuredUser = "admin";
        off.configuredPassword = Optional.empty();
        AuthContext a = new AuthContext("admin", null, Session.LOCAL, true,
                java.util.Set.of(), java.util.Set.of());
        assertThat(off.isRecoverySession(a)).isFalse();
        assertThat(adminBootstrap.isRecoverySession(a)).isTrue();
    }
}
