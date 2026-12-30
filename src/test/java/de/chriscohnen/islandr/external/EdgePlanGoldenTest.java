package de.chriscohnen.islandr.external;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import de.chriscohnen.islandr.acl.EdgeHub;
import de.chriscohnen.islandr.acl.Resource;
import de.chriscohnen.islandr.acl.ResourcePort;
import de.chriscohnen.islandr.acl.Role;
import de.chriscohnen.islandr.acl.RoleNetworkGrant;
import de.chriscohnen.islandr.acl.RoleResourceGrant;
import de.chriscohnen.islandr.acl.Site;
import de.chriscohnen.islandr.acl.SiteResourceGrant;
import de.chriscohnen.islandr.acl.UserResourceGrant;
import de.chriscohnen.islandr.apikey.ApiKey;
import de.chriscohnen.islandr.apikey.ApiKeyScope;
import de.chriscohnen.islandr.apikey.ApiKeyService;
import de.chriscohnen.islandr.peer.Peer;
import de.chriscohnen.islandr.settings.Settings;
import de.chriscohnen.islandr.user.User;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * BR-046: the plan as it goes over the wire, whole. {@code edge/plan-v2.json} is the example whoever
 * reads the interface can test against; a change here that is not an addition needs a new
 * {@code planVersion}.
 */
@QuarkusTest
class EdgePlanGoldenTest {

    @Inject ApiKeyService apiKeys;
    @Inject EntityManager em;
    @Inject ObjectMapper json;

    private String subnet, subnet6, key;

    @BeforeEach
    void scenario() {
        cleanup();
        QuarkusTransaction.requiringNew().run(() -> {
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            subnet = s.wgSubnet;
            subnet6 = s.wgSubnet6;
            s.wgSubnet = "10.8.0.1/24";
            s.wgSubnet6 = "fd11::1/64";

            EdgeHub edge = EdgeHub.createNew("branch-office", 1.0, 1.0, null);
            edge.id = "edge-1";
            edge.planSerial = 41;
            edge.persist();

            user("plan-anna", "Anna");
            user("plan-bob", "Bob");
            Peer anna = peer("p-anna", "plan-anna", "anna-laptop", 1, "10.8.0.17");
            anna.assignedIpv6 = "fd11::17";
            anna.presharedKey = "never-in-the-plan";
            peer("p-bob", "plan-bob", "bob-phone", 2, "10.8.0.20");
            gateway("p-gw", "workshop-gateway", 3, "10.8.0.30", "10.30.0.0/24");
            gateway("p-gw2", "warehouse-gateway", 4, "10.8.0.31", "10.31.0.0/24");
            site("plan-workshop", "workshop", "10.30.0.0/24", "p-gw");
            site("plan-warehouse", "warehouse", "10.31.0.0/24", "p-gw2");
            site("plan-workshop6", "workshop-v6", "fd30::/64", null);

            resource("plan-server", "plan-workshop", "server-1", "10.30.0.5");
            port("plan-p-all", "plan-server", 0, null, "tcp");
            port("plan-p-ssh", "plan-server", 22, null, "tcp");
            port("plan-p-web", "plan-server", 8000, 8010, "tcp");
            port("plan-p-rdp", "plan-server", 3389, null, "tcp").rdpAccessMode = "web-only";
            resource("plan-server6", "plan-workshop6", "server-1-v6", "fd30::5");
            port("plan-p-udp", "plan-server6", 0, null, "udp");

            Role admins = Role.createNew("workshop-admins", null);
            admins.id = "plan-admins";
            admins.persist();
            Role staff = Role.createNew("workshop-staff", null);
            staff.id = "plan-staff";
            staff.persist();
            RoleResourceGrant every = RoleResourceGrant.createNew(admins.id, "plan-server", false);
            every.persist();
            RoleNetworkGrant.createNew(staff.id, "plan-workshop").persist();
            UserResourceGrant.createNew("plan-anna", "plan-server6", true).persist();
            SiteResourceGrant between = SiteResourceGrant.createNew("plan-warehouse", "plan-server", false);
            between.persist();
            em.flush();
            sql("insert into user_roles (user_id, role_id) values (?1, ?2)", "plan-anna", admins.id);
            sql("insert into user_roles (user_id, role_id) values (?1, ?2)", "plan-bob", staff.id);
            sql("insert into role_resource_grant_ports (grant_id, port_id) values (?1, ?2)", every.id, "plan-p-all");
            sql("insert into site_resource_grant_ports (grant_id, port_id) values (?1, ?2)", between.id, "plan-p-ssh");
            sql("insert into site_resource_grant_ports (grant_id, port_id) values (?1, ?2)", between.id, "plan-p-web");
        });
        key = apiKeys.create("plan-golden", Set.of(ApiKeyScope.PLAN_READ), "edge-1", "admin").rawKey();
    }

