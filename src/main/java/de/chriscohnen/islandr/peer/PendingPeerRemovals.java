package de.chriscohnen.islandr.peer;

import de.chriscohnen.islandr.settings.SettingsService;
import de.chriscohnen.islandr.wg.WgAdapter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.List;

/**
 * peer-kernel-drift: remembers keys Islandr could not take off the WireGuard
 * interface and keeps trying until it can.
 *
 * <p>A peer deleted while the proxy was down, or whose removal failed, would
 * otherwise stay in the kernel for good: the database row is gone, so nothing
 * ever asks for its removal again. The list holds only keys Islandr itself set
 * earlier, so a peer someone added to the interface by hand stays untouched
 * (ADR-0030); {@code wg.unmanaged_peer} keeps reporting those.
 */
@ApplicationScoped
public class PendingPeerRemovals {

    private static final Logger LOG = Logger.getLogger(PendingPeerRemovals.class);

    @Inject WgAdapter wg;
    @Inject SettingsService settings;

    @ConfigProperty(name = "islandr.wg.interface") String wgInterface;

    /** Remembers {@code publicKey}; a key already on the list stays as it is. */
    @Transactional
    public void record(String publicKey) {
        if (publicKey == null || publicKey.isBlank()) return;
        if (PendingPeerRemoval.findById(publicKey) != null) return;
        PendingPeerRemoval p = new PendingPeerRemoval();
        p.publicKey = publicKey;
        p.createdAt = Instant.now();
        p.persist();
    }

    /**
     * Tries every remembered removal. An entry goes once the interface no
     * longer has the key; a key an enabled peer holds again is dropped from the
     * list without touching the interface. Paused firewall writes (dry run)
     * leave everything as it is. Never throws.
     *
     * @return how many entries are still open
     */
    @Transactional
    public long retryAll() {
        List<PendingPeerRemoval> open = PendingPeerRemoval.listAll();
        if (open.isEmpty()) return 0;
        if (settings.get().firewallDryRun) return open.size();
        for (PendingPeerRemoval p : open) {
            if (Peer.count("publicKey = ?1 and enabled = true", p.publicKey) > 0) {
                p.delete();
                continue;
            }
            try {
                wg.removePeer(wgInterface, p.publicKey);
                p.delete();
            } catch (RuntimeException e) {
                // proxy down or wg refused: stays on the list, next run tries again
                LOG.debugf("pending removal of a device key still open: %s", e.getMessage());
                if (e instanceof de.chriscohnen.islandr.proxy.ProxyUnavailableException) break;
            }
        }
        return PendingPeerRemoval.count();
    }
}
