package de.chriscohnen.islandr.audit;

import de.chriscohnen.islandr.settings.SettingsService;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

/**
 * audit-retention: removes audit entries older than {@code Settings.auditRetentionDays}
 * (0 = never). The only way an entry leaves the log; the removal is itself
 * recorded as {@code audit.retention} with the count and the cut-off.
 */
@ApplicationScoped
public class AuditRetentionJob {

    @ConfigProperty(name = "islandr.audit-retention.enabled", defaultValue = "true")
    boolean enabled;

    @Inject SettingsService settings;
    @Inject AuditService audit;

    @Scheduled(every = "24h",
               delayed = "10m",
               identity = "islandr-audit-retention",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduled() {
        if (enabled) prune(Instant.now());
    }

    /** How many entries a window of {@code days} would remove as of {@code now}; 0 for "keep forever". */
    @Transactional
    public long countPast(int days, Instant now) {
        if (days <= 0) return 0;
        return AuditLog.count("createdAt < ?1", now.minus(days, ChronoUnit.DAYS));
    }

    /** Removes what is past the window as of {@code now}; returns how many entries went. */
    @Transactional
    public long prune(Instant now) {
        int days = settings.get().auditRetentionDays;
        if (days <= 0) return 0;
        Instant cutoff = now.minus(days, ChronoUnit.DAYS);
        long deleted = AuditLog.delete("createdAt < ?1", cutoff);
        if (deleted > 0) {
            audit.logEvent("system:audit-retention", "audit.retention", "AuditLog",
                    Map.of("deletedCount", deleted, "before", cutoff.toString(), "retentionDays", days));
        }
        return deleted;
    }
}
