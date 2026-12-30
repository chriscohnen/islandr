package de.chriscohnen.islandr.peer;

import de.chriscohnen.islandr.wg.WgAdapter;
import de.chriscohnen.islandr.webhook.WebhookDispatcher;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Periodically samples {@code wg show <iface> dump} and writes the per-peer
 * activity columns back to the DB. The dashboard topology uses
 * {@code peer.lastSeenAt} to decide whether a peer dot is rendered as
 * "live" (within the 5-minute window) or "idle".
 *
 * <p>Byte counters from {@code wg} reset to 0 on interface restart, so raw
 * values are never stored directly — only the clamped-to-non-negative delta
 * per tick, both onto {@link Peer#totalRxBytes}/{@code totalTxBytes} (all-time)
 * and onto the current day's {@link PeerDailyActivity} row (for the heatmap's
 * traffic-volume coloring mode).
 *
 * <p>Disabled by setting {@code islandr.activity.poll-enabled=false}; the
 * test profile turns it off so unit tests don't see the dashboard mutate
 * underneath them.
 */
@ApplicationScoped
public class ActivityPoller {

    private static final Logger LOG = Logger.getLogger(ActivityPoller.class);

    @ConfigProperty(name = "islandr.wg.interface") String wgInterface;

    @ConfigProperty(name = "islandr.activity.poll-enabled", defaultValue = "true")
    boolean pollEnabled;

    @ConfigProperty(name = "islandr.wg.drift-repush-enabled", defaultValue = "true")
    boolean driftRepushEnabled;

    @Inject TrafficWindowStats trafficWindow;
    @Inject WgAdapter wg;
    @Inject PeerService peerService;
    @Inject de.chriscohnen.islandr.firewall.WritePause pause;
    @Inject WebhookDispatcher webhooks;
    @Inject de.chriscohnen.islandr.audit.AuditService audit;

