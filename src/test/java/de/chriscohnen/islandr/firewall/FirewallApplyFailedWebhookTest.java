package de.chriscohnen.islandr.firewall;

import de.chriscohnen.islandr.audit.AuditLog;
import de.chriscohnen.islandr.identity.FakeHttpFetcher;
import de.chriscohnen.islandr.webhook.Webhook;
import de.chriscohnen.islandr.webhook.WebhookDto;
import de.chriscohnen.islandr.webhook.WebhookEventType;
import de.chriscohnen.islandr.webhook.WebhookService;
import de.chriscohnen.islandr.webhook.WebhookTestCleanup;
import io.quarkus.arc.ClientProxy;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * monitoring-status-endpoint (#71): one webhook per failure streak, not one per change.
 * While the streak lasts the old ruleset stays active (R-202), so Islandr tries again and
 * repeats the message at a fixed interval.
 */
@QuarkusTest
class FirewallApplyFailedWebhookTest {

    @Inject RulesetService rulesets;
    @Inject NftablesAdapter nftAdapter;
    @Inject WebhookService webhooks;
    @Inject FakeHttpFetcher http;

    private String url;
    private Duration configuredReminder;

    private RulesetService service() {
        return ClientProxy.unwrap(rulesets);
    }

    private MockNftablesAdapter nft() {
        return (MockNftablesAdapter) ClientProxy.unwrap(nftAdapter);
    }

    @BeforeEach
    void setUp() {
        configuredReminder = service().failureReminder;
        WebhookTestCleanup.deleteAllWebhooks();
        QuarkusTransaction.requiringNew().run(this::seed);
    }

    private void seed() {
        http.reset();
        nft().resetForTests();
        FirewallState s = FirewallState.get();
        s.lastStatus = FirewallState.OK;
        url = "https://hook.example.com/fw-" + System.nanoTime();
        webhooks.create(new WebhookDto.CreateRequest(url, null,
                List.of(WebhookEventType.FIREWALL_APPLY_FAILED), null, null, null, null), "admin");
        http.postBodyStub(url, 200, "ok", null);
    }

    @AfterEach
    void tearDown() {
        service().failureReminder = configuredReminder;
        nft().resetForTests();
        rulesets.recomputeAndApply("test:cleanup"); // ends the streak, and with it the reminder
        WebhookTestCleanup.deleteAllWebhooks();
    }

    private long deliveries() {
        return http.calls.stream().filter(c -> c.url().equals(url)).count();
    }

    private static void waitUntil(BooleanSupplier condition, long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline && !condition.getAsBoolean()) {
            try { Thread.sleep(50); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        }
    }

    @Test
    void failingApply_firesOnce_perStreak_andAgainAfterARecovery() throws Exception {
        nft().forceFailure = "syntax error";
        rulesets.recomputeAndApply("test");
        waitUntil(() -> deliveries() >= 1, 2000);
        rulesets.recomputeAndApply("test");   // still failing: same streak
        Thread.sleep(300);
        assertThat(deliveries()).isEqualTo(1);

        nft().forceFailure = null;
        rulesets.recomputeAndApply("test");   // recovered
        nft().forceFailure = "syntax error again";
        rulesets.recomputeAndApply("test");   // a new streak
        waitUntil(() -> deliveries() >= 2, 2000);
        assertThat(deliveries()).isEqualTo(2);
    }

    private List<String> bodies() {
        return http.calls.stream().filter(c -> c.url().equals(url)).map(FakeHttpFetcher.Call::rawBodyText).toList();
    }

    private static long failureRows() {
        return QuarkusTransaction.requiringNew().call(() -> AuditLog.count("action", "firewall.apply_failed"));
    }

    private static String status() {
        return QuarkusTransaction.requiringNew().call(() -> FirewallState.get().lastStatus);
    }

    @Test
    void whileItKeepsFailing_theMessageIsRepeated_andSaysSo() {
        service().failureReminder = Duration.ofMillis(200);
        long rowsBefore = failureRows();
        nft().forceFailure = "syntax error";
        rulesets.recomputeAndApply("test");

        waitUntil(() -> deliveries() >= 3, 5000);

        assertThat(deliveries()).isGreaterThanOrEqualTo(3);
        assertThat(bodies().stream().filter(b -> !b.contains("stillFailing")).count())
                .as("only the first message announces a new failure").isEqualTo(1);
        assertThat(failureRows() - rowsBefore)
                .as("the same error again is no news for the audit log").isEqualTo(1);
    }

    @Test
    void theReminderTriesAgainFirst_soAFixedCauseHealsQuietly() throws Exception {
        service().failureReminder = Duration.ofMillis(400);
        nft().forceFailure = "sudo: a password is required";
        rulesets.recomputeAndApply("test");
        waitUntil(() -> deliveries() >= 1, 2000);

        nft().forceFailure = null; // fixed on the hub; nobody changes anything in Islandr

        waitUntil(() -> FirewallState.OK.equals(status()), 3000);
        assertThat(status()).isEqualTo(FirewallState.OK);
        Thread.sleep(600);
        assertThat(deliveries()).as("no reminder about something that works again").isEqualTo(1);
    }

    @Test
    void aRecoveryEndsTheReminder_soTheNextFailureStartsItsOwnInterval() throws Exception {
        service().failureReminder = Duration.ofMillis(1200);
        nft().forceFailure = "syntax error";
        rulesets.recomputeAndApply("test");
        Thread.sleep(700);
        nft().forceFailure = null;
        rulesets.recomputeAndApply("test");
        nft().forceFailure = "another one";
        rulesets.recomputeAndApply("test");
        waitUntil(() -> deliveries() >= 2, 1000);

        Thread.sleep(700); // past the first interval, inside the second
        assertThat(bodies()).noneMatch(b -> b.contains("stillFailing"));
    }
}
