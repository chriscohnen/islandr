package de.chriscohnen.islandr.external;

import de.chriscohnen.islandr.acl.EdgeHub;
import de.chriscohnen.islandr.acl.Resource;
import de.chriscohnen.islandr.acl.ResourcePort;
import de.chriscohnen.islandr.acl.ResourceReservation;
import de.chriscohnen.islandr.acl.Role;
import de.chriscohnen.islandr.acl.RoleNetworkGrant;
import de.chriscohnen.islandr.acl.RoleResourceGrant;
import de.chriscohnen.islandr.acl.RoleResourceTypeGrant;
import de.chriscohnen.islandr.acl.Site;
import de.chriscohnen.islandr.acl.SiteResourceGrant;
import de.chriscohnen.islandr.acl.UserResourceGrant;
import de.chriscohnen.islandr.apikey.ApiKey;
import de.chriscohnen.islandr.apikey.ApiKeyScope;
import de.chriscohnen.islandr.apikey.ApiKeyService;
import de.chriscohnen.islandr.audit.AuditLog;
import de.chriscohnen.islandr.peer.Peer;
import de.chriscohnen.islandr.peer.PeerSelfShare;
import de.chriscohnen.islandr.user.User;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * BR-046: the plan of an edge hub says who reaches what through that edge, and nothing else.
 *
 * <p>Every path is granted twice, to a target at the edge and to one at the central hub, to a user
 * with a device at each. Only the pair that meets at the edge may be in the plan.
 */
@QuarkusTest
class EdgePlanFlowsTest {

    private static final String HERE = "10.8.0.130", CENTRAL = "10.8.0.131";
    private static final String NEAR = "10.96.1.5", NEAR2 = "10.96.2.5", FAR = "10.97.1.5";

    @Inject ApiKeyService apiKeys;
    @Inject EntityManager em;

    private String edge, anna, ben, staff, key;
    private String near, near2, far;          // networks
    private String nearBox, near2Box, farBox; // resources with ports 22, 443 and 3389

    @BeforeEach
    void scenario() {
        cleanup();
        QuarkusTransaction.requiringNew().run(() -> {
            EdgeHub e = EdgeHub.createNew("pf-edge", 1.0, 1.0, null);
            e.persist();
            edge = e.id;
            anna = user("pf-anna");
            ben = user("pf-ben");
            peer(anna, "pf-anna-here", HERE, edge);
            peer(anna, "pf-anna-central", CENTRAL, null);
            peer(ben, "pf-ben-here", "10.8.0.132", edge);
            near = network("pf-near", "10.96.1.0/24", edge, gateway("pf-gw-near", "10.8.0.133", edge, "10.96.1.0/24"));
            near2 = network("pf-near2", "10.96.2.0/24", edge, gateway("pf-gw-near2", "10.8.0.134", edge, "10.96.2.0/24"));
            far = network("pf-far", "10.97.1.0/24", null, gateway("pf-gw-far", "10.8.0.135", null, "10.97.1.0/24"));
            nearBox = box(near, "pf-near-box", NEAR);
            near2Box = box(near2, "pf-near2-box", NEAR2);
            farBox = box(far, "pf-far-box", FAR);
            staff = role("pf-staff");
            member(anna, staff);
        });
        key = apiKeys.create("pf", Set.of(ApiKeyScope.PLAN_READ), edge, "admin").rawKey();
    }

    @AfterEach
    void cleanup() {
        QuarkusTransaction.requiringNew().run(() -> {
            ApiKey.delete("label", "pf");
            PeerSelfShare.delete("ownerPeerId in (select p.id from Peer p where p.name like 'pf-%')");
            de.chriscohnen.islandr.settings.Settings.<de.chriscohnen.islandr.settings.Settings>findById(de.chriscohnen.islandr.settings.Settings.SINGLETON_ID).peerSelfShareEnabled = false;
            ResourceReservation.delete("userId in (select u.id from User u where u.name like 'pf-%')");
            em.createNativeQuery("delete from role_resource_grant_ports where grant_id in (select g.id from "
                    + "role_resource_grants g join roles r on r.id = g.role_id where r.name like 'pf-%')").executeUpdate();
            em.createNativeQuery("delete from user_roles where role_id in (select id from roles where name like 'pf-%')").executeUpdate();
            RoleNetworkGrant.delete("roleId in (select r.id from Role r where r.name like 'pf-%')");
            RoleResourceTypeGrant.delete("roleId in (select r.id from Role r where r.name like 'pf-%')");
            RoleResourceGrant.delete("roleId in (select r.id from Role r where r.name like 'pf-%')");
            UserResourceGrant.delete("userId in (select u.id from User u where u.name like 'pf-%')");
            SiteResourceGrant.delete("siteId in (select s.id from Site s where s.name like 'pf-%')");
            ResourcePort.delete("resourceId in (select r.id from Resource r where r.name like 'pf-%')");
            Resource.delete("name like 'pf-%'");
            Site.delete("name like 'pf-%'");
            Peer.delete("name like 'pf-%'");
            User.delete("name like 'pf-%'");
            Role.delete("name like 'pf-%'");
            EdgeHub.delete("name like 'pf-%'");
        });
    }

