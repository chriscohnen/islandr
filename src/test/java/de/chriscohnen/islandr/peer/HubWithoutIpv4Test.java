package de.chriscohnen.islandr.peer;

import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.auth.Session;
import de.chriscohnen.islandr.auth.SessionFilter;
import de.chriscohnen.islandr.auth.SessionService;
import de.chriscohnen.islandr.dns.DnsQueryHandler;
import de.chriscohnen.islandr.firewall.RuleBuilder;
import de.chriscohnen.islandr.settings.Settings;
import de.chriscohnen.islandr.user.User;
import de.chriscohnen.islandr.wg.WgAdapter;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * A hub whose tunnel carries IPv6 only (#86, BR-049 and BR-050): addresses, configurations, imports
 * and names all come from the one subnet there is. The last part is a hub with both and a device
 * without IPv4, which needs the hub's IPv6 address just the same.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class HubWithoutIpv4Test {

    private static final String V6 = "fd49:2::/64";

    @Inject PeerService peers;
    @Inject WgAdapter wg;
    @Inject RuleBuilder rules;
    @Inject DnsQueryHandler dns;
    @Inject SessionService sessions;
    @ConfigProperty(name = "islandr.wg.interface") String iface;

    private Runnable undo;
    private final List<String> onInterface = new ArrayList<>();

    @BeforeEach
    void ipv6Only() {
        Settings o = QuarkusTransaction.requiringNew().call(() -> Settings.findById(Settings.SINGLETON_ID));
        String v4 = o.wgSubnet, v6 = o.wgSubnet6, mode = o.tunnelMode, auto = o.allowedIpsMode, sup = o.splitSupernet,
                cdns = o.wgClientDns, zone = o.dnsResolverZone;
        boolean on = o.dnsResolverEnabled, self = o.selfServicePeerCreation;
        undo = () -> settings(s -> {
            s.wgSubnet = v4; s.wgSubnet6 = v6; s.tunnelMode = mode; s.allowedIpsMode = auto; s.splitSupernet = sup;
            s.wgClientDns = cdns; s.dnsResolverZone = zone; s.dnsResolverEnabled = on; s.selfServicePeerCreation = self;
        });
        settings(s -> {
            s.wgSubnet = null; s.wgSubnet6 = V6; s.tunnelMode = "SPLIT"; s.allowedIpsMode = "AUTO"; s.splitSupernet = "10.0.0.0/8";
            s.wgClientDns = null; s.dnsResolverZone = "six.test"; s.dnsResolverEnabled = true; s.selfServicePeerCreation = true;
        });
    }

    @AfterEach
    void restore() {
        undo.run();
        onInterface.forEach(k -> wg.removePeer(iface, k));
        QuarkusTransaction.requiringNew().run(() -> {
            Peer.delete("name like 'six-%'");
            Session.delete("principal like 'six-%'");
            User.delete("email like 'six-%'");
        });
    }

    // ── handing out addresses ──

    @Test
    void theNextAddressIsAnIpv6One_andThereIsNoIpv4ToOffer() {
        given().when().get("/api/v1/peers/next-ip").then().statusCode(412);
        given().when().get("/api/v1/peers/next-ip6").then().statusCode(200).body("assignedIpv6", startsWith("fd49:2::"));
    }

    @Test
    void theConfigurationCarriesIpv6Only() {
        String conf = create(user(), "six-laptop", "\"assignedIpv6\":\"fd49:2::50\"").statusCode(201).extract().path("conf");

        assertThat(conf).contains("\nAddress = fd49:2::50/128\n").contains("\nDNS = fd49:2::1\n").doesNotContain("null");
        assertThat(line(conf, "AllowedIPs")).startsWith("fd49:2::/64").doesNotContain(".");
    }

    @Test
    void anIpv4AddressIsRefused_becauseTheHubHasNoSubnetForIt() {
        create(user(), "six-old", "\"assignedIp\":\"10.8.0.77\"").statusCode(400).body(containsString("IPv4 subnet"));
    }

    @Test
    void someoneAddingTheirOwnDeviceGetsAnIpv6Address() {
        mine("six-own").statusCode(201)
                .body("peer.assignedIp", nullValue())
                .body("peer.assignedIpv6", startsWith("fd49:2::"))
                .body("conf", containsString("/128"));
    }

    @Test
    void onAHubWithBoth_someoneAddingTheirOwnDeviceGetsAnIpv4Address_asBefore() {
        settings(s -> s.wgSubnet = "10.49.2.0/24");
        mine("six-own4").statusCode(201)
                .body("peer.assignedIp", startsWith("10.49.2."))
                .body("peer.assignedIpv6", nullValue());
    }

    // ── networks behind a gateway ──

    @Test
    void aNetworkInsideTheTunnelsOwnSubnetIsRefused_inBothFamilies() {
        gateway("six-gw1", "fd49:2::/80").statusCode(400).body(containsString("overlaps"));
        gateway("six-gw2", "10.8.0.0/24").statusCode(201);
        settings(s -> s.wgSubnet = "10.49.2.0/24");
        gateway("six-gw3", "10.49.2.0/25").statusCode(400).body(containsString("overlaps"));
        gateway("six-gw4", "fd49:2::/80").statusCode(400).body(containsString("overlaps"));
    }

    // ── import ──

    @Test
    void theImportTakesTheAddressTheHubHasASubnetFor() {
        String both = livePeer("10.8.0.61/32, fd49:2::61/128");
        PeerDto.WgImportCandidate c = candidate(both);
        assertThat(c.importable()).isTrue();
        assertThat(c.ipv4Importable()).isFalse();
        assertThat(c.ipv6Importable()).isTrue();

        c = candidate(livePeer("10.8.0.62/32"));
        assertThat(c.importable()).isFalse();
        assertThat(c.blockedReason()).isEqualTo("no-ipv4-subnet");

        c = candidate(livePeer("10.8.0.63/32, fd50::63/128"));
        assertThat(c.importable()).isFalse();
        assertThat(c.blockedReason()).isEqualTo("outside-subnet");
    }

    @Test
    void onAHubWithBoth_theImportOffersBothAddresses() {
        settings(s -> s.wgSubnet = "10.49.2.0/24");
        PeerDto.WgImportCandidate c = candidate(livePeer("10.49.2.64/32, fd49:2::64/128"));
        assertThat(c.importable()).isTrue();
        assertThat(c.ipv4Importable()).isTrue();
        assertThat(c.ipv6Importable()).isTrue();
        // Outside the IPv4 subnet stays a reason to look at the settings, not one to drop the address silently.
        assertThat(candidate(livePeer("10.9.9.9/32, fd49:2::65/128")).blockedReason()).isEqualTo("outside-subnet");
    }

    // ── what else reads the subnet ──

    @Test
    void theHubsNameLeadsToItsIpv6Address() {
        DnsQueryHandler.Resolution r = dns.resolveForAdminPreview("hub.six.test");
        assertThat(r).isInstanceOfSatisfying(DnsQueryHandler.Resolution.Answer.class,
                a -> assertThat(a.ip()).isEqualTo("fd49:2::1"));
        assertThat(dns.resolvableNames()).extracting(DnsQueryHandler.ResolvableName::fqdn).contains("hub.six.test");
        assertThat(dns.resolveReverseForAdminPreview("fd49:2::1")).isInstanceOfSatisfying(
                DnsQueryHandler.Resolution.Answer.class, a -> assertThat(a.fqdn()).isEqualTo("hub.six.test"));
    }

    @Test
    void rulesetAtlasAndPreviewWorkWithoutIt() {
        assertThat(QuarkusTransaction.requiringNew().call(() -> rules.build().rulesetText())).contains("table inet islandr").doesNotContain("null");
        given().when().get("/api/v1/acl/atlas").then().statusCode(200)
                .body("hubIp4", nullValue()).body("hubIp6", equalTo("fd49:2::1"));
        given().queryParam("tunnelMode", "SPLIT").queryParam("allowedIpsMode", "AUTO").queryParam("splitSupernet", "10.0.0.0/8")
                .when().get("/api/v1/settings/allowed-ips-preview").then().statusCode(200)
                .body("preview", startsWith("fd49:2::/64"))
                .body("sitesOutsideSupernetCount", equalTo(0))
                .body("supernetWide", nullValue());
        given().when().get("/api/v1/settings").then().statusCode(200).body("computedAllowedIpsPreview", startsWith("fd49:2::/64"));
    }

    // ── a hub with both, a device without IPv4 ──

    @Test
    void onAHubWithBoth_aDeviceWithoutIpv4IsSentToTheHubsIpv6Address() {
        settings(s -> { s.wgSubnet = "10.49.2.0/24"; s.wgClientDns = "10.49.2.1, 1.1.1.1"; });
        String userId = user();
        String conf = create(userId, "six-v6", "\"assignedIpv6\":\"fd49:2::70\"").statusCode(201).extract().path("conf");
        assertThat(line(conf, "DNS")).isEqualTo("fd49:2::1, 1.1.1.1");
        assertThat(line(conf, "AllowedIPs")).startsWith("fd49:2::/64").doesNotContain(".");

        conf = create(userId, "six-both", "\"assignedIp\":\"10.49.2.71\",\"assignedIpv6\":\"fd49:2::71\"")
                .statusCode(201).extract().path("conf");
        assertThat(line(conf, "DNS")).isEqualTo("10.49.2.1, 1.1.1.1");
        assertThat(line(conf, "AllowedIPs")).contains("10.0.0.0/8", "fd49:2::/64");

        // A configuration just handed out is not out of date, whichever of the two lists it carries.
        QuarkusTransaction.requiringNew().run(() ->
                assertThat(peers.staleConfigPeerIds(Peer.list("name like 'six-%'"))).isEmpty());
    }

    /** Taking the IPv4 address away changes the DNS line and the routes, so the device needs its configuration again. */
    @Test
    void onAHubWithBoth_losingTheIpv4AddressMakesTheConfigurationOutOfDate() {
        settings(s -> s.wgSubnet = "10.49.2.0/24");
        String id = create(user(), "six-shrinks", "\"assignedIp\":\"10.49.2.72\",\"assignedIpv6\":\"fd49:2::72\"")
                .statusCode(201).extract().path("peer.id");
        QuarkusTransaction.requiringNew().run(() -> Peer.update("assignedIp = null where id = ?1", id));
        QuarkusTransaction.requiringNew().run(() ->
                assertThat(peers.staleConfigPeerIds(Peer.list("id", id))).containsExactly(id));
    }

    // ── helpers ──

    private static void settings(Consumer<Settings> change) {
        QuarkusTransaction.requiringNew().run(() -> change.accept(Settings.findById(Settings.SINGLETON_ID)));
    }

    private static String line(String conf, String key) {
        return conf.lines().filter(l -> l.startsWith(key + " = ")).findFirst().orElseThrow().substring(key.length() + 3);
    }

    private static String user() {
        return QuarkusTransaction.requiringNew().call(() -> {
            User u = User.createNew("Six", "six-" + UUID.randomUUID() + "@example.test");
            u.persist();
            return u.id;
        });
    }

    private static io.restassured.response.ValidatableResponse create(String userId, String name, String addresses) {
        return given().contentType("application/json").body("{\"name\":\"" + name + "\"," + addresses + "}")
                .when().post("/api/v1/users/" + userId + "/peers").then();
    }

    private static io.restassured.response.ValidatableResponse gateway(String name, String cidrs) {
        String ip6 = "fd49:2::1:" + Integer.toHexString(name.hashCode() & 0xffff);
        return given().contentType("application/json")
                .body("{\"name\":\"" + name + "\",\"type\":\"site\",\"assignedIpv6\":\"" + ip6 + "\",\"siteAllowedCidrs\":\"" + cidrs + "\"}")
                .when().post("/api/v1/peers").then();
    }

    /** Through the portal's own endpoint, signed in as an ordinary user instead of the admin. */
    private io.restassured.response.ValidatableResponse mine(String name) {
        String userId = user();
        Session session = QuarkusTransaction.requiringNew().call(() -> sessions.create(Session.MICROSOFT, "six-" + userId, userId));
        RequestSpecification admin = RestAssured.requestSpecification;
        RestAssured.requestSpecification = null;
        try {
            return given().contentType("application/json").cookie(SessionFilter.COOKIE_NAME, session.id)
                    .body("{\"name\":\"" + name + "\",\"deviceType\":\"laptop\"}")
                    .when().post("/api/v1/peers/mine").then();
        } finally {
            RestAssured.requestSpecification = admin;
        }
    }

    private String livePeer(String allowedIps) {
        String key = (UUID.randomUUID() + "" + UUID.randomUUID()).replace("-", "").substring(0, 43) + "=";
        wg.setPeer(iface, key, allowedIps, null);
        onInterface.add(key);
        return key;
    }

    private PeerDto.WgImportCandidate candidate(String key) {
        return QuarkusTransaction.requiringNew().call(peers::wgImportPreview).stream()
                .filter(c -> c.publicKey().equals(key)).findFirst().orElseThrow();
    }
}
