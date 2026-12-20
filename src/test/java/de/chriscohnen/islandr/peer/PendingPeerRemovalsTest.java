package de.chriscohnen.islandr.peer;

import de.chriscohnen.islandr.user.User;
import de.chriscohnen.islandr.wg.MockWgAdapter;
import de.chriscohnen.islandr.wg.WgAdapter;
import de.chriscohnen.islandr.settings.SettingsService;
import io.quarkus.arc.ClientProxy;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** peer-kernel-drift: a key Islandr owes the interface a removal for is retried; foreign keys are never touched. */
@QuarkusTest
class PendingPeerRemovalsTest {

    private static final String IFACE = "wg0";

    @Inject PeerService peers;
    @Inject PendingPeerRemovals pending;
    @Inject WgAdapter wgAdapter;
    @Inject SettingsService settings;

    private boolean savedDryRun;

    private MockWgAdapter wg() {
        return (MockWgAdapter) ClientProxy.unwrap(wgAdapter);
    }

    @BeforeEach
    void writesOn() {
        savedDryRun = QuarkusTransaction.requiringNew().call(() -> {
            boolean old = settings.get().firewallDryRun;
            settings.get().firewallDryRun = false;
            return old;
        });
        QuarkusTransaction.requiringNew().run(() -> PendingPeerRemoval.deleteAll());
    }

    @AfterEach
    void cleanup() {
        wg().forceUnavailable = false;
        QuarkusTransaction.requiringNew().run(() -> {
            settings.get().firewallDryRun = savedDryRun;
            PendingPeerRemoval.deleteAll();
            Peer.delete("name like ?1", "pend-%");
            User.delete("email like ?1", "pend-%@example.test");
        });
    }

    private static String key() {
        return UUID.randomUUID().toString().replace("-", "") + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
    }

    private Peer peer(String publicKey, String ip) {
        return QuarkusTransaction.requiringNew().call(() -> {
            User u = User.createNew("Pend", "pend-" + UUID.randomUUID() + "@example.test");
            u.persist();
            Peer p = Peer.createNew(u.id, "pend-" + UUID.randomUUID(), publicKey, ip);
            p.persist();
            return p;
        });
    }

    private long open() {
        return QuarkusTransaction.requiringNew().call(() -> PendingPeerRemoval.count());
    }

    private boolean onInterface(String publicKey) {
        return wg().showPeers(IFACE).stream().anyMatch(s -> s.publicKey().equals(publicKey));
    }

    @Test
    void deleteWhileTheProxyIsDown_isRememberedAndRetriedLater() {
        String k = key();
        Peer p = peer(k, "10.99.7.2");
        wg().setPeer(IFACE, k, "10.99.7.2/32", null);

        wg().forceUnavailable = true;
        QuarkusTransaction.requiringNew().run(() -> peers.delete(p.id));
        assertThat(open()).isEqualTo(1);

        wg().forceUnavailable = false;
        assertThat(onInterface(k)).isTrue();
        QuarkusTransaction.requiringNew().run(() -> pending.retryAll());

        assertThat(onInterface(k)).isFalse();
        assertThat(open()).isZero();
    }

    @Test
    void whileTheProxyStaysDown_theEntryStays() {
        String k = key();
        QuarkusTransaction.requiringNew().run(() -> pending.record(k));

        wg().forceUnavailable = true;
        QuarkusTransaction.requiringNew().run(() -> pending.retryAll());

        assertThat(open()).isEqualTo(1);
    }

    @Test
    void aKeyAnEnabledPeerHoldsAgain_isDroppedFromTheListAndStaysOnTheInterface() {
        String k = key();
        peer(k, "10.99.7.3");
        wg().setPeer(IFACE, k, "10.99.7.3/32", null);
        QuarkusTransaction.requiringNew().run(() -> pending.record(k));

        QuarkusTransaction.requiringNew().run(() -> pending.retryAll());

        assertThat(open()).isZero();
        assertThat(onInterface(k)).isTrue();
    }

    @Test
    void aForeignPeerOnTheInterface_isNeverTouched() {
        String foreign = key();
        wg().setPeer(IFACE, foreign, "10.99.7.9/32", null);
        QuarkusTransaction.requiringNew().run(() -> pending.retryAll());
        assertThat(onInterface(foreign)).isTrue();
        wg().removePeer(IFACE, foreign);
    }
}
