package de.chriscohnen.islandr.peer;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/** peer-kernel-drift: retries {@link PendingPeerRemovals} every few minutes; a no-op when the list is empty. */
@ApplicationScoped
public class PendingPeerRemovalJob {

    @ConfigProperty(name = "islandr.pending-peer-removal.enabled", defaultValue = "true")
    boolean enabled;

    @Inject PendingPeerRemovals pending;

    @Scheduled(every = "5m", delayed = "1m",
               identity = "islandr-pending-peer-removal",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void run() {
        if (enabled) pending.retryAll();
    }
}
