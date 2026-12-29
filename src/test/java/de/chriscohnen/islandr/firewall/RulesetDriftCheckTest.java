package de.chriscohnen.islandr.firewall;

import de.chriscohnen.islandr.audit.AuditLog;
import de.chriscohnen.islandr.audit.AuditService;
import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.identity.FakeHttpFetcher;
import de.chriscohnen.islandr.settings.Settings;
import de.chriscohnen.islandr.webhook.WebhookDto;
import de.chriscohnen.islandr.webhook.WebhookEventType;
import de.chriscohnen.islandr.webhook.WebhookService;
import de.chriscohnen.islandr.webhook.WebhookTestCleanup;
import io.quarkus.arc.ClientProxy;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.function.BooleanSupplier;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * ruleset-drift-alert: somebody changes Islandr's table behind its back. The files under
 * {@code nft/} are what nftables 1.0.9 really prints after applying one ruleset, applying it
 * again, adding a rule by hand, changing the policy, and {@code nft flush ruleset}.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class RulesetDriftCheckTest {

    @Inject RulesetService rulesets;
    @Inject NftablesAdapter adapter;
    @Inject WebhookService webhooks;
    @Inject AuditService audit;
    @Inject FakeHttpFetcher http;

    private String url;
    private boolean configuredDryRun;
    private long auditBefore;

    private MockNftablesAdapter nft() {
        return (MockNftablesAdapter) ClientProxy.unwrap(adapter);
    }

    private static String kernel(String file) {
        try (InputStream in = RulesetDriftCheckTest.class.getResourceAsStream("/nft/" + file + ".json")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean pause(boolean on) {
        return QuarkusTransaction.requiringNew().call(() -> {
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            boolean before = s.firewallDryRun;
            s.firewallDryRun = on;
            return before;
        });
    }

    @BeforeEach
    void setUp() {
        WebhookTestCleanup.deleteAllWebhooks();
        http.reset();
        nft().resetForTests();
        configuredDryRun = pause(false);
        nft().rulesetJson = kernel("applied");
        rulesets.recomputeAndApply("test");
        auditBefore = auditRows();
    }

    @AfterEach
    void tearDown() {
        if (nft().gate != null) nft().gate.countDown();
        rulesets.awaitIdle(Duration.ofSeconds(10));
        nft().resetForTests();
        pause(configuredDryRun);
        rulesets.recomputeAndApply("test:cleanup");
        WebhookTestCleanup.deleteAllWebhooks();
    }

    private static long auditRows() {
        return QuarkusTransaction.requiringNew().call(() -> AuditLog.count("action", "firewall.drift"));
    }

    private long reports() {
        return auditRows() - auditBefore;
    }

    private void subscribe() {
        url = "https://hook.example.com/drift-" + System.nanoTime();
        QuarkusTransaction.requiringNew().run(() -> webhooks.create(new WebhookDto.CreateRequest(url, null,
                List.of(WebhookEventType.FIREWALL_DRIFT), null, null, null, null), "admin"));
        http.postBodyStub(url, 200, "ok", null);
    }

    private List<String> deliveries() {
        return http.calls.stream().filter(c -> c.url().equals(url)).map(FakeHttpFetcher.Call::rawBodyText).toList();
    }

    private static void waitUntil(BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline && !condition.getAsBoolean()) {
            try { Thread.sleep(20); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        }
    }

    /** What the minute timer does, and waits for it. */
    private void aMinutePasses() {
        rulesets.checkDrift().join();
    }

    private JsonPath shown() {
        return given().when().get("/api/v1/firewall").then().statusCode(200).extract().jsonPath();
    }

    @Test
    void nobodyTouchedIt_nothingIsReported() {
        aMinutePasses();
        nft().rulesetJson = kernel("reapplied"); // the same rules under new handles
        aMinutePasses();

        assertThat(reports()).isZero();
        assertThat(shown().getString("drift.state")).isEqualTo("unchanged");
        assertThat(shown().getString("drift.checkedAt")).isNotNull();
    }

    @Test
    void aRuleAddedByHand_isReportedOnce_withAuditAndWebhook() {
        subscribe();
        nft().rulesetJson = kernel("rule-added");
        aMinutePasses();
        aMinutePasses();
        waitUntil(() -> !deliveries().isEmpty());

        assertThat(reports()).isEqualTo(1);
        assertThat(deliveries()).hasSize(1).first().asString()
                .contains("\"firewall.drift\"").contains("\"rulesAdded\":1").contains("\"rulesMissing\":0");
        assertThat(shown().getString("drift.state")).isEqualTo("changed");
        assertThat(shown().getInt("drift.rulesAdded")).isEqualTo(1);
        assertThat(nft().applyCount).as("reported, never corrected").isEqualTo(1);
    }

    @Test
    void aReorderedRule_isAChange() {
        nft().rulesetJson = swapFirstTwoRules(kernel("applied"));
        aMinutePasses();
        assertThat(reports()).as("the first match wins, so the order decides").isEqualTo(1);
    }

    private static String swapFirstTwoRules(String json) {
        int first = json.indexOf("{\"rule\"");
        int second = json.indexOf("{\"rule\"", first + 1);
        int third = json.indexOf("{\"rule\"", second + 1);
        String a = json.substring(first, second);
        String b = json.substring(second, third);
        return json.substring(0, first) + b + a + json.substring(third);
    }

    @Test
    void theWholeTableGone_saysSo() {
        nft().rulesetJson = kernel("flushed");
        aMinutePasses();

        assertThat(reports()).isEqualTo(1);
        assertThat(shown().getBoolean("drift.tableMissing")).isTrue();
    }

    @Test
    void aChangedPolicy_isAChangeToo_althoughEveryRuleIsThere() {
        nft().rulesetJson = kernel("policy-changed");
        aMinutePasses();

        assertThat(reports()).isEqualTo(1);
        assertThat(shown().getString("drift.state")).isEqualTo("changed");
        assertThat(shown().getInt("drift.rulesAdded") + shown().getInt("drift.rulesMissing")).isZero();
    }

    @Test
    void aDifferentChange_isNewsAgain_andSoIsOneThatComesBack() {
        nft().rulesetJson = kernel("rule-added");
        aMinutePasses();
        nft().rulesetJson = kernel("flushed");
        aMinutePasses();
        assertThat(reports()).isEqualTo(2);

        nft().rulesetJson = kernel("applied"); // undone by hand
        aMinutePasses();
        assertThat(shown().getString("drift.state")).isEqualTo("unchanged");
        nft().rulesetJson = kernel("flushed");
        aMinutePasses();
        assertThat(reports()).isEqualTo(3);
    }

    @Test
    void applyingAgain_isTheNewReference() {
        nft().rulesetJson = kernel("rule-added");
        aMinutePasses();

        given().when().post("/api/v1/firewall/resync").then().statusCode(200);

        aMinutePasses();
        assertThat(reports()).isEqualTo(1);
        assertThat(shown().getString("drift.state")).isEqualTo("unchanged");
    }

    /** An apply removes every rule but leaves chains and sets that Islandr did not create. */
    @Test
    void aForeignChain_isNamed_andApplyingAgainDoesNotHideIt() {
        nft().rulesetJson = kernel("foreign-chain");
        aMinutePasses();
        assertThat(reports()).isEqualTo(1);
        assertThat(shown().getList("drift.foreign")).containsExactly("set names", "chain byhand");
        assertThat(shown().getInt("drift.rulesAdded")).as("the rule inside it").isEqualTo(1);

        nft().rulesetJson = kernel("foreign-chain-applied");
        rulesets.recomputeAndApply("test");
        assertThat(shown().getString("drift.state")).isEqualTo("changed");
        assertThat(shown().getList("drift.foreign")).containsExactly("set names", "chain byhand");
        long afterApply = reports();

        rulesets.recomputeAndApply("test"); // the next grant change is no news about the chain
        aMinutePasses();
        assertThat(reports()).isEqualTo(afterApply);

        nft().rulesetJson = kernel("applied"); // deleted on the hub
        aMinutePasses();
        assertThat(shown().getString("drift.state")).isEqualTo("unchanged");
    }

    @Test
    void withoutTheRightToRead_itSaysUnchecked_andReportsNothing() {
        nft().rulesetJson = null;
        aMinutePasses();
        assertThat(shown().getString("drift.state")).isEqualTo("unchecked");

        nft().forceUnavailable = true; // the proxy is down
        aMinutePasses();
        assertThat(shown().getString("drift.state")).isEqualTo("unchecked");
        assertThat(reports()).isZero();
    }

    @Test
    void whileFirewallWritesArePaused_handWorkIsExpected() {
        pause(true);
        nft().rulesetJson = kernel("rule-added");
        aMinutePasses();
        assertThat(shown().getString("drift.state")).isEqualTo("paused");
        assertThat(reports()).isZero();

        pause(false); // and what is left of it afterwards counts
        aMinutePasses();
        assertThat(reports()).isEqualTo(1);
    }

    @Test
    void anNftablesUpdate_isNotAChange() {
        // Another version may print the same rules differently.
        nft().rulesetJson = kernel("applied").replace("\"1.0.9\"", "\"1.1.6\"").replace("\"syn\"", "[\"syn\"]");
        aMinutePasses();
        assertThat(reports()).isZero();

        nft().rulesetJson = kernel("flushed").replace("\"1.0.9\"", "\"1.1.6\"");
        aMinutePasses();
        assertThat(reports()).as("and the check goes on from there").isEqualTo(1);
    }

    /** The report needs the database; the ruleset is in the kernel by then. */
    @Test
    void aReportThatFails_doesNotTurnAGoodApplyIntoAFailedOne() {
        nft().rulesetJson = kernel("foreign-chain-applied");
        AuditService real = ClientProxy.unwrap(audit);
        QuarkusMock.installMockForInstance(new AuditService() {
            @Override
            public void logEvent(String actor, String action, String target, java.util.Map<String, Object> details) {
                if ("firewall.drift".equals(action)) throw new IllegalStateException("database is locked");
                real.logEvent(actor, action, target, details);
            }
        }, audit);

        FirewallState state = rulesets.recomputeAndApply("test");
        assertThat(state.lastStatus).isEqualTo(FirewallState.OK);

        QuarkusMock.installMockForInstance(real, audit);
        aMinutePasses();
        assertThat(reports()).as("said a minute later instead").isEqualTo(1);
    }

    @Test
    void itNeverLooksWhileAnApplyIsRunning() {
        // Between nft and the new reference, Islandr's own change would look like somebody else's.
        nft().gate = new CountDownLatch(1);
        int before = nft().listCount;
        var apply = java.util.concurrent.CompletableFuture.runAsync(() -> rulesets.recomputeAndApply("test"));
        waitUntil(rulesets::isApplying);

        var check = rulesets.checkDrift();
        try { Thread.sleep(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        assertThat(nft().listCount).isEqualTo(before);

        nft().gate.countDown();
        apply.join();
        check.join();
        assertThat(nft().listCount).isEqualTo(before + 2);
    }
}
