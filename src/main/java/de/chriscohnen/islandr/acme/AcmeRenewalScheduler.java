package de.chriscohnen.islandr.acme;

import de.chriscohnen.islandr.webhook.WebhookDispatcher;
import de.chriscohnen.islandr.webhook.WebhookEventType;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Map;

/**
 * Renews the ACME-managed certificate before it expires (ADR-0019, closing
 * R-153 for this mode). Runs on a fixed schedule whose first check comes
 * shortly after the start (R-166): if the hub was down across an entire
 * interval, a certificate that is now due does not wait for the next one.
 * Not during the start: the hub does not listen yet then, so the server
 * could never fetch an HTTP-01 answer from it, and the lost attempt would
 * count towards the server's limits.
 *
 * <p>{@link AcmeService#issueCertificate()} already records success/failure
 * on {@code Settings} itself (surfaced in the Settings UI) — this class only
 * decides *when* to call it and logs the outcome; it never lets a failure
 * propagate to the scheduler or crash the boot sequence.
 */
@ApplicationScoped
public class AcmeRenewalScheduler {

    private static final Logger LOG = Logger.getLogger(AcmeRenewalScheduler.class);

    @Inject AcmeService acme;
    @Inject WebhookDispatcher webhooks;

    private static final String SYSTEM_ACTOR = "system:acme-renewal";

    @Scheduled(every = "{islandr.acme.renewal-check-interval}", delayed = "30s")
    void scheduledCheck() {
        checkAndRenew();
    }

    void checkAndRenew() {
        try {
            if (!acme.renewalDue()) return;
            LOG.info("ACME: certificate due for issuance/renewal, starting");
            if (!acme.issueCertificate()) return; // waits for the admin's TXT record
            webhooks.publish(WebhookEventType.ACME_CERT_RENEWED, SYSTEM_ACTOR, "Certificate", Map.of());
        } catch (AcmeException e) {
            // Already recorded on Settings (acmeLastError) by AcmeService — the
            // Settings UI shows it; still log so it shows up in `journalctl`/
            // `docker logs` without an admin having to go check Settings first.
            LOG.warnf("ACME: renewal check failed: %s", e.getMessage());
            webhooks.publish(WebhookEventType.ACME_CERT_RENEWAL_FAILED, SYSTEM_ACTOR, "Certificate",
                    Map.of("error", e.getMessage() == null ? "" : e.getMessage()));
        } catch (RuntimeException e) {
            LOG.errorf(e, "ACME: unexpected error during renewal check");
            webhooks.publish(WebhookEventType.ACME_CERT_RENEWAL_FAILED, SYSTEM_ACTOR, "Certificate",
                    Map.of("error", e.getMessage() == null ? "" : e.getMessage()));
        }
    }
}
