package de.chriscohnen.islandr.identity;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;

/**
 * Ticks every minute and runs {@link EntraAccountSync} when its interval has passed. The interval
 * is the admin's setting, so the tick only asks whether a run is due; with the sync off that is a
 * single read and no call to Microsoft.
 */
@ApplicationScoped
public class EntraAccountSyncJob {

    private static final Logger LOG = Logger.getLogger(EntraAccountSyncJob.class);

    // Off in the test profile, like every scheduled job here: the tests drive the sync directly.
    @org.eclipse.microprofile.config.inject.ConfigProperty(
            name = "islandr.entra-sync.enabled", defaultValue = "true")
    boolean enabled;

    @Inject EntraAccountSync sync;

    @Scheduled(every = "60s",
               identity = "islandr-entra-account-sync",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        if (!enabled) return;
        try {
            if (sync.due(Instant.now())) sync.run();
        } catch (Exception ex) {
            // A failed tick must never kill the scheduler; the next one tries again.
            LOG.warnf("Entra account sync tick failed: %s", ex.getMessage());
        }
    }
}
