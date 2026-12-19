package de.chriscohnen.islandr.peer;

import de.chriscohnen.islandr.audit.AuditService;
import de.chriscohnen.islandr.firewall.RulesetService;
import de.chriscohnen.islandr.user.User;
import de.chriscohnen.islandr.webhook.WebhookDispatcher;
import de.chriscohnen.islandr.webhook.WebhookEventType;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Minute-tick that flips {@link Peer#enabled} based on {@link PeerSchedule}
 * and {@link Peer#validUntil} (issue #47), mirroring the audit+recompute
 * sequence {@code PeerResource}'s admin-initiated {@code /enabled} endpoint
 * already uses. Three passes per tick, in order:
 *
 * <ol>
 *   <li>Expired {@code validUntil} peers — disabled unconditionally and
 *       terminally, regardless of any recurring schedule or manual state.</li>
 *   <li>Schedule-owned peers ({@code enabledSource != "manual"}) — forced to
 *       match {@link PeerScheduleService#evaluateWindow}.</li>
 *   <li>Manually-owned peers whose window just crossed an edge (open&lt;-&gt;close)
 *       since the previous tick — the edge is treated as authoritative, the
 *       peer is flipped to match, and {@code enabledSource} resets to
 *       {@code "schedule"}. A tick the job never ran (e.g. downtime) can miss
 *       an edge this way; accepted as a known v1 limitation rather than
 *       persisting extra state to make this fully robust.</li>
 * </ol>
 *
 * <p>A schedule never switches a peer <em>on</em> whose owner is locked or past their access
 * window: locked stays locked.</p>
 *
 * <p>A peer with {@link Peer#deletionRequestedAt} set is skipped by passes 2
 * and 3 regardless of {@code enabledSource}: its owner asked for it to be
 * removed, and a schedule window opening later must not silently reconnect
 * it before an admin gets to the actual delete.</p>
 *
 * One {@code rulesets.recomputeFromHook()} call per tick, not per peer.
 */
@ApplicationScoped
public class PeerScheduleJob {

    private static final Logger LOG = Logger.getLogger(PeerScheduleJob.class);
    private static final String SYSTEM_ACTOR = "system:peer-schedule";
    private static final Duration TICK_INTERVAL = Duration.ofSeconds(60);

    @ConfigProperty(name = "islandr.peer-schedule.enabled", defaultValue = "true")
    boolean enabled;

    @Inject PeerService peers;
    @Inject PeerScheduleService schedules;
    @Inject AuditService audit;
    @Inject WebhookDispatcher webhooks;
    @Inject RulesetService rulesets;

    @Scheduled(every = "60s",
               identity = "islandr-peer-schedule",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    @Transactional
    void scheduledTick() {
        if (!enabled) return;
        tick();
    }

    /** Run one evaluation pass. Visible for tests so the core logic can be
     *  exercised without the config-flag gate (mirrors ProxyReconciler's
     *  scheduledReconcile/reconcileNow split). */
    @Transactional
    void tick() {
        tick(Instant.now());
    }

    /** As {@link #tick()} at a given instant, so a test can pin the window edge. */
    @Transactional
    void tick(Instant now) {
        boolean anyChanged = false;

        anyChanged |= disableExpiredPeers(now);
        anyChanged |= applyScheduleOwnedPeers(now);
        anyChanged |= applyManualEdgeCrossings(now);

        if (anyChanged) rulesets.recomputeFromHook();
    }

    private boolean disableExpiredPeers(Instant now) {
        List<Peer> expired = Peer.<Peer>list("validUntil is not null and validUntil < ?1 and enabled = true", now);
        boolean changed = false;
        for (Peer p : expired) {
            flip(p, false, "validUntil-expired");
            changed = true;
        }
        return changed;
    }

    private boolean applyScheduleOwnedPeers(Instant now) {
        boolean changed = false;
        for (PeerSchedule s : PeerSchedule.<PeerSchedule>listAll()) {
            Peer p = Peer.findById(s.peerId);
            if (p == null || isExpired(p, now)) continue;
            if ("manual".equals(p.enabledSource)) continue;
            // A deletion request wins over any schedule, permanently — the
            // owner asked for this device to be gone; a window opening later
            // must not silently reconnect it out from under an admin who
            // hasn't gotten to the final delete yet.
            if (p.deletionRequestedAt != null) continue;
            boolean shouldBeEnabled = schedules.evaluateWindow(s, now);
            if (shouldBeEnabled && ownerBlocked(p, now)) continue;
            if (p.enabled != shouldBeEnabled) {
                flip(p, shouldBeEnabled, "schedule");
                changed = true;
            }
        }
        return changed;
    }

    private boolean applyManualEdgeCrossings(Instant now) {
        boolean changed = false;
        Instant previousTick = now.minus(TICK_INTERVAL);
        for (PeerSchedule s : PeerSchedule.<PeerSchedule>listAll()) {
            Peer p = Peer.findById(s.peerId);
            if (p == null || isExpired(p, now)) continue;
            if (!"manual".equals(p.enabledSource)) continue;
            if (p.deletionRequestedAt != null) continue;
            boolean nowActive = schedules.evaluateWindow(s, now);
            boolean wasActive = schedules.evaluateWindow(s, previousTick);
            if (nowActive != wasActive) {
                if (nowActive && ownerBlocked(p, now)) continue;
                // An open<->close edge just happened — it wins over the
                // standing manual override, which is exactly the "manual
                // wins until the next transition" contract.
                flip(p, nowActive, "schedule");
                changed = true;
            }
        }
        return changed;
    }

    /**
     * The owner is locked or past their access window. A schedule may switch a device off for
     * them but never back on: {@code UserAccessService.withdrawPeerAccess} leaves such a peer
     * "manual", which the edge pass would otherwise overrule at the next window opening.
     */
    private static boolean ownerBlocked(Peer p, Instant now) {
        if (p.userId == null) return false;
        User owner = User.findById(p.userId);
        return owner != null && !owner.accessAllowedAt(now);
    }

    private static boolean isExpired(Peer p, Instant now) {
        return p.validUntil != null && p.validUntil.isBefore(now);
    }

    private void flip(Peer p, boolean newState, String reason) {
        peers.setEnabledBySchedule(p.id, newState);
        audit.logEvent(SYSTEM_ACTOR, newState ? "peer.enable" : "peer.disable",
                "Peer:" + p.name + " (" + p.id + ")", Map.of("reason", reason));
        webhooks.publish(newState ? WebhookEventType.PEER_ENABLED : WebhookEventType.PEER_DISABLED,
                SYSTEM_ACTOR, "Peer:" + p.id, Map.of("peerId", p.id, "name", p.name, "reason", reason));
        LOG.infof("peer-schedule: %s peer %s (%s) — reason=%s", newState ? "enabled" : "disabled",
                p.name, p.id, reason);
    }
}
