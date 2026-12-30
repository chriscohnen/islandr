package de.chriscohnen.islandr.acl;

import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.peer.Peer;
import de.chriscohnen.islandr.user.User;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import jakarta.transaction.Transactional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Consumer;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The topology under "My access" shows the user's own devices, connected or not, at the hub each of
 * them dials.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class MyAccessTopologyDevicesTest {

    private String run, userId, otherUserId, edgeId;
    private int lastOctet;

    @BeforeEach
    @Transactional
    void seed() {
        run = UUID.randomUUID().toString().substring(0, 8);
        lastOctet = 10;
        userId = user("Portal Devices");
        otherUserId = user("Somebody Else");
        EdgeHub edge = EdgeHub.createNew("Edge-" + run, 1.0, 1.0, null);
        edge.persist();
        edgeId = edge.id;
    }

    @AfterEach
    @Transactional
    void cleanup() {
        Peer.delete("userId in ?1", java.util.List.of(userId, otherUserId));
        EdgeHub.deleteById(edgeId);
        User.deleteById(userId);
        User.deleteById(otherUserId);
    }

    private String user(String name) {
        User u = User.createNew(name, name.toLowerCase().replace(' ', '-') + "-" + run + "@example.test");
        u.persist();
        return u.id;
    }

    @Transactional
    void device(String owner, String name, Consumer<Peer> with) {
        String key = (run + name + "A".repeat(43)).replace("-", "").substring(0, 43) + "=";
        Peer p = Peer.createNew(owner, name, key, "10.94.0." + lastOctet++);
        with.accept(p);
        p.persist();
    }

    private static Consumer<Peer> seen(Duration ago) {
        return p -> p.lastSeenAt = Instant.now().minus(ago);
    }

    private JsonPath topology() {
        return given().queryParam("userId", userId)
                .when().get("/api/v1/acl/my-resources/topology").then().statusCode(200).extract().jsonPath();
    }

    private static String statusOf(JsonPath body, String name) {
        return body.getString("livePeers.find { it.name == '" + name + "' }.connectionStatus");
    }

    @Test
    void ownDevicesAreConnectedOrNot_nothingInBetween() {
        device(userId, "laptop", seen(Duration.ofMinutes(1)));
        // The admin's diagram calls this one stale. For its owner the tunnel is simply not up.
        device(userId, "phone", seen(Duration.ofHours(2)));
        device(userId, "tablet", seen(Duration.ofDays(9)));
        device(userId, "new", p -> { });

        JsonPath body = topology();

        assertThat(body.getList("livePeers.name", String.class)).containsExactlyInAnyOrder("laptop", "phone", "tablet", "new");
        assertThat(statusOf(body, "laptop")).isEqualTo("CONNECTED");
        assertThat(statusOf(body, "phone")).isEqualTo("DISCONNECTED");
        assertThat(statusOf(body, "tablet")).isEqualTo("DISCONNECTED");
        assertThat(statusOf(body, "new")).isEqualTo("DISCONNECTED");
    }

    @Test
    void onlyDevicesThatAreInUse_andOnlyTheUsersOwn() {
        device(userId, "laptop", seen(Duration.ofMinutes(1)));
        device(userId, "switched-off", p -> p.enabled = false);
        device(userId, "removed-by-owner", p -> p.deletionRequestedAt = Instant.now());
        device(otherUserId, "not-mine", seen(Duration.ofMinutes(1)));

        assertThat(topology().getList("livePeers.name", String.class)).containsExactly("laptop");
    }

    @Test
    void aDeviceIsDrawnAtTheHubItDials_evenWithoutANetworkThere() {
        device(userId, "at-the-edge", p -> p.edgeHubId = edgeId);

        JsonPath body = topology();

        assertThat(body.getString("livePeers[0].edgeHubId")).isEqualTo(edgeId);
        assertThat(body.getList("edgeHubs.id", String.class)).containsExactly(edgeId);
    }

    @Test
    void addressesStayInTheDeviceList() {
        device(userId, "laptop", seen(Duration.ofMinutes(1)));

        JsonPath body = topology();

        assertThat(body.getList("livePeers")).hasSize(1);
        assertThat(body.getString("livePeers[0].assignedIp")).isNull();
        assertThat(body.getString("livePeers[0].dnsFqdn")).isNull();
    }
}
