package de.chriscohnen.islandr.acl;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Ends browser-RDP connections whose access has been withdrawn since they were
 * opened. Asking on a clock instead of on every change covers all the ways
 * access can end, those nobody announces included: a sign-in or a reservation
 * running out.
 */
@ApplicationScoped
public class RdpAccessRecheckJob {

    private static final Logger LOG = Logger.getLogger(RdpAccessRecheckJob.class);

    // Off in the test profile, same as every other scheduled job here; the
    // tests ask the endpoint directly.
    @ConfigProperty(name = "islandr.rdp-access-recheck.enabled", defaultValue = "true")
    boolean enabled;

    @Inject RdpProxyEndpoint proxy;

    @Scheduled(every = "15s",
               identity = "islandr-rdp-access-recheck",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        if (!enabled) return;
        try {
            proxy.endWithdrawnConnections();
        } catch (Exception ex) {
            // Same posture as the other jobs: a failed tick must never kill
            // the scheduler, the next one gets another shot.
            LOG.warnf("browser-RDP access recheck failed: %s", ex.getMessage());
        }
    }
}
