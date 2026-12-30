package de.chriscohnen.islandr.firewall;

import de.chriscohnen.islandr.acl.EdgeHub;
import de.chriscohnen.islandr.acl.Resource;
import de.chriscohnen.islandr.acl.ResourcePort;
import de.chriscohnen.islandr.acl.Role;
import de.chriscohnen.islandr.acl.RoleNetworkGrant;
import de.chriscohnen.islandr.acl.RoleResourceGrant;
import de.chriscohnen.islandr.acl.RoleResourceTypeGrant;
import de.chriscohnen.islandr.acl.Site;
import de.chriscohnen.islandr.acl.SiteResourceGrant;
import de.chriscohnen.islandr.acl.UserResourceGrant;
import de.chriscohnen.islandr.peer.Peer;
import de.chriscohnen.islandr.peer.PeerSelfShare;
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
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * edge-rules-as-flows: the ruleset is written from an ordered list of flows. One scenario with
 * every kind of grant pins the text, so a change to how flows are built or written cannot quietly
 * change what a hub enforces. The expected file was written by the builder that had no flows.
 */
@QuarkusTest
class RulesetGoldenTest {

    @Inject RuleBuilder builder;
    @Inject EntityManager em;

    private int keys;

    @BeforeEach
    void scenario() {
        cleanup();
        QuarkusTransaction.requiringNew().run(() -> {
            Site office = site("01", "gold-office", "10.93.1.0/24", Site.KIND_INTERNAL);
            Site lab = site("02", "gold-lab", "10.93.2.0/24", Site.KIND_INTERNAL);
            Site labV6 = site("03", "gold-lab-v6", "fd93:2::/64", Site.KIND_INTERNAL);
            Site partner = site("04", "gold-partner", "203.0.113.0/28", Site.KIND_EXTERNAL);

            Resource nas = resource("11", office, "gold-nas", "10.93.1.10", "server");
            port("21", nas, 22, null, "tcp");
            port("22", nas, 443, null, "tcp");
            port("23", nas, 8000, 8010, "tcp");
            port("24", nas, 53, null, "both");
            Resource desk = resource("12", office, "gold-desk", "10.93.1.11", "computer");
            port("25", desk, 0, null, "both");
            ResourcePort seat = port("26", desk, 3389, null, "tcp");
            seat.maxConcurrentUsers = 1;
            Resource webOnly = resource("13", lab, "gold-web-rdp", "10.93.2.12", "computer");
            port("27", webOnly, 3389, null, "tcp").rdpAccessMode = "web-only";
            port("28", webOnly, 3000, 4000, "tcp");
            Resource printer = resource("14", lab, "gold-printer", "10.93.2.13", "printer");
            port("29", printer, 9100, null, "tcp");
            Resource v6 = resource("15", labV6, "gold-v6", "fd93:2::50", "server");
            port("30", v6, 22, null, "tcp");
            Resource api = resource("16", partner, "gold-partner-api", "203.0.113.5", "server");
            port("31", api, 443, null, "tcp");

            User anna = user("41", "gold-anna");
            User ben = user("42", "gold-ben");
            Peer annaPeer = peer("51", anna.id, "gold-anna-laptop", "10.8.93.1", "fd93:8::1");
            peer("52", ben.id, "gold-ben-with-a-name-long-enough-that-the-comment-has-to-be-cut-ümläut", "10.8.93.2", null);
            peer("53", null, "gold-gateway", "10.8.93.3", null);

            Role staff = role("61", "gold-staff");
            Role admins = role("62", "gold-admins");
            member(anna, staff);
            member(anna, admins);
            member(ben, staff);

            some("71", staff, nas, "21", "22");
            RoleResourceGrant all = RoleResourceGrant.createNew(admins.id, nas.id, true);
            all.id = id("72");
            all.persist();
            RoleResourceTypeGrant printers = RoleResourceTypeGrant.createNew(staff.id, lab.id, "printer");
            printers.id = id("73");
            printers.persist();
            RoleNetworkGrant wholeLab = RoleNetworkGrant.createNew(admins.id, lab.id);
            wholeLab.id = id("74");
            wholeLab.persist();
            RoleNetworkGrant wholePartner = RoleNetworkGrant.createNew(staff.id, partner.id);
            wholePartner.id = id("75");
            wholePartner.persist();
            direct("76", anna, desk);
            direct("77", ben, webOnly);
            direct("78", anna, v6);
            direct("79", ben, api);
            SiteResourceGrant siteDirect = SiteResourceGrant.createNew(lab.id, nas.id, true);
            siteDirect.id = id("80");
            siteDirect.persist();

            Settings settings = Settings.findById(Settings.SINGLETON_ID);
            settings.peerSelfShareEnabled = true;
            settings.wanInterface = null; // known, it adds a masquerade rule
            PeerSelfShare.createNew(annaPeer.id, ben.id, 8080, Instant.now().plus(1, ChronoUnit.HOURS)).persist();
        });
    }