    // -- one path after the other -----------------------------------------------------

    @Test
    void noGrant_noFlow() {
        assertThat(flows()).isEmpty();
    }

    @Test
    void aRoleWithSomePorts() {
        tx(() -> { some(staff, nearBox, 22); some(staff, farBox, 22); });
        assertThat(flows()).containsExactly(
                "allow 4 icmp " + HERE + " > " + NEAR,
                "allow 4 tcp " + HERE + " > " + NEAR + " [22]");
    }

    @Test
    void twoRolesForOneTarget_areOneFlow() {
        tx(() -> {
            some(staff, nearBox, 22);
            String second = role("pf-second");
            member(anna, second);
            some(second, nearBox, 443);
        });
        assertThat(flows()).containsExactly(
                "allow 4 icmp " + HERE + " > " + NEAR,
                "allow 4 tcp " + HERE + " > " + NEAR + " [22, 443]");
    }

    @Test
    void aDirectGrant() {
        tx(() -> {
            UserResourceGrant.createNew(anna, nearBox, true).persist();
            UserResourceGrant.createNew(anna, farBox, true).persist();
        });
        assertThat(flows()).containsExactly(
                "allow 4 icmp " + HERE + " > " + NEAR,
                "allow 4 tcp " + HERE + " > " + NEAR + " [22, 443, 3389]");
    }

    @Test
    void anExpiredDirectGrant_isGoneWithTheNextFetch() {
        tx(() -> {
            UserResourceGrant g = UserResourceGrant.createNew(anna, nearBox, true);
            g.validUntil = Instant.now().minusSeconds(1);
            g.persist();
        });
        assertThat(flows()).isEmpty();
    }

    @Test
    void aTypeGrant() {
        tx(() -> {
            RoleResourceTypeGrant.createNew(staff, near, "server").persist();
            RoleResourceTypeGrant.createNew(staff, far, "server").persist();
        });
        assertThat(flows()).containsExactly(
                "allow 4 icmp " + HERE + " > " + NEAR,
                "allow 4 tcp " + HERE + " > " + NEAR + " [22, 443, 3389]");
    }

    @Test
    void aWholeNetwork_withWhatStaysClosedAheadOfIt() {
        tx(() -> {
            port(nearBox, 3389).rdpAccessMode = "web-only";
            port(farBox, 3389).rdpAccessMode = "web-only";
            RoleNetworkGrant.createNew(staff, near).persist();
            RoleNetworkGrant.createNew(staff, far).persist();
        });
        assertThat(flows()).containsExactly(
                "deny 4 tcp " + HERE + " > " + NEAR + " [3389]",
                "allow 4 any " + HERE + " > 10.96.1.0/24");
    }

    /** From a network whose gateway dials in here to a target here, also between two networks of one edge. */
    @Test
    void siteDirectGrants() {
        tx(() -> {
            SiteResourceGrant.createNew(near, near2Box, true).persist();
            SiteResourceGrant.createNew(near, farBox, true).persist();   // the target is elsewhere
            SiteResourceGrant.createNew(far, nearBox, true).persist();   // so is the source
        });
        assertThat(flows()).containsExactly(
                "allow 4 icmp 10.96.1.0/24 > " + NEAR2,
                "allow 4 tcp 10.96.1.0/24 > " + NEAR2 + " [22, 443, 3389]");
    }

    @Test
    void aReservedPort_isClosedUntilTheSlotIsTaken_despiteAllPorts() {
        tx(() -> {
            port(nearBox, 3389).maxConcurrentUsers = 1;
            newPort(nearBox, 0, null);
            UserResourceGrant.createNew(anna, nearBox, true).persist();
        });
        assertThat(flows()).startsWith("deny 4 tcp " + HERE + " > " + NEAR + " [3389]")
                .contains("allow 4 tcp " + HERE + " > " + NEAR);

        tx(() -> {
            ResourcePort seat = port(nearBox, 3389);
            Instant now = Instant.now();
            ResourceReservation r = ResourceReservation.createPending(anna, seat.id, nearBox, 60, now);
            r.activate(now);
            r.persist();
        });
        assertThat(flows()).noneMatch(f -> f.startsWith("deny"));
    }

