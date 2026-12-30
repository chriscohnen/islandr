package de.chriscohnen.islandr.user;

import de.chriscohnen.islandr.audit.AuditLog;
import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.peer.Peer;
import de.chriscohnen.islandr.peer.PendingPeerRemoval;
import de.chriscohnen.islandr.peer.PendingPeerRemovals;
import de.chriscohnen.islandr.settings.SettingsService;
import de.chriscohnen.islandr.wg.MockWgAdapter;
import de.chriscohnen.islandr.wg.WgAdapter;
import io.quarkus.arc.ClientProxy;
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
 * BR-044: deleting a user takes their devices off the WireGuard interface. The foreign key
 * removes the rows on its own, and with them the last trace of the keys, so a device that is not
 * taken off at that moment stays connected and nothing asks for its removal again.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class UserDeleteRemovesDevicesTest {

    private static final String IFACE = "wg0";

    @Inject WgAdapter wgAdapter;
    @Inject PendingPeerRemovals pending;
    @Inject SettingsService settings;

    private boolean savedDryRun;

    private MockWgAdapter wg() {
        return (MockWgAdapter) ClientProxy.unwrap(wgAdapter);
    }

    @BeforeEach
    void writesOn() {
        savedDryRun = QuarkusTransaction.requiringNew().call(() -> {
            boolean old = settings.get().firewallDryRun;
            settings.get().firewallDryRun = false;
            PendingPeerRemoval.deleteAll();
            return old;
        });
    }

    @AfterEach
    void cleanup() {
        wg().forceUnavailable = false;
        QuarkusTransaction.requiringNew().run(() -> {
            settings.get().firewallDryRun = savedDryRun;
            PendingPeerRemoval.deleteAll();
            Peer.delete("name like ?1", "userdel-%");
            User.delete("email like ?1", "userdel-%@example.test");
        });
    }

    private record Device(String id, String publicKey) {}

    private String user() {
        return given().contentType("application/json")
                .body("{ \"name\": \"Gone\", \"email\": \"userdel-%s@example.test\" }".formatted(UUID.randomUUID()))
                .when().post("/api/v1/users").then().statusCode(201).extract().path("id");
    }

    private Device device(String userId, String name) {
        String ip = given().when().get("/api/v1/peers/next-ip").then().statusCode(200).extract().path("assignedIp");
        String id = given().contentType("application/json")
                .body("{ \"name\": \"userdel-%s\", \"assignedIp\": \"%s\" }".formatted(name, ip))
                .when().post("/api/v1/users/" + userId + "/peers").then().statusCode(201).extract().path("peer.id");
        return new Device(id, QuarkusTransaction.requiringNew().call(() -> Peer.<Peer>findById(id).publicKey));
    }

    private void delete(String userId) {
        given().when().delete("/api/v1/users/" + userId).then().statusCode(204);
    }

    private List<String> onInterface() {
        return wg().showPeers(IFACE).stream().map(WgAdapter.PeerStatus::publicKey).toList();
    }

    private List<String> remembered() {
        return QuarkusTransaction.requiringNew().call(() ->
                PendingPeerRemoval.<PendingPeerRemoval>listAll().stream().map(p -> p.publicKey).toList());
    }

    private long rows(Device... devices) {
        List<String> ids = java.util.Arrays.stream(devices).map(Device::id).toList();
        return QuarkusTransaction.requiringNew().call(() -> Peer.count("id in ?1", ids));
    }

    @Test
    void everyDeviceOfTheUserLeavesTheInterface() {
        String gone = user();
        Device laptop = device(gone, "laptop");
        Device phone = device(gone, "phone");
        assertThat(onInterface()).contains(laptop.publicKey(), phone.publicKey());

        delete(gone);

        assertThat(onInterface()).doesNotContain(laptop.publicKey(), phone.publicKey());
        assertThat(rows(laptop, phone)).isZero();
        assertThat(remembered()).isEmpty();
    }

    @Test
    void otherUsersAndHandMadePeersStay() {
        String gone = user();
        Device mine = device(gone, "mine");
        Device other = device(user(), "other");
        String foreign = "foreign" + UUID.randomUUID().toString().replace("-", "") + "AAAA=";
        wg().setPeer(IFACE, foreign, "10.99.9.9/32", null);
        try {
            delete(gone);

            assertThat(onInterface()).contains(other.publicKey(), foreign).doesNotContain(mine.publicKey());
            assertThat(rows(other)).isEqualTo(1);
        } finally {
            wg().removePeer(IFACE, foreign);
        }
    }

    @Test
    void whenTheInterfaceCannotBeReached_theUserIsDeletedAndTheRemovalFollows() {
        String gone = user();
        Device laptop = device(gone, "laptop");
        Device phone = device(gone, "phone");

        wg().forceUnavailable = true;
        delete(gone);
        assertThat(remembered()).containsExactlyInAnyOrder(laptop.publicKey(), phone.publicKey());

        wg().forceUnavailable = false;
        QuarkusTransaction.requiringNew().run(() -> pending.retryAll());

        assertThat(onInterface()).doesNotContain(laptop.publicKey(), phone.publicKey());
        assertThat(remembered()).isEmpty();
    }

    @Test
    void theAuditEntryNamesTheDevicesThatWentWithTheUser() {
        String gone = user();
        device(gone, "laptop");

        delete(gone);

        AuditLog entry = QuarkusTransaction.requiringNew().call(() ->
                AuditLog.<AuditLog>find("action = 'user.delete' and target like ?1", "%" + gone + "%").firstResult());
        assertThat(entry.metaJson).contains("userdel-laptop");
    }
}
