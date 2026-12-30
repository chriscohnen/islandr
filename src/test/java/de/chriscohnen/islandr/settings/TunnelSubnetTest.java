package de.chriscohnen.islandr.settings;

import de.chriscohnen.islandr.audit.AuditLog;
import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.peer.Peer;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.nullValue;

/**
 * BR-049 (#86): the tunnel has an IPv4 subnet, an IPv6 subnet or both, never none, and removing one
 * must not leave a peer without an address.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class TunnelSubnetTest {

    private static final String V4 = "10.49.0.0/24", V6 = "fd49:1::/64";

    @Inject EntityManager em;

    private String oldV4, oldV6;

    /** Peers other test classes left behind get a second address meanwhile, so that only this class's own block a removal. */
    @BeforeEach
    void bothSubnets() {
        QuarkusTransaction.requiringNew().run(() -> {
            em.createNativeQuery("update peers set assigned_ip6 = 'fd77::' || printf('%x', rowid)"
                    + " where assigned_ip is not null and assigned_ip6 is null").executeUpdate();
            em.createNativeQuery("update peers set assigned_ip = '10.77.' || (rowid / 256) || '.' || (rowid % 256)"
                    + " where assigned_ip is null").executeUpdate();
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            oldV4 = s.wgSubnet;
            oldV6 = s.wgSubnet6;
            s.wgSubnet = V4;
            s.wgSubnet6 = V6;
        });
    }

    @AfterEach
    void restore() {
        QuarkusTransaction.requiringNew().run(() -> {
            Peer.delete("name like 'subnet-%'");
            em.createNativeQuery("update peers set assigned_ip6 = null where assigned_ip6 like 'fd77::%'").executeUpdate();
            em.createNativeQuery("update peers set assigned_ip = null where assigned_ip like '10.77.%'").executeUpdate();
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            s.wgSubnet = oldV4;
            s.wgSubnet6 = oldV6;
        });
    }

    @Test
    void anIpv6SubnetAloneIsAccepted() {
        save("", V6).statusCode(200).body("wgSubnet", nullValue()).body("wgSubnet6", equalTo(V6));
        given().when().get("/api/v1/settings").then().statusCode(200).body("wgSubnet", nullValue());
    }

    @Test
    void anIpv4SubnetAloneIsAccepted_asBefore() {
        save(V4, "").statusCode(200).body("wgSubnet", equalTo(V4)).body("wgSubnet6", nullValue());
    }

    @Test
    void noSubnetAtAllIsRefused() {
        save("", "").statusCode(400).body(containsString("subnet"));
        assertThat(stored()).isEqualTo(V4 + " " + V6);
    }

    /** A script written for an older version must not switch the hub's IPv4 off by not naming it. */
    @Test
    void aRequestThatLeavesTheIpv4SubnetOutKeepsIt() {
        Map<String, Object> body = current();
        body.remove("wgSubnet");
        put(body).statusCode(200).body("wgSubnet", equalTo(V4));
        body.put("wgSubnet", null);
        put(body).statusCode(200).body("wgSubnet", equalTo(V4));
    }

    @Test
    void whatWasReadCanBeSentBack_onAHubWithoutIpv4Too() {
        save("", V6).statusCode(200);
        put(current()).statusCode(200).body("wgSubnet", nullValue()).body("wgSubnet6", equalTo(V6));
    }

    @Test
    void eachFieldTakesItsOwnFamilyOnly() {
        save("fd49:2::/64", V6).statusCode(400).body(containsString("IPv4"));
        save(V4, "10.50.0.0/24").statusCode(400).body(containsString("IPv6"));
        assertThat(stored()).isEqualTo(V4 + " " + V6);
    }

    @Test
    void theIpv4SubnetStaysWhileAPeerHasNoOtherAddress() {
        peer("subnet-laptop", "10.49.0.5", null);
        peer("subnet-both", "10.49.0.6", "fd49:1::6");
        save("", V6).statusCode(409)
                .body("family", equalTo("IPv4"))
                .body("count", equalTo(1))
                .body("peers", hasItem("subnet-laptop"))
                .body("error", containsString("subnet-laptop"));
        assertThat(stored()).isEqualTo(V4 + " " + V6);

        QuarkusTransaction.requiringNew().run(() -> Peer.update("assignedIpv6 = 'fd49:1::5' where name = 'subnet-laptop'"));
        save("", V6).statusCode(200);
    }

    @Test
    void theIpv6SubnetStaysWhileAPeerHasNoOtherAddress() {
        peer("subnet-v6", null, "fd49:1::7");
        save(V4, "").statusCode(409).body("family", equalTo("IPv6")).body("peers", hasItem("subnet-v6"));
        assertThat(stored()).isEqualTo(V4 + " " + V6);
    }

    /** Moving a hub to another range means changing the subnet first and the peers afterwards. */
    @Test
    void changingASubnetStaysPossibleWithPeersInIt() {
        peer("subnet-laptop", "10.49.0.5", null);
        save("10.49.0.0/16", V6).statusCode(200);
        save("10.50.0.0/24", V6).statusCode(200);
    }

    @Test
    void theAuditNamesBothSubnets() {
        save("", "fd49:9::/64").statusCode(200);
        String entry = QuarkusTransaction.requiringNew().call(() -> AuditLog
                .<AuditLog>find("action = 'settings.update' order by createdAt desc").firstResult().metaJson);
        assertThat(entry).contains(V4, V6, "fd49:9::/64");
    }

    // ── helpers ──

    private static Map<String, Object> current() {
        return new HashMap<>(given().when().get("/api/v1/settings").then().statusCode(200).extract().jsonPath().getMap(""));
    }

    private static ValidatableResponse save(String v4, String v6) {
        Map<String, Object> body = current();
        body.put("wgSubnet", v4);
        body.put("wgSubnet6", v6);
        return put(body);
    }

    private static ValidatableResponse put(Map<String, Object> body) {
        return given().contentType("application/json").body(body).when().put("/api/v1/settings").then();
    }

    private static String stored() {
        return QuarkusTransaction.requiringNew().call(() -> {
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            return s.wgSubnet + " " + s.wgSubnet6;
        });
    }

    private static void peer(String name, String ip, String ip6) {
        QuarkusTransaction.requiringNew().run(() -> {
            Peer p = Peer.createNew(null, name, (UUID.randomUUID() + "" + UUID.randomUUID()).replace("-", "").substring(0, 43) + "=", ip);
            p.assignedIpv6 = ip6;
            p.persist();
        });
    }
}
