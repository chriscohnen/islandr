package de.chriscohnen.islandr.peer;

import de.chriscohnen.islandr.auth.Session;
import de.chriscohnen.islandr.auth.SessionFilter;
import de.chriscohnen.islandr.auth.SessionService;
import de.chriscohnen.islandr.settings.SettingsService;
import de.chriscohnen.islandr.user.User;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

/** psk-default-on: an owner adds a pre-shared key to a device afterwards, and a key rotation brings a fresh one. */
@QuarkusTest
class MyPeerPresharedKeyTest {

    @Inject SessionService sessions;
    @Inject SettingsService settings;

    private final List<String> createdUserIds = new ArrayList<>();
    private String currentUserId;

    @BeforeEach
    void reset() {
        RestAssured.requestSpecification = null;
    }

    @AfterEach
    @Transactional
    void cleanup() {
        for (String userId : createdUserIds) {
            Peer.delete("userId", userId);
            Session.delete("userId", userId);
            User.deleteById(userId);
        }
        createdUserIds.clear();
    }

    private String session() {
        String userId = QuarkusTransaction.requiringNew().call(() -> {
            User u = User.createNew("Portal User", "psk-" + UUID.randomUUID() + "@firma.de");
            u.isAdmin = false;
            u.persist();
            return u.id;
        });
        createdUserIds.add(userId);
        currentUserId = userId;
        return sessions.create(Session.MICROSOFT, "principal-" + userId.substring(0, 6), userId).id;
    }

    private String peerWithoutPsk() {
        return QuarkusTransaction.requiringNew().call(() -> {
            byte[] k = new byte[32];
            new java.security.SecureRandom().nextBytes(k);
            Peer p = Peer.createNew(currentUserId, "psk-device",
                    java.util.Base64.getEncoder().encodeToString(k), TestPeerIps.next());
            p.persist();
            return p.id;
        });
    }

    private Peer reload(String id) {
        return QuarkusTransaction.requiringNew().call(() -> {
            Peer.getEntityManager().clear();
            return Peer.findById(id);
        });
    }

    @Test
    void ownerAddsAPresharedKey_andGetsItInTheConfiguration() {
        String cookie = session();
        String peerId = peerWithoutPsk();
        assertThat(reload(peerId).presharedKey).isNull();

        given().cookie(SessionFilter.COOKIE_NAME, cookie)
                .when().post("/api/v1/peers/mine/" + peerId + "/preshared-key")
                .then().statusCode(200)
                .body("peer.hasPresharedKey", equalTo(true))
                .body("presharedKey", notNullValue());

        Peer after = reload(peerId);
        assertThat(after.presharedKey).isNotBlank();
        assertThat(after.pskRotatedAt).isNotNull();
    }

    @Test
    void anotherUsersDevice_is404() {
        session();
        String peerId = peerWithoutPsk();
        String otherCookie = session();

        given().cookie(SessionFilter.COOKIE_NAME, otherCookie)
                .when().post("/api/v1/peers/mine/" + peerId + "/preshared-key")
                .then().statusCode(404);
        assertThat(reload(peerId).presharedKey).isNull();
    }

    @Test
    void rotatingThePublicKey_bringsAFreshPresharedKey() {
        String cookie = session();
        String peerId = peerWithoutPsk();
        String newKey = java.util.Base64.getEncoder().encodeToString(new byte[]{
                1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16,
                17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, (byte) (System.nanoTime() & 0x7f)});

        given().cookie(SessionFilter.COOKIE_NAME, cookie)
                .contentType("application/json")
                .body("{\"publicKey\":\"" + newKey + "\"}")
                .when().put("/api/v1/peers/mine/" + peerId + "/public-key")
                .then().statusCode(200)
                .body("hasPresharedKey", equalTo(true));

        assertThat(reload(peerId).presharedKey).isNotBlank();
    }

    @Test
    void theDefaultForNewDevicesFollowsTheSetting() {
        String cookie = session();
        try {
            QuarkusTransaction.requiringNew().run(() -> settings.get().pskByDefault = false);
            given().cookie(SessionFilter.COOKIE_NAME, cookie)
                    .contentType("application/json")
                    .body("{\"name\":\"no-psk-device\",\"deviceType\":\"laptop\"}")
                    .when().post("/api/v1/peers/mine")
                    .then().statusCode(201)
                    .body("peer.hasPresharedKey", equalTo(false));

            QuarkusTransaction.requiringNew().run(() -> settings.get().pskByDefault = true);
            given().cookie(SessionFilter.COOKIE_NAME, cookie)
                    .contentType("application/json")
                    .body("{\"name\":\"psk-device-2\",\"deviceType\":\"laptop\"}")
                    .when().post("/api/v1/peers/mine")
                    .then().statusCode(201)
                    .body("peer.hasPresharedKey", equalTo(true));
        } finally {
            QuarkusTransaction.requiringNew().run(() -> settings.get().pskByDefault = true);
        }
    }
}
