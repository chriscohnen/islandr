package de.chriscohnen.islandr.peer;

import de.chriscohnen.islandr.acl.Resource;
import de.chriscohnen.islandr.acl.ResourcePort;
import de.chriscohnen.islandr.acl.Site;
import de.chriscohnen.islandr.acl.UserResourceGrant;
import de.chriscohnen.islandr.apikey.ApiKeyScope;
import de.chriscohnen.islandr.apikey.ApiKeyService;
import de.chriscohnen.islandr.audit.AuditLog;
import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.dns.DnsQueryHandler;
import de.chriscohnen.islandr.firewall.RuleBuilder;
import de.chriscohnen.islandr.settings.Settings;
import de.chriscohnen.islandr.user.User;
import de.chriscohnen.islandr.wg.WgAdapter;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.WebApplicationException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * BR-048 (#86): a peer needs at least one address, and that one may be IPv6. Everything a peer goes
 * through — import, ruleset, configuration, export, editing, audit, diagnostics, names — has to work
 * without an IPv4 address, and must never write the word "null" where the address would be.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class PeerWithoutIpv4Test {

    private static final String SUBNET6 = "fd86:5ee:bad:c0de::1/64";
    private static final AtomicInteger NEXT = new AtomicInteger(0x100);

    @Inject PeerService peers;
    @Inject WgAdapter wg;
    @Inject RuleBuilder rules;
    @Inject DnsQueryHandler dns;
    @Inject ApiKeyService apiKeys;
    @ConfigProperty(name = "islandr.wg.interface") String iface;

    private String subnet6;
    private final List<String> onInterface = new ArrayList<>();

    @BeforeEach
    void anIpv6Subnet() {
        subnet6 = setSubnet6(SUBNET6);
    }

    @AfterEach
    void restore() {
        setSubnet6(subnet6);
        onInterface.forEach(k -> wg.removePeer(iface, k));
        QuarkusTransaction.requiringNew().run(() -> {
            UserResourceGrant.delete("resourceId like 'v6only-%'");
            ResourcePort.delete("resourceId like 'v6only-%'");
            Resource.delete("id like 'v6only-%'");
            Site.delete("id like 'v6only-%'");
            Peer.delete("name like 'v6only-%'");
        });
    }

    // ── import ──

    @Test
    void aPeerWithOnlyIpv6IsImported_andFilteredOnIpv6() {
        String ip6 = nextIp6();
        String key = livePeer(ip6 + "/128");
        PeerDto.WgImportCandidate c = candidate(key);
        assertThat(c.importable()).isTrue();
        assertThat(c.blockedReason()).isNull();

        User anna = user();
        importOne(key, null, ip6, anna.id, "client", null);

        Peer p = byKey(key);
        assertThat(p.assignedIp).isNull();
        assertThat(p.assignedIpv6).isEqualTo(ip6);

        grantAServer(anna.id);
        assertThat(QuarkusTransaction.requiringNew().call(() -> rules.build().rulesetText()))
                .contains("ip6 saddr " + ip6 + " ip6 daddr fd86:30::5")
                .doesNotContain("null");
    }

    @Test
    void bothAddressesOfADualStackPeerAreImported() {
        String ip = peers.suggestNextIp(), ip6 = nextIp6();
        String key = livePeer(ip + "/32," + ip6 + "/128");
        importOne(key, ip, ip6, null, "client", null);
        assertThat(byKey(key).assignedIp).isEqualTo(ip);
        assertThat(byKey(key).assignedIpv6).isEqualTo(ip6);
    }

    /** wg lists AllowedIPs in the order they were written; the network behind a gateway is no address of its own. */
    @Test
    void theNetworkBehindAGatewayIsNotTakenForItsAddress() {
        String ip6 = nextIp6();
        String key = livePeer("192.168.86.0/24," + ip6 + "/128");
        PeerDto.WgImportCandidate c = candidate(key);
        assertThat(c.assignedIp()).isNull();
        assertThat(c.assignedIpv6()).isEqualTo(ip6);
        assertThat(c.siteAllowedCidrs()).isEqualTo("192.168.86.0/24");
        assertThat(c.importable()).isTrue();
    }

    @Test
    void whatTheImportWouldRefuseIsNotOffered_andTheReasonIsNamed() {
        String ip6 = nextIp6();
        assertBlocked(livePeer("fd99::5/128"), "outside-subnet");
        assertBlocked(livePeer("172.31.250.9/32"), "outside-subnet");
        assertBlocked(livePeer("192.168.87.0/24"), "no-address");
        assertBlocked(livePeer(""), "no-address");
        String key = livePeer(ip6 + "/128");
        setSubnet6(null);
        assertBlocked(key, "no-ipv6-subnet");
    }

    /** Without an IPv6 subnet a dual-stack peer is still importable, as before, with its IPv4 address. */
    @Test
    void anIpv6AddressIslandrCannotTakeIsNamed_notDroppedSilently() {
        String ip = peers.suggestNextIp();
        String key = livePeer(ip + "/32," + nextIp6() + "/128");
        assertThat(candidate(key).ipv6Importable()).isTrue();
        setSubnet6(null);
        PeerDto.WgImportCandidate c = candidate(key);
        assertThat(c.importable()).isTrue();
        assertThat(c.ipv6Importable()).isFalse();
    }

    @Test
    void anImportWithoutAnyAddressIsRefused() {
        assertThatThrownBy(() -> importOne(key(), null, null, null, "client", null))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("at least one address");
        assertThatThrownBy(() -> importOne(key(), "", " ", null, "client", null))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void theSameIpv6InAnotherSpellingIsTaken() {
        String ip6 = nextIp6();
        importOne(key(), null, ip6, null, "client", null);
        String longForm = ip6.replace("::", ":0:0:0:").toUpperCase();
        assertThatThrownBy(() -> importOne(key(), null, longForm, null, "client", null))
                .isInstanceOfSatisfying(WebApplicationException.class,
                        e -> assertThat(e.getResponse().getStatus()).isEqualTo(409));
    }

    // ── configuration ──

    @Test
    void theConfigurationCarriesTheIpv6Alone() {
        String ip6 = nextIp6();
        String conf = createOverRest("v6only-conf", ip6);
        assertThat(conf).contains("Address = " + ip6 + "/128\n").doesNotContain("null");
        assertThat(peers.exportPeersAsWgConf())
                .contains("AllowedIPs = " + ip6 + "/128\n").doesNotContain("null");
        Peer p = Peer.<Peer>find("name", "v6only-conf").firstResult();
        onInterface.add(p.publicKey);
        assertThat(wg.showPeers(iface)).filteredOn(s -> s.publicKey().equals(p.publicKey))
                .singleElement().extracting(WgAdapter.PeerStatus::allowedIps).isEqualTo(ip6 + "/128");
    }

    // ── editing ──

    @Test
    void renamingKeepsTheAddresses() {
        String ip6 = nextIp6();
        createOverRest("v6only-rename", ip6);
        Peer p = Peer.<Peer>find("name", "v6only-rename").firstResult();
        put(p.id, "{\"name\":\"v6only-renamed\",\"assignedIpv6\":\"" + ip6 + "\"}")
                .statusCode(200).body("peer.assignedIp", nullValue()).body("peer.assignedIpv6", equalTo(ip6));
    }

    /** A request that forgets the field must not take the address away, one that empties it does. */
    @Test
    void theIpv4GoesOnlyWhenItIsEmptiedOnPurpose_andNeverTheLastAddress() {
        String ip = peers.suggestNextIp(), ip6 = nextIp6();
        importOne(key("v6only-edit"), ip, ip6, null, "client", null);
        Peer p = Peer.<Peer>find("assignedIp", ip).firstResult();

        put(p.id, "{\"name\":\"v6only-edit\",\"assignedIpv6\":\"" + ip6 + "\"}")
                .statusCode(200).body("peer.assignedIp", equalTo(ip));
        put(p.id, "{\"name\":\"v6only-edit\",\"assignedIp\":\"\",\"assignedIpv6\":\"" + ip6 + "\"}")
                .statusCode(200).body("peer.assignedIp", nullValue());
        put(p.id, "{\"name\":\"v6only-edit\",\"assignedIp\":\"\"}").statusCode(400);

        String other = nextIp6();
        put(p.id, "{\"name\":\"v6only-edit\",\"assignedIpv6\":\"" + other + "\"}").statusCode(200);
        assertThat(lastAudit("peer.update")).contains(ip6, other);
    }

    // ── what else names the address ──

    @Test
    void everyWayToCreateAndSwitchAPeerWorksWithoutIpv4() {
        User owner = user();
        String clientIp = nextIp6(), siteIp = nextIp6(), externalIp = nextIp6();
        String client = post("/api/v1/users/" + owner.id + "/peers", body("v6only-client", clientIp, ""));
        assertThat(lastAudit("peer.create")).contains(clientIp).doesNotContain("\"null\"");
        post("/api/v1/peers", body("v6only-site", siteIp, ",\"type\":\"site\",\"siteAllowedCidrs\":\"192.168.186.0/24\""));
        assertThat(lastAudit("peer.create")).contains(siteIp);

        String apiKey = apiKeys.create("v6only", Set.of(ApiKeyScope.PEERS_WRITE), null, "admin").rawKey();
        given().header("Authorization", "Bearer " + apiKey).contentType("application/json")
                .body(body("v6only-external", externalIp, ""))
                .when().post("/api/external/v1/peers?userId=" + owner.id).then().statusCode(201);
        assertThat(lastAudit("peer.create")).contains(externalIp);

        given().contentType("application/json").body("{\"enabled\":false}")
                .when().put("/api/v1/users/" + owner.id + "/enabled").then().statusCode(200);
        given().contentType("application/json").body("{\"enabled\":true,\"restorePeerIds\":[\"" + client + "\"]}")
                .when().put("/api/v1/users/" + owner.id + "/enabled").then().statusCode(200);
        assertThat(lastAudit("peer.enable")).contains(clientIp);

    }

    @Test
    void diagnosticsProbeTheIpv6() {
        for (String probe : List.of("ping", "tracepath", "mtr")) { // one peer each: probes are limited per peer
            String ip6 = nextIp6();
            String id = post("/api/v1/users/" + user().id + "/peers", body("v6only-" + probe, ip6, ""));
            given().contentType("application/json")
                    .when().post("/api/v1/peers/" + id + "/diagnostics/" + probe)
                    .then().statusCode(200).body("path[1].detail", equalTo(ip6));
        }
    }

    @Test
    void theDashboardShowsTheAddressItHas() {
        String ip6 = nextIp6();
        String id = post("/api/v1/users/" + user().id + "/peers", body("v6only-live", ip6, ""));
        QuarkusTransaction.requiringNew().run(() -> Peer.<Peer>findById(id).lastSeenAt = Instant.now());
        String live = "topology.livePeers.find { it.id == '" + id + "' }";
        given().when().get("/api/v1/dashboard").then().statusCode(200)
                .body(live + ".assignedIp", nullValue()).body(live + ".assignedIpv6", equalTo(ip6));
    }

    @Test
    void itsNameResolvesToTheIpv6() {
        String ip6 = nextIp6();
        createOverRest("v6only-name", ip6);
        String[] before = new String[1];
        boolean[] on = new boolean[1];
        QuarkusTransaction.requiringNew().run(() -> {
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            on[0] = s.dnsResolverEnabled;
            before[0] = s.dnsResolverZone;
            s.dnsResolverEnabled = true;
            s.dnsResolverZone = "v6only.test";
        });
        try {
            DnsQueryHandler.Resolution r = dns.resolveForAdminPreview("v6only-name.v6only.test");
            assertThat(r).isInstanceOfSatisfying(DnsQueryHandler.Resolution.Answer.class, a -> {
                assertThat(a.ip()).isNull();
                assertThat(a.ip6()).isEqualTo(ip6);
            });
            given().contentType("application/json").body("{\"name\":\"v6only-name.v6only.test\",\"type\":\"A\"}")
                    .when().post("/api/v1/dns/lookup").then().statusCode(200).body("result", equalTo("nodata"));
        } finally {
            QuarkusTransaction.requiringNew().run(() -> {
                Settings s = Settings.findById(Settings.SINGLETON_ID);
                s.dnsResolverEnabled = on[0];
                s.dnsResolverZone = before[0];
            });
        }
    }

    // ── helpers ──

    private static String setSubnet6(String cidr) {
        return QuarkusTransaction.requiringNew().call(() -> {
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            String old = s.wgSubnet6;
            s.wgSubnet6 = cidr;
            return old;
        });
    }

    private static String nextIp6() {
        return "fd86:5ee:bad:c0de::" + Integer.toHexString(NEXT.getAndIncrement());
    }

    private String key() {
        return ("V6" + UUID.randomUUID().toString().replace("-", "")).concat("AAAAAAAAAAAA").substring(0, 43) + "=";
    }

    private String nameForNextImport = null;

    private String key(String name) {
        nameForNextImport = name;
        return key();
    }

    private String livePeer(String allowedIps) {
        String key = key();
        wg.setPeer(iface, key, allowedIps, null);
        onInterface.add(key);
        return key;
    }

    private PeerDto.WgImportCandidate candidate(String key) {
        return QuarkusTransaction.requiringNew().call(peers::wgImportPreview).stream()
                .filter(c -> c.publicKey().equals(key)).findFirst().orElseThrow();
    }

    private void assertBlocked(String key, String reason) {
        PeerDto.WgImportCandidate c = candidate(key);
        assertThat(c.importable()).as(reason).isFalse();
        assertThat(c.blockedReason()).isEqualTo(reason);
    }

    private void importOne(String key, String ip, String ip6, String userId, String type, String cidrs) {
        String name = nameForNextImport != null ? nameForNextImport : "v6only-" + key.substring(2, 12);
        nameForNextImport = null;
        assertThat(peers.wgImport(List.of(new PeerDto.WgImportEntry(key, name, ip, ip6, userId, type, cidrs))))
                .singleElement().extracting(PeerDto.WgImportResult::status).isEqualTo("imported");
    }

    private static Peer byKey(String key) {
        return Peer.<Peer>find("publicKey", key).firstResult();
    }

    private static User user() {
        return QuarkusTransaction.requiringNew().call(() -> {
            String tag = UUID.randomUUID().toString().substring(0, 8);
            User u = User.createNew("V6 " + tag, "v6only-" + tag + "@example.test");
            u.persist();
            return u;
        });
    }

    private static void grantAServer(String userId) {
        QuarkusTransaction.requiringNew().run(() -> {
            Site site = Site.createNew("v6only-site", "fd86:30::/64", null);
            site.id = "v6only-site";
            site.persist();
            Resource r = Resource.createNew(site.id, "v6only-server", "fd86:30::5", null, "computer");
            r.id = "v6only-server";
            r.persist();
            ResourcePort.createNew(r.id, 22, null, "tcp", "SSH", null, null, false, false, null).persist();
            UserResourceGrant.createNew(userId, r.id, true).persist();
        });
    }

    private String createOverRest(String name, String ip6) {
        return given().contentType("application/json").body(body(name, ip6, ""))
                .when().post("/api/v1/users/" + user().id + "/peers")
                .then().statusCode(201).extract().path("conf");
    }

    private static String body(String name, String ip6, String more) {
        return "{\"name\":\"" + name + "\",\"assignedIpv6\":\"" + ip6 + "\"" + more + "}";
    }

    private static String post(String path, String body) {
        return given().contentType("application/json").body(body)
                .when().post(path).then().statusCode(201).extract().path("peer.id");
    }

    private static io.restassured.response.ValidatableResponse put(String id, String body) {
        return given().contentType("application/json").body(body).when().put("/api/v1/peers/" + id).then();
    }

    private static String lastAudit(String action) {
        return AuditLog.<AuditLog>find("action = ?1 order by createdAt desc", action).firstResult().metaJson;
    }
}
