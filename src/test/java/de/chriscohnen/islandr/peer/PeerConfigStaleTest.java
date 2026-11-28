package de.chriscohnen.islandr.peer;

import de.chriscohnen.islandr.acl.Site;
import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.settings.SettingsService;
import de.chriscohnen.islandr.user.User;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * myaccess-stale-config-hint: a device whose configuration was handed out before a network
 * was added is flagged; one that never had a configuration issued is not (no false alarm
 * for every device that existed before the fingerprint did).
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class PeerConfigStaleTest {

    @Inject PeerService peers;
    @Inject SettingsService settings;

    private String siteId;
    private String userId;
    private String savedMode;

    /** Manual AllowedIPs never change when a network is added; the hint is for the computed kind. */
    @BeforeEach
    void computedAllowedIps() {
        savedMode = QuarkusTransaction.requiringNew().call(() -> {
            String old = settings.get().allowedIpsMode;
            settings.get().allowedIpsMode = "AUTO";
            return old;
        });
    }

    @AfterEach
    void cleanUp() {
        QuarkusTransaction.requiringNew().run(() -> {
            if (siteId != null) Site.deleteById(siteId);
            if (userId != null) User.deleteById(userId);
            settings.get().allowedIpsMode = savedMode;
        });
        siteId = null;
        userId = null;
    }

    private String createPeer() {
        userId = given().contentType("application/json")
                .body("{ \"name\": \"Stale Test\", \"email\": \"stale-" + UUID.randomUUID() + "@example.com\" }")
                .when().post("/api/v1/users").then().statusCode(201).extract().path("id");
        String ip = given().when().get("/api/v1/peers/next-ip").then().statusCode(200).extract().path("assignedIp");
        return given().contentType("application/json")
                .body("{ \"name\": \"laptop\", \"assignedIp\": \"" + ip + "\" }")
                .when().post("/api/v1/users/" + userId + "/peers").then().statusCode(201).extract().path("peer.id");
    }

    private boolean stale(String peerId) {
        return QuarkusTransaction.requiringNew().call(() ->
                !peers.staleConfigPeerIds(List.of(Peer.<Peer>findById(peerId))).isEmpty());
    }

    private void addExternalNetwork() {
        siteId = QuarkusTransaction.requiringNew().call(() -> {
            Site s = Site.createNew("StaleNet-" + UUID.randomUUID().toString().substring(0, 6), "198.51.100.7/32", null);
            s.kind = Site.KIND_EXTERNAL;
            s.persist();
            return s.id;
        });
    }

    @Test
    void aNetworkAddedAfterTheConfigWasIssued_makesTheDeviceStale() {
        String peerId = createPeer();
        assertThat(stale(peerId)).as("just issued at creation").isFalse();

        addExternalNetwork();

        assertThat(stale(peerId)).isTrue();
    }

    @Test
    void downloadingTheConfigAgain_clearsTheHint() {
        String peerId = createPeer();
        addExternalNetwork();
        assertThat(stale(peerId)).isTrue();

        given().when().get("/api/v1/peers/" + peerId + "/conf").then().statusCode(200);

        assertThat(stale(peerId)).isFalse();
    }

    @Test
    void aDeviceWithNoIssuedConfig_isNeverStale() {
        String peerId = createPeer();
        QuarkusTransaction.requiringNew().run(() -> Peer.<Peer>findById(peerId).configAllowedIpsHash = null);
        addExternalNetwork();

        assertThat(stale(peerId)).isFalse();
    }

    /** The supernet is how an installation avoids touching every device: a network inside it changes
     *  nothing, a partner network outside it does. */
    @Test
    void aNetworkInsideTheSupernet_leavesTheDeviceCurrent_oneOutsideDoesNot() {
        String old = QuarkusTransaction.requiringNew().call(() -> {
            String was = settings.get().splitSupernet;
            settings.get().splitSupernet = "198.51.0.0/16";
            return was;
        });
        try {
            String peerId = createPeer();
            addExternalNetwork();   // 198.51.100.7/32 lies inside 198.51.0.0/16
            assertThat(stale(peerId)).as("inside the supernet").isFalse();

            QuarkusTransaction.requiringNew().run(() -> settings.get().splitSupernet = "10.0.0.0/8");
            assertThat(stale(peerId)).as("the supernet no longer covers the partner").isTrue();
        } finally {
            QuarkusTransaction.requiringNew().run(() -> settings.get().splitSupernet = old);
        }
    }

    @Test
    void theFingerprint_ignoresOrderAndSpacing() {
        assertThat(PeerService.allowedIpsFingerprint("10.0.0.0/8, 192.168.1.0/24"))
                .isEqualTo(PeerService.allowedIpsFingerprint("192.168.1.0/24,10.0.0.0/8"));
        assertThat(PeerService.allowedIpsFingerprint("10.0.0.0/8"))
                .isNotEqualTo(PeerService.allowedIpsFingerprint("10.0.0.0/8,198.51.100.7/32"));
    }
}