    @AfterEach
    void cleanup() {
        QuarkusTransaction.requiringNew().run(() -> {
            PeerSelfShare.delete("ownerPeerId like ?1", "gold-%");
            Settings.<Settings>findById(Settings.SINGLETON_ID).peerSelfShareEnabled = false;
            for (String table : List.of("role_resource_grant_ports where grant_id", "user_roles where user_id",
                    "role_resource_grants where id", "role_resource_type_grants where id", "role_network_grants where id",
                    "user_resource_grants where id", "site_resource_grants where id", "peers where id", "users where id",
                    "roles where id", "resource_ports where id", "resources where id", "sites where id", "edge_hubs where id")) {
                em.createNativeQuery("delete from " + table + " like 'gold-%'").executeUpdate();
            }
        });
    }

    @Test
    void everyKindOfGrant_isWrittenAsBefore() throws Exception {
        assertThat(goldenLines()).isEqualTo(expected());
    }

    /** The first match decides, so a deny behind the allow it cuts into would do nothing. */
    @Test
    void aDeny_standsAheadOfEveryAllowForTheSamePort() {
        List<Flow> flows = QuarkusTransaction.requiringNew().call(() -> builder.flows()).stream()
                .filter(f -> f.comment().contains("gold-")).toList();

        Flow seat = only(flows, Flow.Action.DENY, "10.8.93.1", "10.93.1.11");
        assertThat(seat.protocol()).isEqualTo(Flow.Protocol.TCP);
        assertThat(seat.ports()).containsExactly(new Flow.PortRange(3389, null));
        Flow allPorts = flows.stream().filter(f -> f.action() == Flow.Action.ALLOW && f.src().equals("10.8.93.1")
                && f.dst().equals("10.93.1.11") && f.protocol() == Flow.Protocol.TCP).findFirst().orElseThrow();
        assertThat(allPorts.ports()).as("every port").isEmpty();
        assertThat(flows.indexOf(seat)).isLessThan(flows.indexOf(allPorts));

        Flow wholeLab = only(flows, Flow.Action.ALLOW, "10.8.93.1", "10.93.2.0/24");
        assertThat(wholeLab.protocol()).isEqualTo(Flow.Protocol.ANY);
        assertThat(flows.indexOf(only(flows, Flow.Action.DENY, "10.8.93.1", "10.93.2.12")))
                .isLessThan(flows.indexOf(wholeLab));
    }

    /** BR-046: one derivation. The same devices and networks at an edge hub reach the same there. */
    @Test
    void movedToAnEdge_theSameGrantsAmountToTheSameFlows() {
        List<Flow> before = goldenFlows(() -> builder.flows());
        QuarkusTransaction.requiringNew().run(() -> {
            EdgeHub edge = EdgeHub.createNew("gold-edge", 1.0, 1.0, null);
            edge.id = id("90");
            edge.persistAndFlush();
            Peer.update("edgeHubId = ?1 where id like 'gold-%'", edge.id);
            // An external network is reached through the central hub only.
            Site.update("edgeHubId = ?1 where id like 'gold-%' and kind = ?2", edge.id, Site.KIND_INTERNAL);
            Site.update("gatewayPeerId = ?1 where id = ?2", id("53"), id("02"));
        });

        assertThat(goldenFlows(() -> builder.flowsAtEdge(id("90")))).isNotEmpty()
                .containsExactlyInAnyOrderElementsOf(before.stream()
                        .filter(f -> !f.comment().contains("self-share") && !f.comment().contains("gold-partner")).toList());
        assertThat(goldenFlows(() -> builder.flows())).as("left at the central hub").isEmpty();
    }