    /** Sharing one's own device stays with the central hub (ADR-I-0008). */
    @Test
    void sharingAnOwnDevice_isNotInThePlan() {
        tx(() -> de.chriscohnen.islandr.settings.Settings.<de.chriscohnen.islandr.settings.Settings>findById(de.chriscohnen.islandr.settings.Settings.SINGLETON_ID).peerSelfShareEnabled = true);
        tx(() -> PeerSelfShare.createNew(Peer.<Peer>find("name", "pf-anna-here").firstResult().id, ben, 8080,
                Instant.now().plus(1, ChronoUnit.HOURS)).persist());
        assertThat(flows()).isEmpty();
    }

    @Test
    void aDisabledDevice_isInNeitherList() {
        tx(() -> {
            some(staff, nearBox, 22);
            Peer.<Peer>find("name", "pf-anna-here").<Peer>firstResult().enabled = false;
        });
        assertThat(flows()).isEmpty();
        assertThat(plan().getList("peers.name", String.class)).doesNotContain("pf-anna-here");
    }

    @Test
    void ipv6_andRanges() {
        tx(() -> {
            Peer.<Peer>find("name", "pf-anna-here").<Peer>firstResult().assignedIpv6 = "fd96:8::1";
            String v6 = network("pf-near-v6", "fd96:1::/64", edge, null);
            Resource r = Resource.createNew(v6, "pf-near-box-v6", "fd96:1::5", null, "server");
            r.persist();
            newPort(r.id, 8000, 8010);
            UserResourceGrant.createNew(anna, r.id, true).persist();
        });
        assertThat(flows()).containsExactly(
                "allow 6 icmp fd96:8::1 > fd96:1::5",
                "allow 6 tcp fd96:8::1 > fd96:1::5 [8000-8010]");
    }

    // -- the rest of the plan ------------------------------------------------------------

    @Test
    void gatewaysCarryTheirNetworks_alsoOnesWithoutAnEntryOfTheirOwn() {
        tx(() -> Peer.<Peer>find("name", "pf-gw-near").<Peer>firstResult().siteAllowedCidrs = "10.96.1.0/24, 10.96.9.1/24");
        JsonPath plan = plan();
        assertThat(plan.getInt("planVersion")).isEqualTo(2);
        assertThat(plan.getList("networks", String.class)).containsExactly("10.96.1.0/24", "10.96.2.0/24", "10.96.9.0/24");
        assertThat(plan.<Map<String, Object>>getList("peers").stream()
                .filter(p -> "pf-gw-near".equals(p.get("name"))).findFirst().orElseThrow().get("allowedIps"))
                .isEqualTo(List.of("10.8.0.133/32", "10.96.1.0/24", "10.96.9.0/24"));
    }

    /** A plan that contradicts itself may be refused, and with it every other change in it. */
    @Test
    void whatThePlanNames_isAlwaysCoveredByItsNetworks() {
        tx(() -> {
            // the VPN subnet was changed after this device got its address
            Peer.<Peer>find("name", "pf-anna-here").<Peer>firstResult().assignedIp = "10.55.0.7";
            // nothing at the edge leads to this address: it is outside its own network
            Resource stray = Resource.createNew(near, "pf-stray", "10.99.0.5", null, "server");
            stray.persist();
            newPort(stray.id, 22, null);
            UserResourceGrant.createNew(anna, stray.id, true).persist();
            UserResourceGrant.createNew(anna, nearBox, true).persist();
        });
        JsonPath plan = plan();
        assertThat(plan.getList("tunnelSubnets", String.class)).contains("10.55.0.7/32");
        assertThat(flows()).isNotEmpty().allMatch(f -> f.contains("10.55.0.7 > " + NEAR));
    }

    @Test
    void theSerialRises_withAGrantHere_notWithOneElsewhere() {
        int first = plan().getInt("serial");
        tx(() -> UserResourceGrant.createNew(anna, farBox, true).persist());
        assertThat(plan().getInt("serial")).isEqualTo(first);

        tx(() -> UserResourceGrant.createNew(anna, nearBox, true).persist());
        assertThat(plan().getInt("serial")).isEqualTo(first + 1);
        assertThat(plan().getInt("serial")).as("nothing new").isEqualTo(first + 1);

        String last = QuarkusTransaction.requiringNew().call(() -> AuditLog.<AuditLog>list(
                "action = ?1 and target like ?2 order by createdAt desc", "edge.plan_updated", "%" + edge + "%").getFirst().metaJson);
        assertThat(last).contains("\"flowCount\":2");
    }

