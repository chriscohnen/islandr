package de.chriscohnen.islandr.identity;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Instant;

/**
 * Ticks every minute and runs each {@link AccountSync} whose interval has passed. The interval is a
 * setting an admin can change at runtime, so the timer cannot carry it; a tick with nothing due
 * costs one small query.
 */
@ApplicationScoped
public class AccountSyncJob {

    private static final Logger LOG = Logger.getLogger(AccountSyncJob.class);

    // Off in the test profile, like every scheduled job here: the tests drive the syncs directly.
    @ConfigProperty(name = "islandr.entra-sync.enabled", defaultValue = "true")
    boolean entraEnabled;

    @ConfigProperty(name = "islandr.google-sync.enabled", defaultValue = "true")
    boolean googleEnabled;

    @Inject EntraAccountSync entra;
    @Inject GoogleAccountSync google;

    @Scheduled(every = "60s", identity = "islandr-entra-account-sync",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tickEntra() {
        if (entraEnabled) runIfDue(entra);
    }

    @Scheduled(every = "60s", identity = "islandr-google-account-sync",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tickGoogle() {
        if (googleEnabled) runIfDue(google);
    }

    private static void runIfDue(AccountSync<?> sync) {
        try {
            if (sync.due(Instant.now())) sync.run();
        } catch (Exception ex) {
            // A failed tick must never kill the scheduler; the next one tries again.
            LOG.warnf("%s account sync tick failed: %s", sync.providerName(), ex.getMessage());
        }
    }
}