    private static List<Flow> goldenFlows(java.util.concurrent.Callable<List<Flow>> flows) {
        return QuarkusTransaction.requiringNew().call(flows).stream().filter(f -> f.comment().contains("gold-")).toList();
    }

    private static Flow only(List<Flow> flows, Flow.Action action, String src, String dst) {
        List<Flow> found = flows.stream()
                .filter(f -> f.action() == action && f.src().equals(src) && f.dst().equals(dst)).toList();
        assertThat(found).as(action + " " + src + " -> " + dst).hasSize(1);
        return found.getFirst();
    }

    /** Only this scenario's lines: other test classes share the database. */
    private String goldenLines() {
        String text = RulesetTexts.withoutMarks(
                QuarkusTransaction.requiringNew().call(() -> builder.build().rulesetText()));
        return text.lines().filter(l -> l.contains("gold-")).collect(Collectors.joining("\n", "", "\n"));
    }

    private static String expected() throws Exception {
        try (InputStream in = RulesetGoldenTest.class.getResourceAsStream("/firewall/ruleset-golden.nft")) {
            assertThat(in).as("expected ruleset").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    // Fixed ids: some rules follow the iteration order of a map keyed by id.
    private static String id(String n) {
        return "gold-" + "0".repeat(29) + n;
    }

    private static Site site(String n, String name, String cidr, String kind) {
        Site s = Site.createNew(name, cidr, null);
        s.id = id(n);
        s.kind = kind;
        s.persist();
        return s;
    }

    private static Resource resource(String n, Site site, String name, String ip, String type) {
        Resource r = Resource.createNew(site.id, name, ip, null, type);
        r.id = id(n);
        r.persist();
        return r;
    }

    private static ResourcePort port(String n, Resource res, int port, Integer end, String transport) {
        ResourcePort p = ResourcePort.createNew(res.id, port, end, transport, "TCP", null, null, false, false, "native");
        p.id = id(n);
        p.persist();
        return p;
    }

    private static User user(String n, String name) {
        User u = User.createNew(name, name + "@example.test");
        u.id = id(n);
        u.persist();
        return u;
    }

    private Peer peer(String n, String userId, String name, String ip, String ip6) {
        byte[] key = new byte[32];
        key[0] = 93;
        key[1] = (byte) ++keys;
        Peer p = Peer.createNew(userId, name, Base64.getEncoder().encodeToString(key), ip);
        p.id = id(n);
        p.assignedIpv6 = ip6;
        if (userId == null) p.type = "site";
        p.persist();
        return p;
    }

    private static Role role(String n, String name) {
        Role r = Role.createNew(name, null);
        r.id = id(n);
        r.persist();
        return r;
    }

    private void member(User user, Role role) {
        em.flush();
        em.createNativeQuery("insert into user_roles (user_id, role_id) values (?1, ?2)")
                .setParameter(1, user.id).setParameter(2, role.id).executeUpdate();
    }

    private void some(String n, Role role, Resource res, String... ports) {
        RoleResourceGrant g = RoleResourceGrant.createNew(role.id, res.id, false);
        g.id = id(n);
        g.persist();
        em.flush();
        for (String p : ports) {
            em.createNativeQuery("insert into role_resource_grant_ports (grant_id, port_id) values (?1, ?2)")
                    .setParameter(1, g.id).setParameter(2, id(p)).executeUpdate();
        }
    }

    private static void direct(String n, User user, Resource res) {
        UserResourceGrant g = UserResourceGrant.createNew(user.id, res.id, true);
        g.id = id(n);
        g.persist();
    }
}