    /** BR-047: an emptied plan would cut off a whole site with one click. Access is withdrawn at the device or the grant. */
    @Test
    void anEdgeSwitchedOff_getsTheSamePlan() {
        tx(() -> some(staff, nearBox, 22));
        Map<String, Object> before = plan().getMap("");
        tx(() -> EdgeHub.update("enabled = false where id = ?1", edge));
        Map<String, Object> after = plan().getMap("");
        assertThat(after.keySet()).isEqualTo(before.keySet());
        assertThat(after.get("flows")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.LIST).isNotEmpty();
        for (String field : before.keySet()) {
            if (!field.equals("generatedAt")) assertThat(after.get(field)).as(field).isEqualTo(before.get(field));
        }
    }

    /** The edge's name is in the plan, so a new one is a change like any other. */
    @Test
    void theSerialRises_whenTheEdgeIsRenamed() {
        int first = plan().getInt("serial");
        tx(() -> EdgeHub.update("name = ?1 where id = ?2", "pf-edge-renamed", edge));
        assertThat(plan().getInt("serial")).isEqualTo(first + 1);
    }

    @Test
    void everyFlowSaysWhy() {
        tx(() -> some(staff, nearBox, 22));
        assertThat(plan().getList("flows.comment", String.class))
                .anyMatch(c -> c.contains("role=pf-staff") && c.contains("peer=pf-anna-here") && c.contains("resource=pf-near-box"));
    }

    // -- helpers ----------------------------------------------------------------------

    private static void tx(Runnable r) {
        QuarkusTransaction.requiringNew().run(r);
    }

    private JsonPath plan() {
        return given().header("Authorization", "Bearer " + key)
                .get("/api/external/v1/edge/" + edge + "/plan").then().statusCode(200).extract().jsonPath();
    }

    /** "allow 4 tcp 10.8.0.130 > 10.96.1.5 [22, 443]"; no brackets where the plan names no ports. */
    private List<String> flows() {
        return plan().<Map<String, Object>>getList("flows").stream()
                .map(f -> f.get("action") + " " + f.get("family") + " " + f.get("proto") + " " + f.get("src") + " > " + f.get("dst")
                        + (f.containsKey("ports") ? " " + f.get("ports") : "")).toList();
    }

    private static String user(String name) {
        User u = User.createNew(name, name + "@example.test");
        u.persist();
        return u.id;
    }

    private static Peer peer(String userId, String name, String ip, String edgeId) {
        Peer p = Peer.createNew(userId, name, "PK" + UUID.randomUUID(), ip);
        p.edgeHubId = edgeId;
        p.persist();
        return p;
    }

    private static String gateway(String name, String ip, String edgeId, String networks) {
        Peer p = peer(null, name, ip, edgeId);
        p.type = "site";
        p.siteAllowedCidrs = networks;
        return p.id;
    }

    private static String network(String name, String cidr, String edgeId, String gatewayId) {
        Site s = Site.createNew(name, cidr, null);
        s.edgeHubId = edgeId;
        s.gatewayPeerId = gatewayId;
        s.persist();
        return s.id;
    }

    private static String box(String siteId, String name, String ip) {
        Resource r = Resource.createNew(siteId, name, ip, null, "server");
        r.persist();
        for (int p : new int[] {22, 443, 3389}) newPort(r.id, p, null);
        return r.id;
    }

    private static void newPort(String resourceId, int port, Integer end) {
        ResourcePort.createNew(resourceId, port, end, "tcp", "TCP", null, null, false, false, "native").persist();
    }

    private static ResourcePort port(String resourceId, int port) {
        return ResourcePort.find("resourceId = ?1 and port = ?2", resourceId, port).firstResult();
    }

    private static String role(String name) {
        Role r = Role.createNew(name, null);
        r.persist();
        return r.id;
    }

    private void member(String userId, String roleId) {
        em.flush();
        em.createNativeQuery("insert into user_roles (user_id, role_id) values (?1, ?2)")
                .setParameter(1, userId).setParameter(2, roleId).executeUpdate();
    }

    private void some(String roleId, String resourceId, int port) {
        RoleResourceGrant g = RoleResourceGrant.createNew(roleId, resourceId, false);
        g.persist();
        em.flush();
        em.createNativeQuery("insert into role_resource_grant_ports (grant_id, port_id) values (?1, ?2)")
                .setParameter(1, g.id).setParameter(2, port(resourceId, port).id).executeUpdate();
    }
}