    /**
     * Runs every 30s. 30s + 5-minute live window means a real peer with a
     * 25s WireGuard keepalive will reliably show as live in the dashboard.
     *
     * <p>The disable flag is checked inline rather than via
     * {@link Scheduled#skipExecutionIf} because the latter requires Quarkus to
     * instantiate a separate {@link io.quarkus.scheduler.Scheduled.SkipPredicate}
     * bean, which trips up native-image when that bean is a nested class.
     */
    @Scheduled(every = "30s",
               delayed = "10s",
               identity = "islandr-activity-poller",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void sample() {
        if (!pollEnabled) return;
        try {
            tick();
        } catch (Exception ex) {
            // Never let a poll failure crash the scheduler thread — the next
            // tick should get another shot. Log at WARN so it surfaces in
            // journalctl without spamming.
            LOG.warnf("activity poll failed: %s", ex.getMessage());
        }
    }

    /**
     * One cycle: sample activity, then converge the interface. Split from
     * {@link #poll()} because the re-push must not run inside the sampling
     * transaction — a failure there marks that transaction rollback-only, and
     * catching the exception would then quietly discard the tick's activity
     * samples as well. Visible for tests, mirroring PeerScheduleJob's
     * scheduledTick/tick split.
     */
    void tick() {
        Set<String> live = poll();
        reportForeignPeers(live);
        reconcileDrift(live);
    }

    // Keyed by public key, in memory only: a restart reports every foreign peer once more, which
    // costs one line each and spares a table. A key that left the interface is forgotten, so it
    // is reported again if it comes back.
    private final Set<String> reportedForeign = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile Map<String, WgAdapter.PeerStatus> lastDump = Map.of();

    /**
     * wg-drift-alert: tells the admin about a peer on the interface that Islandr has no record
     * of, once per peer — in the audit log and as the {@code wg.unmanaged_peer} webhook. Admin
     * side only; nothing here reaches the portal. A null set means the interface did not answer.
     */
    @Transactional
    void reportForeignPeers(Set<String> live) {
        if (live == null) return;
        Set<String> known = new java.util.HashSet<>();
        for (Peer p : Peer.<Peer>listAll()) known.add(p.publicKey);
        Set<String> foreign = new java.util.HashSet<>(live);
        foreign.removeAll(known);
        reportedForeign.retainAll(foreign);
        for (String key : foreign) {
            if (!reportedForeign.add(key)) continue;
            WgAdapter.PeerStatus st = lastDump.get(key);
            Map<String, Object> detail = new java.util.LinkedHashMap<>();
            detail.put("publicKey", key);
            detail.put("allowedIps", st == null ? "" : st.allowedIps());
            detail.put("endpoint", st == null || st.endpoint() == null ? "" : st.endpoint());
            audit.logEvent("system:wg_drift", "wg.unmanaged_peer", "WgPeer:" + key, detail);
            webhooks.publish(de.chriscohnen.islandr.webhook.WebhookEventType.WG_UNMANAGED_PEER,
                    "system:wg_drift", "WgPeer:" + key, detail);
            LOG.warnf("peer on '%s' that Islandr does not know: %s (allowed-ips %s)",
                    wgInterface, key, detail.get("allowedIps"));
        }
    }

    /** @return the public keys the interface currently carries. */
    Set<String> poll() {
        List<WgAdapter.PeerStatus> statuses;
        try {
            // Before the transaction, which would make every other change wait for the answer.
            statuses = wg.showPeers(wgInterface);
        } catch (Exception ex) {
            LOG.debugf("wg showPeers threw: %s", ex.getMessage());
            QuarkusTransaction.joiningExisting().run(() -> detectConnectionTransitions(Instant.now()));
            // The interface did not answer, so its key set is unknown — not
            // empty. Returning an empty set here would look like total drift.
            return null;
        }
        return QuarkusTransaction.joiningExisting().call(() -> store(statuses));
    }

    private Set<String> store(List<WgAdapter.PeerStatus> statuses) {
        Map<String, WgAdapter.PeerStatus> byPubkey = new HashMap<>();
        for (WgAdapter.PeerStatus s : statuses) {
            byPubkey.put(s.publicKey(), s);
        }
        lastDump = byPubkey;

        if (statuses.isEmpty()) {
            detectConnectionTransitions(Instant.now());
            return byPubkey.keySet();
        }

        // Single query: pull only peers whose pubkey wg knows. Avoids touching
        // peers that aren't on the interface (yet) at all.
        List<Peer> peers = Peer.<Peer>list("publicKey in ?1", byPubkey.keySet());
        Instant now = Instant.now();
        int updated = 0;
        for (Peer p : peers) {
            WgAdapter.PeerStatus s = byPubkey.get(p.publicKey);
            if (s == null) continue;
            if (applySample(p, s.lastHandshake(), s.endpoint(), s.rxBytes(), s.txBytes(), now)) updated++;
        }
        if (updated > 0) LOG.debugf("activity poll: updated %d peer(s)", updated);
        detectConnectionTransitions(now);
        return byPubkey.keySet();
    }

    /**
     * Applies one peer's observed activity sample — the central hub's own
     * {@code wg show dump} via {@link #poll()}, or an edge hub's own report
     * of its locally-connected peers (edge-status-report,
     * {@code EdgeExternalResource#status}). Same update, same rules,
     * regardless of source — "An der Statuslogik ist nichts zu ändern"
     * (loop/TASK.md): a caller reporting on behalf of an edge is not a
     * different kind of sample, just a different origin for one.
     *
     * @return false (no-op) when {@code lastHandshake} is null — a peer
     *         that's configured but never connected has a null handshake
     *         and must stay null in the DB, not get stamped with "now".
     */
    @Transactional
    public boolean applySample(Peer p, Instant lastHandshake, String endpoint, long rxBytes, long txBytes, Instant now) {
        if (lastHandshake == null) return false;

        // The handshake the source reported, not the moment we asked. Storing
        // `now` here made every peer that had ever connected look CONNECTED
        // forever: PeerConnectionStatus derives the badge from this field,
        // and its age was reset to zero on every tick.
        p.lastSeenAt = lastHandshake;
        p.lastSeenEndpoint = endpoint;

        // Delta-accumulation: wg counters reset to 0 on interface restart.
        // A positive delta means bytes flowed; a negative delta means the
        // counter was reset — treat as 0 so totals are monotonically increasing.
        long rxDelta = rxBytes - p.lastSampledRxBytes;
        long txDelta = txBytes - p.lastSampledTxBytes;
        if (rxDelta > 0) p.totalRxBytes += rxDelta;
        if (txDelta > 0) p.totalTxBytes += txDelta;
        p.lastSampledRxBytes = rxBytes;
        p.lastSampledTxBytes = txBytes;

        // A gone peer keeps its last handshake on the interface forever, so
        // "a handshake was reported" is not "the peer is here right now".
        // Only a handshake young enough to mean presence counts as a sample —
        // otherwise a gateway that has been down for a week keeps filling
        // its heatmap row, and the outage marker (sampleHits == 0 on a site
        // peer, issue #77) never fires for the one case it exists for.
        if (Duration.between(lastHandshake, now).compareTo(PeerConnectionStatus.CONNECTED_WINDOW) < 0) {
            bumpDailyActivity(p.id, now, Math.max(0, rxDelta), Math.max(0, txDelta));
            // Same deltas, same gate: the rolling hour on the dashboard counts
            // what the daily row counts, so the two can never tell different
            // stories about the same traffic.
            trafficWindow.record(Math.max(0, rxDelta), Math.max(0, txDelta));
        }
        return true;
    }

    /** Re-runs the connect/disconnect webhook comparison ({@link #detectConnectionTransitions})
     *  after one or more {@link #applySample} calls outside a {@link #poll()}
     *  tick — an edge's own status report is exactly such a case. Public (not
     *  {@code private} like the rest of this class's internals) specifically
     *  for {@code EdgeExternalResource#status} to call once per batch, not
     *  once per reported peer. */
    @Transactional
    public void detectConnectionTransitionsNow() {
        detectConnectionTransitions(Instant.now());
    }

    /**
     * Push back the enabled peers the interface is missing. Dry-run is checked
     * here rather than left to the adapter so the log says what happened instead
     * of reporting peers as re-applied when nothing reached the kernel. Behind the
     * host proxy nothing is ever paused (BR-054), and this is the only place that
     * brings the peers back there after the interface was reloaded.
     */
    private void reconcileDrift(java.util.Set<String> livePublicKeys) {
        // null means the interface did not answer — nothing to converge against.
        // The interface answering with no peers, by contrast, is real drift.
        if (livePublicKeys == null || !driftRepushEnabled || pause.active()) {
            return;
        }
        try {
            int pushed = peerService.repushMissingPeers(livePublicKeys);
            if (pushed > 0) {
                LOG.infof("activity poll: %d enabled peer(s) were missing from '%s' and have been re-applied",
                        pushed, wgInterface);
            }
        } catch (Exception ex) {
            LOG.warnf("drift repush failed: %s", ex.getMessage());
        }
    }

    // Keyed by peer id, in-memory only — resets on restart, so the very
    // first tick after boot never fires a false transition (no baseline to
    // compare against yet, see the null-check below). Runs over EVERY peer
    // each tick, not just the ones `wg` reported a handshake for this time
    // around: a peer that goes fully silent (no wg report at all, e.g. the
    // WireGuard interface itself has an issue) still needs to age from
    // CONNECTED into STALE/DISCONNECTED purely by time passing, and this is
    // the only place that notices that transition (issue #68).
    private final Map<String, PeerConnectionStatus> lastKnownStatus = new java.util.concurrent.ConcurrentHashMap<>();

    private void detectConnectionTransitions(Instant now) {
        for (Peer p : Peer.<Peer>listAll()) {
            PeerConnectionStatus current = PeerConnectionStatus.of(p.lastSeenAt, now);
            PeerConnectionStatus previous = lastKnownStatus.put(p.id, current);
            if (previous == null || previous == current) continue;
            boolean wasConnected = previous == PeerConnectionStatus.CONNECTED;
            boolean isConnected = current == PeerConnectionStatus.CONNECTED;
            // peers-list-at-a-glance: the same transition the webhooks fire on
            // also marks where the current connected stretch began. Only on a
            // real transition — previous == null (first tick after a restart)
            // is skipped above, which leaves connectedSince null rather than
            // claiming the peer connected when the hub booted.
            if (isConnected != wasConnected) {
                p.connectedSince = isConnected ? now : null;
            }
            if (isConnected && !wasConnected) {
                webhooks.publish(de.chriscohnen.islandr.webhook.WebhookEventType.PEER_CONNECTED,
                        "system:activity-poller", "Peer:" + p.id, Map.of("peerId", p.id, "name", p.name));
            } else if (!isConnected && wasConnected) {
                webhooks.publish(de.chriscohnen.islandr.webhook.WebhookEventType.PEER_DISCONNECTED,
                        "system:activity-poller", "Peer:" + p.id, Map.of("peerId", p.id, "name", p.name));
            }
        }
    }

    /**
     * Upserts the peer_daily_activity row for the peer's UTC day, incrementing
     * sample_hits and adding this tick's already-clamped rx/tx deltas. Backs
     * the dashboard's connection activity heatmap (#32) and its traffic-volume
     * coloring mode.
     */
    private void bumpDailyActivity(String peerId, Instant sampledAt, long rxDelta, long txDelta) {
        LocalDate day = sampledAt.atZone(ZoneOffset.UTC).toLocalDate();
        PeerDailyActivity.Id id = new PeerDailyActivity.Id(peerId, day);
        PeerDailyActivity row = PeerDailyActivity.findById(id);
        if (row == null) {
            row = new PeerDailyActivity(peerId, day);
            row.sampleHits = 1;
            row.rxBytes = rxDelta;
            row.txBytes = txDelta;
            row.persist();
        } else {
            row.sampleHits++;
            row.rxBytes += rxDelta;
            row.txBytes += txDelta;
        }
    }
}
