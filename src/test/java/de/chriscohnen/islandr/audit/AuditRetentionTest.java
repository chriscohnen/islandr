package de.chriscohnen.islandr.audit;

import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.settings.SettingsService;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

/** audit-retention: the log shrinks only by the retention rule; no endpoint deletes entries. */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class AuditRetentionTest {

    private static final String MARK = "retention-test";

    @Inject AuditRetentionJob job;
    @Inject SettingsService settings;

    @AfterEach
    void cleanup() {
        QuarkusTransaction.requiringNew().run(() -> {
            settings.get().auditRetentionDays = 0;
            AuditLog.delete("actor like ?1", MARK + "%");
            AuditLog.delete("action", "audit.retention");
        });
    }

    private void entry(String actor, Instant at) {
        QuarkusTransaction.requiringNew().run(() -> {
            AuditLog a = AuditLog.of(actor, "test.event", null, null);
            a.createdAt = at;
            a.persist();
        });
    }

    private void retention(int days) {
        QuarkusTransaction.requiringNew().run(() -> settings.get().auditRetentionDays = days);
    }

    private long count(String actor) {
        return QuarkusTransaction.requiringNew().call(() -> AuditLog.count("actor", actor));
    }

    @Test
    void thereIsNoDeleteEndpoint() {
        given().queryParam("before", "2026-01-01T00:00:00Z")
                .when().delete("/api/v1/audit")
                .then().statusCode(405);
    }

    @Test
    void zeroKeepsEverything() {
        entry(MARK + "-old", Instant.now().minus(4000, ChronoUnit.DAYS));
        retention(0);
        assertThat(QuarkusTransaction.requiringNew().call(() -> job.prune(Instant.now()))).isZero();
        assertThat(count(MARK + "-old")).isEqualTo(1);
    }

    @Test
    void entriesPastTheWindowGo_theRestStay_andTheRemovalIsLogged() {
        entry(MARK + "-old", Instant.now().minus(100, ChronoUnit.DAYS));
        entry(MARK + "-new", Instant.now().minus(5, ChronoUnit.DAYS));
        retention(30);

        long deleted = QuarkusTransaction.requiringNew().call(() -> job.prune(Instant.now()));

        assertThat(deleted).isGreaterThanOrEqualTo(1);
        assertThat(count(MARK + "-old")).isZero();
        assertThat(count(MARK + "-new")).isEqualTo(1);
        assertThat(QuarkusTransaction.requiringNew().call(() -> AuditLog.count("action", "audit.retention")))
                .isEqualTo(1);
    }

    @Test
    void savingAWindowThatRemovesEntries_asksFirst_thenRemovesAtOnce() {
        entry(MARK + "-old", Instant.now().minus(100, ChronoUnit.DAYS));

        given().contentType("application/json").body("{\"days\":30}")
                .when().put("/api/v1/settings/audit-retention")
                .then().statusCode(409)
                .body("wouldDelete", org.hamcrest.Matchers.greaterThanOrEqualTo(1));
        assertThat(count(MARK + "-old")).isEqualTo(1);

        given().contentType("application/json").body("{\"days\":30,\"confirm\":true}")
                .when().put("/api/v1/settings/audit-retention")
                .then().statusCode(200)
                .body("auditRetentionDays", equalTo(30));
        assertThat(count(MARK + "-old")).isZero();
    }

    @Test
    void settingRefusesWindowsBelowThirtyDays_andAcceptsZeroAndMore() {
        given().contentType("application/json").body("{\"days\":7}")
                .when().put("/api/v1/settings/audit-retention").then().statusCode(400);
        given().contentType("application/json").body("{\"days\":90}")
                .when().put("/api/v1/settings/audit-retention").then().statusCode(200)
                .body("auditRetentionDays", equalTo(90));
        given().contentType("application/json").body("{\"days\":0}")
                .when().put("/api/v1/settings/audit-retention").then().statusCode(200)
                .body("auditRetentionDays", equalTo(0));
    }
}
