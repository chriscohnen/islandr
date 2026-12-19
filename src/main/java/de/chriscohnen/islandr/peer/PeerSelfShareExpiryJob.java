package de.chriscohnen.islandr.peer;

import de.chriscohnen.islandr.firewall.RulesetService;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.jboss.logging.Logger;

import java.time.Instant;

/**
 * Takes a {@link PeerSelfShare} out of the ruleset when its {@code validUntil} passes.
 *
 * <p>{@code RuleBuilder} checks {@link PeerSelfShare#isLiveAt} while it builds, but nothing
 * rebuilt when the deadline went by, so a sixty-minute share stayed open until some unrelated
 * change recomputed the rules. This ticks every minute and recomputes once when at least one
 * live share lapsed since the previous tick, the same shape as
 * {@link de.chriscohnen.islandr.acl.ReservationExpiryJob}.
 *
 * <p>A share that lapsed while the hub was down is covered by the ruleset the hub builds at
 * start, so the first window starts at startup. Only the firewall changes here; the share row
 * stays so the share dialog can show it as expired ({@link PeerSelfShareRetentionJob} prunes later).
 */
@ApplicationScoped
public class PeerSelfShareExpiryJob {

    private static final Logger LOG = Logger.getLogger(PeerSelfShareExpiryJob.class);

    // Off in the test profile, like every scheduled job here: the tests drive the job directly.
    @org.eclipse.microprofile.config.inject.ConfigProperty(
            name = "islandr.peer-self-share-expiry.enabled", defaultValue = "true")
    boolean enabled;

    @Inject RulesetService rulesets;

    /** End of the window the previous tick covered. */
    volatile Instant lastTick = Instant.now();

    /** Test hook: a field write through the CDI client proxy would not reach the bean. */
    void windowStartsAt(Instant since) {
        lastTick = since;
    }

    @Scheduled(every = "60s",
               identity = "islandr-peer-self-share-expiry",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        if (!enabled) return;
        try {
            expireDue(Instant.now());
        } catch (Exception ex) {
            // A failed tick must never kill the scheduler. The window is kept, so the next tick
            // still sees the share that lapsed during this one.
            LOG.warnf("peer self-share expiry tick failed: %s", ex.getMessage());
        }
    }

    @Transactional
    void expireDue(Instant now) {
        Instant since = lastTick;
        long lapsed = PeerSelfShare.count("revokedAt is null and validUntil > ?1 and validUntil <= ?2", since, now);
        if (lapsed > 0) {
            LOG.debugf("peer self-share expiry: %d share(s) lapsed, recomputing the ruleset", lapsed);
            rulesets.recomputeFromHook();
        }
        lastTick = now;
    }
}
