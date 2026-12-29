package de.chriscohnen.islandr.proxy;

import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.firewall.FirewallState;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Instant;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;

/**
 * Tests for {@code GET /api/v1/enforcement/status} (design §7): exposes the
 * enforcement state, timestamps, last error, and the runtime diagnostic
 * (container / socket mode) that the Admin Console banner reads.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class EnforcementResourceTest {

    @Inject EnforcementStatus enforcement;

    @BeforeEach
    void reset() {
        enforcement.markActive();
    }

    @Test
    void status_whenActive_reports200AndActiveWithRuntime() {
        given().when().get("/api/v1/enforcement/status")
                .then().statusCode(200)
                .body("status", equalTo("active"))
                .body("lastError", is(org.hamcrest.Matchers.nullValue()))
                // In the test JVM we are neither in a container nor in socket mode.
                .body("runtime.container", equalTo(false))
                .body("runtime.socketMode", equalTo(false));
    }

    @Test
    void status_whenUnavailable_reportsUnavailableWithError() {
        enforcement.markUnavailable("proxy socket absent");

        given().when().get("/api/v1/enforcement/status")
                .then().statusCode(200)
                .body("status", equalTo("unavailable"))
                .body("lastError", equalTo("proxy socket absent"));
    }

    @Test
    void status_saysWhetherTheFirewallTookTheLastChanges() {
        Instant applied = Instant.parse("2026-12-29T08:00:00Z");
        firewallState("failed", applied);
        try {
            given().when().get("/api/v1/enforcement/status")
                    .then().statusCode(200)
                    .body("firewall.failed", equalTo(true))
                    .body("firewall.lastOkAt", equalTo("2026-12-29T08:00:00Z"));
        } finally {
            firewallState("ok", applied);
        }
        given().when().get("/api/v1/enforcement/status")
                .then().body("firewall.failed", equalTo(false));
    }

    private static void firewallState(String status, Instant lastOkAt) {
        QuarkusTransaction.requiringNew().run(() -> {
            FirewallState s = FirewallState.get();
            s.lastStatus = status;
            s.lastOkAt = lastOkAt;
        });
    }
}
