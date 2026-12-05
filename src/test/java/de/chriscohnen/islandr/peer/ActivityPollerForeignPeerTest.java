package de.chriscohnen.islandr.peer;

import de.chriscohnen.islandr.audit.AuditLog;
import de.chriscohnen.islandr.wg.MockWgAdapter;
import de.chriscohnen.islandr.wg.WgAdapter;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * wg-drift-alert: a peer on the interface that Islandr has no record of is reported to the
 * admin — once, not on every poll — and comes back as news if it leaves and returns.
 */
@QuarkusTest
class ActivityPollerForeignPeerTest {

    @Inject ActivityPoller poller;
    @Inject WgAdapter wg;

    private String foreignKey;

    @BeforeEach
    void setup() {
        mock().reset();
        foreignKey = Base64.getEncoder().encodeToString(UUID.randomUUID().toString().replace("-", "").substring(0, 32).getBytes());
    }

    @AfterEach
    void teardown() {
        mock().reset();
    }

    private MockWgAdapter mock() {
        return (MockWgAdapter) io.quarkus.arc.ClientProxy.unwrap(wg);
    }

    private long reports() {
        return QuarkusTransaction.requiringNew().call(() ->
                AuditLog.count("action = ?1 and target like ?2", "wg.unmanaged_peer", "%" + foreignKey));
    }

    @Test
    void aForeignPeer_isReportedOnce() {
        wg.setPeer("wg0", foreignKey, "10.99.9.9/32", null);

        poller.tick();
        poller.tick();
        poller.tick();

        assertThat(reports()).isEqualTo(1);
    }

    @Test
    void aForeignPeerThatLeavesAndReturns_isReportedAgain() {
        wg.setPeer("wg0", foreignKey, "10.99.9.9/32", null);
        poller.tick();
        wg.removePeer("wg0", foreignKey);
        poller.tick();
        wg.setPeer("wg0", foreignKey, "10.99.9.9/32", null);
        poller.tick();

        assertThat(reports()).isEqualTo(2);
    }

    @Test
    void nothingIsReported_whenNoForeignPeerIsOnTheInterface() {
        poller.tick();

        assertThat(reports()).isZero();
    }
}
