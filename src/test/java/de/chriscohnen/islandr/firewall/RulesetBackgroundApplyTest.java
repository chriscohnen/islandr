package de.chriscohnen.islandr.firewall;

import de.chriscohnen.islandr.acl.Role;
import de.chriscohnen.islandr.acl.RoleNetworkGrant;
import de.chriscohnen.islandr.acl.Site;
import de.chriscohnen.islandr.audit.AuditLog;
import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.peer.Peer;
import de.chriscohnen.islandr.user.User;
import io.quarkus.arc.ClientProxy;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-0037: a change is saved first and reaches the firewall right after its commit, on one
 * background thread. The rest of the suite runs with {@code islandr.firewall.wait-after-commit}
 * set, so that it can look at the ruleset straight away; here that wait is switched off and
 * the test sees what an admin sees.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class RulesetBackgroundApplyTest {

    private static final Duration PATIENCE = Duration.ofSeconds(10);

    @Inject RulesetService rulesets;
    @Inject NftablesAdapter adapter;

    private final String tag = UUID.randomUUID().toString().substring(0, 8);
    private String userId;
    private String roleId;
    private Duration configuredWait;

    private RulesetService service() {
        return ClientProxy.unwrap(rulesets);
    }

    private MockNftablesAdapter nft() {
        return (MockNftablesAdapter) ClientProxy.unwrap(adapter);
    }

    @BeforeEach
    void seed() {
        rulesets.awaitIdle(PATIENCE);
        QuarkusTransaction.requiringNew().run(() -> {
            User u = User.createNew("Background " + tag, "background-" + tag + "@example.test");
            u.persist();
            byte[] key = new byte[32];
            new java.security.SecureRandom().nextBytes(key);
            Peer.createNew(u.id, "bg-" + tag, java.util.Base64.getEncoder().encodeToString(key), "10.10.77.5").persist();
            Role r = Role.createNew("Background " + tag, null);
            r.persist();
            userId = u.id;
            roleId = r.id;
        });
        given().contentType("application/json").body(Map.of("userIds", List.of(userId)))
                .when().put("/api/v1/roles/" + roleId + "/users").then().statusCode(204);
        nft().resetForTests();
        configuredWait = service().waitAfterCommit;
        service().waitAfterCommit = Duration.ZERO;
    }

    @AfterEach
    void cleanup() {
        if (nft().gate != null) nft().gate.countDown();
        rulesets.awaitIdle(PATIENCE);
        nft().resetForTests();
        service().waitAfterCommit = configuredWait;
        QuarkusTransaction.requiringNew().run(() -> {
            RoleNetworkGrant.delete("roleId", roleId);
            Site.delete("name like ?1", "BG-" + tag + "%");
            Role.deleteById(roleId);
            Peer.delete("userId", userId);
            User.deleteById(userId);
        });
        rulesets.recomputeAndApply("test:cleanup");
    }

    private String site(int n) {
        return QuarkusTransaction.requiringNew().call(() -> {
            Site s = Site.createNew("BG-" + tag + "-" + n, range(n), null);
            s.persist();
            return s.id;
        });
    }

    private static String range(int n) {
        return "10.19" + n + ".0.0/16";
    }

    private void grantThroughTheApi(String siteId) {
        given().contentType("application/json").body(Map.of("roleId", roleId, "siteId", siteId))
                .when().post("/api/v1/acl/network-grants").then().statusCode(201);
    }

    private boolean applying() {
        return given().when().get("/api/v1/firewall").then().statusCode(200).extract().path("applying");
    }

    private FirewallState state() {
        return QuarkusTransaction.requiringNew().call(() -> FirewallState.<FirewallState>findById(FirewallState.SINGLETON_ID));
    }

    @Test
    void savingDoesNotWaitForTheFirewall() {
        String site = site(1);
        nft().gate = new CountDownLatch(1);

        grantThroughTheApi(site); // answers although nft has not

        assertThat(applying()).as("the interface can say that it is still being applied").isTrue();
        assertThat(nft().lastApplied).isNull();

        nft().gate.countDown();
        assertThat(rulesets.awaitIdle(PATIENCE)).isTrue();
        assertThat(applying()).isFalse();
        assertThat(nft().lastApplied).contains("ip daddr " + range(1));
    }

    @Test
    void changesMadeWhileNftRunsAreSavedAndAppliedInOneGo() {
        List<String> sites = List.of(site(1), site(2), site(3), site(4));
        nft().gate = new CountDownLatch(1);

        sites.forEach(this::grantThroughTheApi); // the database stays writable while nft runs

        nft().gate.countDown();
        assertThat(rulesets.awaitIdle(PATIENCE)).isTrue();
        assertThat(nft().applyCount).as("the first change, then the other three together").isEqualTo(2);
        assertThat(nft().lastApplied).contains(range(1), range(2), range(3), range(4));
    }

    @Test
    void aChangeReachesTheFirewallOnlyAfterItsCommit() {
        String site = site(1);

        QuarkusTransaction.requiringNew().run(() -> {
            RoleNetworkGrant.createNew(roleId, site).persist();
            RoleNetworkGrant.flush();
            rulesets.recomputeFromHook();
            assertThat(service().isApplying()).as("nothing starts before the commit").isFalse();
        });

        assertThat(rulesets.awaitIdle(PATIENCE)).isTrue();
        assertThat(nft().applyCount).isEqualTo(1);
        assertThat(nft().lastApplied).contains(range(1));
    }

    @Test
    void aChangeThatWasRolledBackAppliesNothing() {
        String site = site(1);

        QuarkusTransaction.begin();
        RoleNetworkGrant.createNew(roleId, site).persist();
        rulesets.recomputeFromHook();
        QuarkusTransaction.rollback();

        assertThat(rulesets.awaitIdle(PATIENCE)).isTrue();
        assertThat(nft().applyCount).isZero();
    }

    /** Nobody waits for the result any more, so an error nobody expected has to show and heal by itself. */
    @Test
    void anUnexpectedErrorIsShownAndTriedAgain() throws Exception {
        String site = site(1);
        service().retryDelay = Duration.ofMillis(300);
        nft().failNext = new IllegalStateException("disk on fire");
        try {
            grantThroughTheApi(site);
            assertThat(rulesets.awaitIdle(PATIENCE)).isTrue();
            FirewallState failed = state();
            assertThat(failed.lastStatus).isEqualTo(FirewallState.FAILED);
            assertThat(failed.stderrText).contains("disk on fire");

            long end = System.nanoTime() + PATIENCE.toNanos();
            while (nft().applyCount == 0 && System.nanoTime() < end) Thread.sleep(20);
            assertThat(rulesets.awaitIdle(PATIENCE)).isTrue();
            assertThat(nft().lastApplied).contains(range(1));
            assertThat(state().lastStatus).isEqualTo(FirewallState.OK);
        } finally {
            service().retryDelay = Duration.ofSeconds(30);
        }
    }

    @Test
    void resyncStillAnswersWithItsResult() {
        String site = site(1);
        QuarkusTransaction.requiringNew().run(() -> RoleNetworkGrant.createNew(roleId, site).persist());

        String text = given().when().post("/api/v1/firewall/resync").then().statusCode(200).extract().path("rulesetText");

        assertThat(text).contains(range(1));
    }
}
