package de.chriscohnen.islandr.persistence;

import de.chriscohnen.islandr.audit.AuditLog;
import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.dns.DnsQueryHandler;
import de.chriscohnen.islandr.firewall.FirewallState;
import de.chriscohnen.islandr.firewall.RulesetService;
import io.quarkus.arc.ClientProxy;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Production keeps the database in a file; the rest of the suite uses a shared in-memory one and
 * waits for the firewall after each change. Both hide what happens on a real hub when the next
 * change arrives while the firewall worker is still writing down the last one: SQLite refuses a
 * transaction that has read and now wants to write, at once and without waiting.
 */
@QuarkusTest
@TestProfile(QuickChangesOnAFileDatabaseTest.FileDatabase.class)
@ExtendWith(AdminSessionExtension.class)
class QuickChangesOnAFileDatabaseTest {

    public static class FileDatabase implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            try {
                Path dir = Files.createTempDirectory("islandr-file-db");
                return Map.of("quarkus.datasource.jdbc.url", "jdbc:sqlite:" + dir.resolve("islandr.db"),
                        "islandr.firewall.wait-after-commit", "0s");
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    @Inject RulesetService rulesets;
    @Inject TransactionQueue queue;
    @Inject DnsQueryHandler dns;

    private TransactionQueue queue() {
        return ClientProxy.unwrap(queue);
    }

    private final String tag = UUID.randomUUID().toString().substring(0, 8);

    @Test
    void changesInARow_areAllSaved_andTheFirewallFollows() {
        String siteId = given().contentType("application/json")
                .body(Map.of("name", "quick-" + tag, "cidr", "10.77.0.0/16"))
                .when().post("/api/v1/sites").then().statusCode(201).extract().path("id");
        String roleId = given().contentType("application/json").body(Map.of("name", "quick-" + tag))
                .when().post("/api/v1/roles").then().statusCode(201).extract().path("id");

        List<Integer> refused = new ArrayList<>();
        for (int i = 1; i <= 60; i++) {
            var created = given().contentType("application/json")
                    .body(Map.of("name", "r-" + i, "ip", "10.77.0." + i))
                    .when().post("/api/v1/sites/" + siteId + "/resources");
            if (created.statusCode() != 201) {
                refused.add(created.statusCode());
                continue;
            }
            int granted = given().contentType("application/json")
                    .body(Map.of("grants", List.of(Map.of("roleId", roleId, "resourceId", created.path("id"),
                            "allPorts", true, "portIds", List.of()))))
                    .when().put("/api/v1/acl/matrix").statusCode();
            if (granted != 200) refused.add(granted);
        }

        assertThat(refused).isEmpty();
        assertThat(rulesets.awaitIdle(Duration.ofSeconds(10))).isTrue();
        FirewallState state = QuarkusTransaction.requiringNew().call(FirewallState::get);
        assertThat(state.lastStatus).isEqualTo("ok");
        long failures = QuarkusTransaction.requiringNew().call(() ->
                AuditLog.count("action = 'firewall.apply_failed'"));
        assertThat(failures).isZero();
    }

    @Test
    void changesAtTheSameMoment_areAllSaved() throws Exception {
        String siteId = given().contentType("application/json")
                .body(Map.of("name", "crowd-" + tag, "cidr", "10.78.0.0/16"))
                .when().post("/api/v1/sites").then().statusCode(201).extract().path("id");
        ExecutorService crowd = Executors.newFixedThreadPool(4);
        try {
            List<Future<Integer>> answers = new ArrayList<>();
            for (int i = 0; i < 80; i++) {
                String ip = "10.78." + i % 4 + "." + (i / 4 + 1);
                answers.add(crowd.submit(() -> given().contentType("application/json")
                        .body(Map.of("name", "r-" + ip, "ip", ip))
                        .when().post("/api/v1/sites/" + siteId + "/resources").statusCode()));
            }
            for (Future<Integer> answer : answers) assertThat(answer.get(30, TimeUnit.SECONDS)).isEqualTo(201);
        } finally {
            crowd.shutdownNow();
        }
    }

    @Test
    void aTransactionInsideAnother_doesNotWaitForItself() {
        String inner = QuarkusTransaction.requiringNew().call(() ->
                QuarkusTransaction.requiringNew().call(() -> FirewallState.get().lastStatus));
        assertThat(inner).isNotNull();
        assertThat(queue().turn.isLocked()).isFalse();
    }

    @Test
    void aRolledBackTransaction_letsTheNextOneIn() {
        try {
            QuarkusTransaction.requiringNew().run(() -> { throw new IllegalStateException("no"); });
        } catch (IllegalStateException expected) {
            // the point is what comes after it
        }
        assertThat(queue().turn.isLocked()).isFalse();
    }

    @Test
    void aTransactionThatNeverEnds_doesNotStopTheOthersForGood() throws Exception {
        Duration configured = queue().maxWait;
        queue().maxWait = Duration.ofMillis(200);
        CountDownLatch open = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            Future<?> stuck = other.submit(() -> QuarkusTransaction.requiringNew().run(() -> {
                open.countDown();
                try {
                    done.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(open.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(QuarkusTransaction.requiringNew().call(() -> FirewallState.get().lastStatus)).isNotNull();
            done.countDown();
            stuck.get(5, TimeUnit.SECONDS);
            assertThat(queue().turn.isLocked()).isFalse();
        } finally {
            done.countDown();
            queue().maxWait = configured;
            other.shutdownNow();
        }
    }

    /** The hub answers DNS for every device; an import that takes seconds must not silence it. */
    @Test
    void aDnsAnswer_doesNotWaitForAChangeInProgress() throws Exception {
        CountDownLatch open = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        ExecutorService others = Executors.newFixedThreadPool(2);
        try {
            others.submit(() -> QuarkusTransaction.requiringNew().run(() -> {
                open.countDown();
                try {
                    done.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(open.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(others.submit(() -> dns.resolve("nobody.example", "10.8.0.250")).get(3, TimeUnit.SECONDS))
                    .isNotNull();
        } finally {
            done.countDown();
            others.shutdownNow();
        }
    }

    @Test
    void lettingOthersIn_endsOnlyTheInnermostTurn() throws Exception {
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            QuarkusTransaction.requiringNew().run(() -> {
                QuarkusTransaction.requiringNew().run(() -> queue().letOthersIn());
                assertThat(queue().turn.isHeldByCurrentThread()).isTrue();
                queue().letOthersIn();
                assertThat(queue().turn.isLocked()).isFalse();
                try {
                    other.submit(() -> QuarkusTransaction.requiringNew().run(() -> { })).get(5, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            assertThat(queue().turn.isLocked()).isFalse();
        } finally {
            other.shutdownNow();
        }
    }
}
