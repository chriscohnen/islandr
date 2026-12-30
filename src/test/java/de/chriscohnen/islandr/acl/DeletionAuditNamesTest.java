package de.chriscohnen.islandr.acl;

import de.chriscohnen.islandr.audit.AuditLog;
import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.peer.Peer;
import de.chriscohnen.islandr.peer.PeerSelfShare;
import de.chriscohnen.islandr.settings.SettingsService;
import de.chriscohnen.islandr.user.User;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * BR-053: memberships and grants go with a deleted role, user, network or resource through the
 * foreign keys, without an entry of their own. The deletion's entry is the only place that can
 * still answer "since when and why does Lena no longer reach the NAS", so it has to name them.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class DeletionAuditNamesTest {

    private static final String ALL_PORTS = "all (current + future)";

    @Inject SettingsService settings;

    /** Marks every row of this class, so nothing depends on what other classes left behind. */
    private final String mark = "delaudit-" + UUID.randomUUID().toString().substring(0, 8);
    private boolean savedSharing;

    @BeforeEach
    void sharingOn() {
        savedSharing = QuarkusTransaction.requiringNew().call(() -> {
            boolean old = settings.get().peerSelfShareEnabled;
            settings.get().peerSelfShareEnabled = true;
            return old;
        });
    }

    @AfterEach
    void cleanup() {
        QuarkusTransaction.requiringNew().run(() -> {
            settings.get().peerSelfShareEnabled = savedSharing;
            Peer.delete("name like ?1", mark + "%");
            User.delete("email like ?1", mark + "%");
            Role.delete("name like ?1", mark + "%");
            Resource.delete("name like ?1", mark + "%");
            Site.delete("name like ?1", mark + "%");
        });
    }

    // -- role -----------------------------------------------------------------

    @Test
    void aDeletedRoleNamesItsMembersAndEveryKindOfGrant() {
        String office = site("office", "10.91.0.0/24");
        String nas = resource(office, "nas", "10.91.0.5");
        String ssh = port(nas, 22, "ssh");
        String https = port(nas, 443, "https");
        String printer = resource(office, "printer", "10.91.0.6");
        String role = role("admins");
        members(role, user("Zoe"), user("Lena"));
        roleGrant(role, nas, false, https, ssh);
        roleGrant(role, printer, true);
        typeGrant(role, office, "printer");
        networkGrant(role, office);

        delete("/api/v1/roles/" + role);

        JsonPath before = entry("role.delete", role);
        assertThat(before.getString("name")).isEqualTo(mark + "-admins");
        assertThat(before.getInt("memberCount")).isEqualTo(2);
        assertThat(before.<String>getList("members")).containsExactly(person("Lena"), person("Zoe"));
        assertThat(before.getInt("grantCount")).isEqualTo(4);
        assertThat(before.<String>getList("grants")).containsExactly(
                mark + "-nas: 22/tcp (ssh), 443/tcp (https)",
                mark + "-office: all resources of type printer",
                mark + "-office: whole network",
                mark + "-printer: " + ALL_PORTS);
    }

    @Test
    void aRoleNobodyHadSaysSo() {
        String role = role("empty");
        String other = role("other");
        members(other, user("Lena"));

        delete("/api/v1/roles/" + role);

        JsonPath before = entry("role.delete", role);
        assertThat(before.getInt("memberCount")).isZero();
        assertThat(before.getList("members")).isEmpty();
        assertThat(before.getInt("grantCount")).isZero();
        assertThat(before.getList("grants")).isEmpty();
    }

    // -- user -----------------------------------------------------------------

    @Test
    void aDeletedUserNamesRolesGrantsReservationsAndShares() {
        String office = site("office", "10.92.0.0/24");
        String nas = resource(office, "nas", "10.92.0.5");
        String ssh = port(nas, 22, "ssh");
        String rdp = port(nas, 3389, "rdp");
        String lena = user("Lena");
        String max = user("Max");
        members(role("admins"), lena, max);
        Instant until = Instant.now().plus(3, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        userGrant(lena, nas, ssh);
        String maxLaptop = peer(max, "max-laptop");
        String lenaLaptop = peer(lena, "lena-laptop");
        QuarkusTransaction.requiringNew().run(() -> {
            UserResourceGrant.findByUserResource(lena, nas).validUntil = until;
            ResourceReservation active = ResourceReservation.createPending(lena, rdp, nas, 60, Instant.now());
            active.activate(Instant.now());
            active.persist();
            ResourceReservation over = ResourceReservation.createPending(lena, ssh, nas, 60, Instant.now());
            over.status = ResourceReservation.EXPIRED;
            over.persist();
            Instant tomorrow = Instant.now().plus(1, ChronoUnit.DAYS);
            PeerSelfShare.createNew(maxLaptop, lena, 8080, tomorrow).persist();
            PeerSelfShare.createNew(lenaLaptop, max, 9090, tomorrow).persist();
            PeerSelfShare.createNew(maxLaptop, lena, 7070, Instant.now().minusSeconds(60)).persist();
        });

        delete("/api/v1/users/" + lena);

        JsonPath before = entry("user.delete", lena);
        assertThat(before.<String>getList("devices")).containsExactly(mark + "-lena-laptop");
        assertThat(before.getInt("roleCount")).isEqualTo(1);
        assertThat(before.<String>getList("roles")).containsExactly(mark + "-admins");
        assertThat(before.getInt("grantCount")).isEqualTo(1);
        assertThat(before.<String>getList("grants")).containsExactly(
                mark + "-nas: 22/tcp (ssh), until " + until);
        assertThat(before.getInt("reservationCount")).as("only the one that still counts").isEqualTo(1);
        assertThat(before.<String>getList("reservations")).containsExactly(mark + "-nas: 3389/tcp (rdp), active");
        assertThat(before.getInt("shareCount")).as("not the one that ran out").isEqualTo(2);
        assertThat(before.<String>getList("shares")).containsExactly(
                "8080/tcp on " + mark + "-max-laptop for " + person("Lena"),
                "9090/tcp on " + mark + "-lena-laptop for " + person("Max"));
    }

    // -- network --------------------------------------------------------------

    @Test
    void aDeletedNetworkNamesWhoReachedItAndWhatItReached() {
        String office = site("office", "10.93.0.0/24");
        String branch = site("branch", "10.94.0.0/24");
        String nas = resource(office, "nas", "10.93.0.5");
        String ssh = port(nas, 22, "ssh");
        String admins = role("admins");
        networkGrant(admins, branch);
        typeGrant(admins, branch, "printer");
        networkGrant(admins, office);
        siteGrant(branch, nas, ssh);

        delete("/api/v1/sites/" + branch);

        JsonPath before = entry("site.delete", branch);
        assertThat(before.getString("cidr")).isEqualTo("10.94.0.0/24");
        assertThat(before.getInt("grantCount")).isEqualTo(3);
        assertThat(before.<String>getList("grants")).containsExactly(
                "from the network to " + mark + "-nas: 22/tcp (ssh)",
                "role " + mark + "-admins: all resources of type printer",
                "role " + mark + "-admins: whole network");
    }

    // -- resource ---------------------------------------------------------------

    @Test
    void aDeletedResourceNamesWhoReachedIt() {
        String office = site("office", "10.95.0.0/24");
        String branch = site("branch", "10.96.0.0/24");
        String nas = resource(office, "nas", "10.95.0.5");
        String ssh = port(nas, 22, "ssh");
        String other = resource(office, "other", "10.95.0.6");
        String admins = role("admins");
        String lena = user("Lena");
        roleGrant(admins, nas, true);
        roleGrant(admins, other, true);
        userGrant(lena, nas, ssh);
        siteGrant(branch, nas, ssh);
        QuarkusTransaction.requiringNew().run(() ->
                ResourceReservation.createPending(lena, ssh, nas, 60, Instant.now()).persist());

        delete("/api/v1/resources/" + nas);

        JsonPath before = entry("resource.delete", nas);
        assertThat(before.getString("ip")).isEqualTo("10.95.0.5");
        assertThat(before.getInt("grantCount")).isEqualTo(3);
        assertThat(before.<String>getList("grants")).containsExactly(
                "network " + mark + "-branch: 22/tcp (ssh)",
                "role " + mark + "-admins: " + ALL_PORTS,
                "user " + person("Lena") + ": 22/tcp (ssh)");
        assertThat(before.<String>getList("reservations"))
                .containsExactly(person("Lena") + ": 22/tcp (ssh), pending");
    }

    @Test
    void deletingSeveralResourcesNamesTheGrantsOfEachOne() {
        String office = site("office", "10.97.0.0/24");
        String nas = resource(office, "nas", "10.97.0.5");
        String wiki = resource(office, "wiki", "10.97.0.6");
        String admins = role("admins");
        String guests = role("guests");
        roleGrant(admins, nas, true);
        roleGrant(guests, wiki, true);

        given().contentType("application/json").body("{\"ids\":[\"%s\",\"%s\"]}".formatted(nas, wiki))
                .when().post("/api/v1/resources/bulk-delete").then().statusCode(200);

        assertThat(entry("resource.delete", nas).<String>getList("grants"))
                .containsExactly("role " + mark + "-admins: " + ALL_PORTS);
        assertThat(entry("resource.delete", wiki).<String>getList("grants"))
                .containsExactly("role " + mark + "-guests: " + ALL_PORTS);
    }

    // -- helpers ----------------------------------------------------------------

    private JsonPath entry(String action, String id) {
        AuditLog row = QuarkusTransaction.requiringNew().call(() ->
                AuditLog.<AuditLog>find("action = ?1 and target like ?2", action, "%" + id + "%").singleResult());
        return JsonPath.from(row.metaJson).setRootPath("before");
    }

    private String person(String name) {
        return name + " (" + mark + "-" + name.toLowerCase() + "@example.test)";
    }

    private static void delete(String path) {
        given().when().delete(path).then().statusCode(204);
    }

    private static String create(String path, String body) {
        return given().contentType("application/json").body(body)
                .when().post(path).then().statusCode(201).extract().path("id");
    }

    private static void put(String path, String body) {
        given().contentType("application/json").body(body).when().put(path)
                .then().statusCode(org.hamcrest.Matchers.oneOf(200, 204));
    }

    private String user(String name) {
        return create("/api/v1/users", "{\"name\":\"%s\",\"email\":\"%s-%s@example.test\"}"
                .formatted(name, mark, name.toLowerCase()));
    }

    private String site(String name, String cidr) {
        return create("/api/v1/sites", "{\"name\":\"%s-%s\",\"cidr\":\"%s\"}".formatted(mark, name, cidr));
    }

    private String resource(String siteId, String name, String ip) {
        return create("/api/v1/sites/" + siteId + "/resources",
                "{\"name\":\"%s-%s\",\"ip\":\"%s\"}".formatted(mark, name, ip));
    }

    private String role(String name) {
        return create("/api/v1/roles", "{\"name\":\"%s-%s\"}".formatted(mark, name));
    }

    private static String port(String resourceId, int port, String protocol) {
        return given().contentType("application/json")
                .body("{\"port\":%d,\"transport\":\"tcp\",\"protocol\":\"%s\"}".formatted(port, protocol))
                .when().post("/api/v1/resources/" + resourceId + "/ports")
                .then().statusCode(200).extract().path("id");
    }

    private String peer(String userId, String name) {
        String ip = given().when().get("/api/v1/peers/next-ip").then().statusCode(200).extract().path("assignedIp");
        return given().contentType("application/json")
                .body("{\"name\":\"%s-%s\",\"assignedIp\":\"%s\"}".formatted(mark, name, ip))
                .when().post("/api/v1/users/" + userId + "/peers").then().statusCode(201).extract().path("peer.id");
    }

    private static void members(String roleId, String... userIds) {
        put("/api/v1/roles/" + roleId + "/users", "{\"userIds\":" + json(userIds) + "}");
    }

    private static void roleGrant(String roleId, String resourceId, boolean allPorts, String... portIds) {
        put("/api/v1/acl/matrix", "{\"grants\":[{\"roleId\":\"%s\",\"resourceId\":\"%s\",\"allPorts\":%s,\"portIds\":%s}]}"
                .formatted(roleId, resourceId, allPorts, json(portIds)));
    }

    private static void typeGrant(String roleId, String siteId, String type) {
        create("/api/v1/acl/type-grants", "{\"roleId\":\"%s\",\"siteId\":\"%s\",\"resourceType\":\"%s\"}"
                .formatted(roleId, siteId, type));
    }

    private static void networkGrant(String roleId, String siteId) {
        create("/api/v1/acl/network-grants", "{\"roleId\":\"%s\",\"siteId\":\"%s\"}".formatted(roleId, siteId));
    }

    private static void userGrant(String userId, String resourceId, String... portIds) {
        put("/api/v1/acl/user-grants", "{\"userId\":\"%s\",\"resourceId\":\"%s\",\"allPorts\":false,\"portIds\":%s}"
                .formatted(userId, resourceId, json(portIds)));
    }

    private static void siteGrant(String siteId, String resourceId, String... portIds) {
        put("/api/v1/acl/site-grants", "{\"siteId\":\"%s\",\"resourceId\":\"%s\",\"allPorts\":false,\"portIds\":%s}"
                .formatted(siteId, resourceId, json(portIds)));
    }

    private static String json(String... ids) {
        return List.of(ids).stream().map(id -> "\"" + id + "\"").toList().toString();
    }
}
