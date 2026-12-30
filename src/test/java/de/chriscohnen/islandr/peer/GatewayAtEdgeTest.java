package de.chriscohnen.islandr.peer;

import de.chriscohnen.islandr.acl.EdgeHub;
import de.chriscohnen.islandr.acl.Resource;
import de.chriscohnen.islandr.acl.ResourcePort;
import de.chriscohnen.islandr.acl.Site;
import de.chriscohnen.islandr.acl.SiteResourceGrant;
import de.chriscohnen.islandr.audit.AuditLog;
import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.firewall.RuleBuilder;
import de.chriscohnen.islandr.firewall.RulesetService;
import de.chriscohnen.islandr.settings.Settings;
import de.chriscohnen.islandr.wg.MockWgAdapter;
import de.chriscohnen.islandr.wg.WgAdapter;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;

/**
 * A site gateway may dial an edge hub, and the networks behind it are where it dials in (BR-045).
 *
 * <p>The move from the central hub is the interesting half: the gateway and its networks change
 * together or not at all. A network left behind would be shown, and its site-direct grants
 * rendered, at a hub that no longer has a tunnel to it.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class GatewayAtEdgeTest {

    private static final String MARK = "gwedge";
    private static final String SERVER_KEY = "sWPGBA3mT1zuSSVN2Eut1v3dMFqoKFsKnMR8wBTQGEo=";

    @Inject WgAdapter wg;
    @Inject RuleBuilder rules;
    @Inject RulesetService rulesets;

    /** Own block, see PeerHubAssignmentTest. */
    private static final AtomicInteger HOST = new AtomicInteger(100);

    @BeforeEach
    @AfterEach
    void wipe() {
        mock().forceUnavailable = false;
        QuarkusTransaction.requiringNew().run(() -> {
            SiteResourceGrant.delete("siteId in (select s.id from Site s where s.name like ?1)", MARK + "-%");
            ResourcePort.delete("resourceId in (select r.id from Resource r where r.name like ?1)", MARK + "-%");
            Resource.delete("name like ?1", MARK + "-%");
            Site.delete("name like ?1", MARK + "-%");
            Peer.delete("name like ?1", MARK + "-%");
            EdgeHub.delete("name like ?1", MARK + "-%");
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            if (s != null) s.edgeHubsEnabled = true;   // precondition, not the subject
        });
        HOST.set(100);
    }

    // -- creating ---------------------------------------------------------------

    @Test
    void aGatewayCanBeCreatedAtAnEdge_withTheKeyItAlreadyHas() {
        String edge = edge(true);
        String key = randomKey();

        String id = createGateway(edge, key);

        given().when().get("/api/v1/peers/" + id).then().statusCode(200)
                .body("edgeHubId", is(edge)).body("publicKey", is(key)).body("type", is("site"));
        assertThat(keysOnTheHub()).as("it dials the edge, not this hub").doesNotContain(key);
    }

    @Test
    void anEdgeWithoutEndpointTakesNoGatewayEither() {
        given().contentType("application/json").body(gatewayBody(edge(false), randomKey()))
                .when().post("/api/v1/peers").then().statusCode(400).body(containsString("endpoint"));
    }

    // -- moving -----------------------------------------------------------------

    @Test
    void movingAGateway_takesItsNetworksAlong_andKeepsKeyAndAddress() {
        String target = edge(true);
        String key = randomKey();
        String gateway = createGateway(null, key);
        String address = given().when().get("/api/v1/peers/" + gateway).then().extract().path("assignedIp");
        String first = network("alpha", gateway, null);
        String second = network("beta", gateway, edge(true));   // listed at another edge until now
        String other = network("gamma", createGateway(null, randomKey()), null);
        assertThat(keysOnTheHub()).contains(key);

        move(gateway, target).statusCode(200).body("edgeHubId", is(target))
                .body("publicKey", is(key)).body("assignedIp", is(address));

        assertThat(edgeOf(first)).isEqualTo(target);
        assertThat(edgeOf(second)).isEqualTo(target);
        assertThat(edgeOf(other)).as("another gateway's network").isNull();
        assertThat(keysOnTheHub()).as("no key works at two hubs").doesNotContain(key);
        assertThat(lastAudit("peer.hub_move", gateway)).contains(target)
                .contains(MARK + "-alpha").contains(MARK + "-beta").doesNotContain(MARK + "-gamma");
    }

    @Test
    void theEditForm_movesTheSameWay_andLeavesTheSameTrace() {
        String target = edge(true);
        String gateway = createGateway(null, randomKey());
        String site = network("alpha", gateway, null);

        update(gateway, target, "10.77.0.0/24").statusCode(200).body("peer.edgeHubId", is(target));

        assertThat(edgeOf(site)).isEqualTo(target);
        assertThat(lastAudit("peer.hub_move", gateway)).contains(target).contains(MARK + "-alpha");
    }

    @Test
    void aRefusedMove_changesNeitherGatewayNorNetworks() {
        String gateway = createGateway(null, randomKey());
        String site = network("alpha", gateway, null);

        move(gateway, edge(false)).statusCode(400);
        assertCentral(gateway, site);

        String target = edge(true);
        mock().forceUnavailable = true;
        move(gateway, target).statusCode(503);
        mock().forceUnavailable = false;
        assertCentral(gateway, site);
    }

    /** The rest of the form is checked first: a typing error must not cost a site its tunnel. */
    @Test
    void anEditThatIsRefused_doesNotTakeTheGatewayOffTheHub() {
        String key = randomKey();
        String gateway = createGateway(null, key);
        String site = network("alpha", gateway, null);

        update(gateway, edge(true), "not-a-network").statusCode(400);

        assertCentral(gateway, site);
        assertThat(keysOnTheHub()).contains(key);
    }

    @Test
    void theWayBackStaysClosed() {
        String target = edge(true);
        String gateway = createGateway(target, randomKey());
        String site = network("alpha", gateway, null);

        move(gateway, null).statusCode(409).body(containsString("cannot revoke"));
        move(gateway, edge(true)).statusCode(409).body(containsString("cannot revoke"));

        assertThat(edgeOf(site)).isEqualTo(target);
    }

    // -- networks follow their gateway --------------------------------------------

    @Test
    void aNetworkIsWhereItsGatewayDialsIn() {
        String here = edge(true);
        String gateway = createGateway(here, randomKey());

        String created = network("alpha", gateway, null);
        assertThat(edgeOf(created)).as("nothing said: follows the gateway").isEqualTo(here);

        String later = network("beta", null, null);
        assertThat(edgeOf(later)).isNull();
        putNetwork(later, "beta", gateway, null).statusCode(200).body("edgeHubId", is(here));

        putNetwork(later, "beta", gateway, edge(true)).statusCode(400).body(containsString("gateway"));
        assertThat(edgeOf(later)).isEqualTo(here);
    }

    /** Networks listed at an edge while their gateway still dials the central hub exist today and stay valid. */
    @Test
    void aCentralGateway_doesNotForceItsNetworksAnywhere() {
        String edge = edge(true);
        String gateway = createGateway(null, randomKey());
        String site = network("alpha", gateway, edge);
        assertThat(edgeOf(site)).isEqualTo(edge);
        putNetwork(site, "alpha", gateway, null).statusCode(200).body("edgeHubId", nullValue());
    }

    @Test
    void networksImportedFromAGateway_followItToo() {
        String here = edge(true);
        String gateway = createGateway(here, randomKey());
        given().contentType("application/json")
                .body("{\"networks\":[{\"peerId\":\"" + gateway + "\",\"cidr\":\"10.77.0.0/24\",\"name\":\""
                        + MARK + "-imported\"}]}")
                .when().post("/api/v1/sites/gateway-import").then().statusCode(200).body("[0].status", is("imported"));
        String id = QuarkusTransaction.requiringNew()
                .call(() -> Site.<Site>find("name", MARK + "-imported").firstResult().id);
        assertThat(edgeOf(id)).isEqualTo(here);
    }

    // -- the central hub's ruleset --------------------------------------------------

    @Test
    void siteDirectGrants_leaveTheCentralRuleset_withTheirGateway() {
        String gateway = createGateway(null, randomKey());
        String site = network("alpha", gateway, null);
        siteDirectGrant(site);
        String comment = "peer=" + MARK + "-alpha";
        assertThat(ruleset()).contains(comment);

        move(gateway, edge(true)).statusCode(200);
        assertThat(ruleset()).as("this traffic does not pass here any more").doesNotContain(comment);
    }

    /** Choosing another gateway for a network is a change of the rules, not only of the list. */
    @Test
    void aNetworkGivenAGatewayAtAnEdge_isAppliedToTheFirewall() {
        String site = network("alpha", createGateway(null, randomKey()), null);
        siteDirectGrant(site);
        String comment = "peer=" + MARK + "-alpha";
        given().when().post("/api/v1/firewall/resync").then().statusCode(200).body("rulesetText", containsString(comment));

        putNetwork(site, "alpha", createGateway(edge(true), randomKey()), null).statusCode(200);

        assertThat(rulesets.awaitIdle(Duration.ofSeconds(20))).isTrue();
        assertThat(given().when().get("/api/v1/firewall").then().extract().<String>path("rulesetText"))
                .doesNotContain(comment);
    }

    /** The assignment of the network alone moves no traffic: its gateway still dials in here. */
    @Test
    void aNetworkListedAtAnEdge_keepsItsRules_whileTheGatewayIsCentral() {
        String site = network("alpha", createGateway(null, randomKey()), edge(true));
        siteDirectGrant(site);
        assertThat(ruleset()).contains("peer=" + MARK + "-alpha");
    }

    // -- helpers ------------------------------------------------------------------

    private MockWgAdapter mock() {
        return (MockWgAdapter) io.quarkus.arc.ClientProxy.unwrap(wg);
    }

    private List<String> keysOnTheHub() {
        return mock().showPeers("wg0").stream().map(WgAdapter.PeerStatus::publicKey).toList();
    }

    private String ruleset() {
        return QuarkusTransaction.requiringNew().call(() -> rules.build().rulesetText());
    }

    private static String randomKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    private String edge(boolean ready) {
        return QuarkusTransaction.requiringNew().call(() -> {
            EdgeHub e = EdgeHub.createNew(MARK + "-" + UUID.randomUUID(), -33.45, -70.67, null);
            if (ready) {
                e.endpoint = "edge.example:51820";
                e.serverPublicKey = SERVER_KEY;
            }
            e.persist();
            return e.id;
        });
    }

    private static String quoted(String value) {
        return value == null ? "null" : "\"" + value + "\"";
    }

    private static String gatewayBody(String edgeHubId, String publicKey) {
        return "{\"name\":\"" + MARK + "-" + UUID.randomUUID() + "\",\"assignedIp\":\"10.8.0."
                + HOST.getAndIncrement() + "\",\"type\":\"site\",\"siteAllowedCidrs\":\"10.77.0.0/24\""
                + ",\"publicKey\":\"" + publicKey + "\",\"edgeHubId\":" + quoted(edgeHubId) + "}";
    }

    private String createGateway(String edgeHubId, String publicKey) {
        String body = gatewayBody(edgeHubId, publicKey)
                // two gateways must not claim one network
                .replace("10.77.0.0/24", "10.77." + (HOST.get() - 101) + ".0/24");
        return given().contentType("application/json").body(body)
                .when().post("/api/v1/peers").then().statusCode(201).extract().path("peer.id");
    }

    private ValidatableResponse move(String peerId, String target) {
        return given().contentType("application/json")
                .body(target == null ? "{}" : "{\"edgeHubId\":\"" + target + "\"}")
                .when().post("/api/v1/peers/" + peerId + "/hub").then();
    }

    private ValidatableResponse update(String peerId, String edgeHubId, String cidrs) {
        Peer p = QuarkusTransaction.requiringNew().call(() -> Peer.<Peer>findById(peerId));
        return given().contentType("application/json")
                .body("{\"name\":\"" + p.name + "\",\"assignedIp\":\"" + p.assignedIp + "\",\"type\":\"site\""
                        + ",\"siteAllowedCidrs\":\"" + cidrs + "\",\"edgeHubId\":" + quoted(edgeHubId) + "}")
                .when().put("/api/v1/peers/" + peerId).then();
    }

    private static String networkBody(String suffix, String gatewayPeerId, String edgeHubId) {
        return "{\"name\":\"" + MARK + "-" + suffix + "\",\"cidr\":\"10.78." + (suffix.charAt(0) - 'a') + ".0/24\""
                + ",\"gatewayPeerId\":" + quoted(gatewayPeerId) + ",\"edgeHubId\":" + quoted(edgeHubId) + "}";
    }

    private String network(String suffix, String gatewayPeerId, String edgeHubId) {
        return given().contentType("application/json").body(networkBody(suffix, gatewayPeerId, edgeHubId))
                .when().post("/api/v1/sites").then().statusCode(201).extract().path("id");
    }

    private ValidatableResponse putNetwork(String id, String suffix, String gatewayPeerId, String edgeHubId) {
        return given().contentType("application/json").body(networkBody(suffix, gatewayPeerId, edgeHubId))
                .when().put("/api/v1/sites/" + id).then();
    }

    private String edgeOf(String siteId) {
        return QuarkusTransaction.requiringNew().call(() -> Site.<Site>findById(siteId).edgeHubId);
    }

    private void assertCentral(String gateway, String site) {
        given().when().get("/api/v1/peers/" + gateway).then().statusCode(200).body("edgeHubId", nullValue());
        assertThat(edgeOf(site)).isNull();
    }

    private void siteDirectGrant(String siteId) {
        QuarkusTransaction.requiringNew().run(() -> {
            Site target = Site.createNew(MARK + "-target", "10.79.0.0/24", null);
            target.persist();
            Resource r = Resource.createNew(target.id, MARK + "-printer", "10.79.0.9", null, "printer");
            r.persist();
            ResourcePort.createNew(r.id, 9100, null, "tcp", "RAW", null, null, true, false, "native").persist();
            SiteResourceGrant.createNew(siteId, r.id, true).persist();
        });
    }

    private String lastAudit(String action, String peerId) {
        return QuarkusTransaction.requiringNew().call(() -> AuditLog.<AuditLog>list("action", action).stream()
                .filter(a -> a.target != null && a.target.contains(peerId))
                .map(a -> a.metaJson).reduce((x, y) -> y).orElse(""));
    }
}