    @AfterEach
    void restore() {
        cleanup();
        QuarkusTransaction.requiringNew().run(() -> {
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            s.wgSubnet = subnet;
            s.wgSubnet6 = subnet6;
        });
    }

    private void cleanup() {
        QuarkusTransaction.requiringNew().run(() -> {
            ApiKey.delete("label", "plan-golden");
            for (String rows : List.of(
                    "role_resource_grant_ports where port_id like 'plan-%'", "site_resource_grant_ports where port_id like 'plan-%'",
                    "user_roles where user_id like 'plan-%'", "role_resource_grants where role_id like 'plan-%'",
                    "role_network_grants where role_id like 'plan-%'", "user_resource_grants where user_id like 'plan-%'",
                    "site_resource_grants where site_id like 'plan-%'", "resource_ports where id like 'plan-%'",
                    "resources where id like 'plan-%'", "sites where id like 'plan-%'",
                    "peers where id in ('p-anna', 'p-bob', 'p-gw', 'p-gw2')", "users where id like 'plan-%'",
                    "roles where id like 'plan-%'", "edge_hubs where id = 'edge-1'")) {
                em.createNativeQuery("delete from " + rows).executeUpdate();
            }
        });
    }

    @Test
    void thePlanLooksLikeItsPublishedExample() throws Exception {
        String body = given().header("Authorization", "Bearer " + key)
                .get("/api/external/v1/edge/edge-1/plan").then().statusCode(200).extract().asString();
        assertThat(withoutTime(body)).isEqualTo(withoutTime(example()));
        assertThat(body).doesNotContain("never-in-the-plan");
    }

    /** Laid out, so that a difference shows as a line and not as one long string. */
    private String withoutTime(String plan) throws Exception {
        ObjectNode node = (ObjectNode) json.readTree(plan);
        assertThat(node.remove("generatedAt")).isNotNull();
        return node.toPrettyString();
    }

    private static String example() throws Exception {
        try (InputStream in = EdgePlanGoldenTest.class.getResourceAsStream("/edge/plan-v2.json")) {
            assertThat(in).as("example plan").isNotNull();
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private void sql(String statement, String first, String second) {
        em.createNativeQuery(statement).setParameter(1, first).setParameter(2, second).executeUpdate();
    }

    private static void user(String id, String name) {
        User u = User.createNew(name, id + "@example.test");
        u.id = id;
        u.persist();
    }

    private static Peer peer(String id, String userId, String name, int keyByte, String ip) {
        byte[] publicKey = new byte[32];
        Arrays.fill(publicKey, (byte) keyByte);
        Peer p = Peer.createNew(userId, name, Base64.getEncoder().encodeToString(publicKey), ip);
        p.id = id;
        p.edgeHubId = "edge-1";
        p.persist();
        return p;
    }

    private static void gateway(String id, String name, int keyByte, String ip, String network) {
        Peer p = peer(id, null, name, keyByte, ip);
        p.type = "site";
        p.siteAllowedCidrs = network;
    }

    private static void site(String id, String name, String cidr, String gatewayId) {
        Site s = Site.createNew(name, cidr, null);
        s.id = id;
        s.edgeHubId = "edge-1";
        s.gatewayPeerId = gatewayId;
        s.persist();
    }

    private static void resource(String id, String siteId, String name, String ip) {
        Resource r = Resource.createNew(siteId, name, ip, null, "server");
        r.id = id;
        r.persist();
    }

    private static ResourcePort port(String id, String resourceId, int port, Integer end, String transport) {
        ResourcePort p = ResourcePort.createNew(resourceId, port, end, transport, "TCP", null, null, false, false, "native");
        p.id = id;
        p.persist();
        return p;
    }
}
