package de.chriscohnen.islandr.identity;

import de.chriscohnen.islandr.audit.AuditService;
import de.chriscohnen.islandr.user.User;
import de.chriscohnen.islandr.user.UserAccessService;
import de.chriscohnen.islandr.user.UserEvents;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * A user whose account at the identity provider is blocked loses the VPN too (BR-056).
 *
 * <p>Without it, the provider only stops the portal sign-in: the devices keep tunnelling until an
 * admin disables the person here as well. A comparison asks the provider about every enabled user
 * it knows and disables the blocked ones, by the same route a manual disable takes
 * ({@link UserAccessService#withdrawPeerAccess}).
 *
 * <p>The provider-specific part is {@link #ask}. The rules that keep it from doing harm live here,
 * once, for every provider:
 * <ul>
 *   <li><b>Nothing happens on doubt.</b> A token that cannot be had, an error, a missing permission
 *       or a malformed answer abort the whole run. An unreachable provider never means "everyone is
 *       gone".</li>
 *   <li><b>A mass block is not applied.</b> When five or more accounts, and more than half of
 *       those checked, come back blocked at once, that is a broken setup far more often than a
 *       mass dismissal; the run records it and changes nothing.</li>
 *   <li><b>It runs only for the active provider.</b> After a move to another one, closing the old
 *       accounts must not switch anyone off here.</li>
 *   <li><b>Unblocked there is not enabled here.</b> The comparison only ever switches off.</li>
 * </ul>
 *
 * <p>The HTTP calls run outside any transaction: SQLite takes the write lock for the whole of one,
 * and a provider can be slow.
 *
 * @param <A> what the provider needs to be asked, read in one short transaction before the run
 */
public abstract class AccountSync<A> {

    private static final Logger LOG = Logger.getLogger(AccountSync.class);

    public static final String OK = "ok";
    public static final String FAILED = "failed";
    public static final String BLOCKED = "blocked";

    private static final int MASS_BLOCK_MIN = 5;

    @Inject UserAccessService access;
    @Inject UserEvents events;
    @Inject AuditService audit;

    /**
     * What one run found. {@code status} is {@link #OK}, {@link #FAILED} or {@link #BLOCKED};
     * {@code notFound} counts linked users the provider has no account for: they were not checked.
     */
    public record Result(String status, String message, int checked, int disabled, int notFound) {}

    /**
     * One user to ask about. {@code objectId} is the provider's own id where one is known;
     * {@code linked} is false for a user who has not signed in through the provider yet.
     */
    protected record Candidate(String userId, String email, String objectId, boolean linked) {}

    /** What the provider said about one candidate. {@code objectId} is stored if the user has none yet. */
    protected record Verdict(Candidate candidate, boolean found, String blockedBecause, String objectId) {
        boolean blocked() { return blockedBecause != null; }

        static Verdict notFound(Candidate c) { return new Verdict(c, false, null, null); }
    }

    /** {@link OidcProvider#providerKey} of the provider this compares with. */
    protected abstract String provider();

    /** Its name in messages. */
    protected abstract String providerName();

    /** The marker in the audit log, e.g. {@code entra-sync}. */
    protected abstract String via();

    /** What {@link #ask} needs, or null while the setup is incomplete. Runs inside a transaction. */
    protected abstract A accessTo(OidcProvider p);

    /** Whom to ask about. Runs inside a transaction. */
    protected abstract List<Candidate> candidates();

    /** Asks the provider. Anything unclear has to be thrown, never guessed. Runs outside any transaction. */
    protected abstract List<Verdict> ask(A access, List<Candidate> candidates) throws Exception;

    /** Whether a scheduled run is due now. */
    public boolean due(Instant now) {
        return QuarkusTransaction.requiringNew().call(() -> {
            OidcProvider p = OidcProvider.findById(provider());
            if (ready(p) == null) return false;
            return p.lastSyncAt == null
                    || !p.lastSyncAt.plusSeconds(60L * Math.max(1, p.syncIntervalMinutes)).isAfter(now);
        });
    }

    /** Runs one comparison and records how it went. Returns null when it is off or not set up. */
    public Result run() {
        A config = QuarkusTransaction.requiringNew().call(() -> ready(OidcProvider.findById(provider())));
        if (config == null) return null;

        Result result;
        try {
            result = compare(config);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            result = failed("Interrupted");
        } catch (Exception e) {
            LOG.warnf("%s account sync failed: %s", providerName(), e.getMessage());
            result = failed("Could not compare accounts: " + e.getMessage());
        }
        record(result);
        return result;
    }

    private A ready(OidcProvider p) {
        return p == null || !p.enabled || !p.syncAccountStatus ? null : accessTo(p);
    }

    private static Result failed(String message) {
        return new Result(FAILED, message, 0, 0, 0);
    }

    private Result compare(A config) throws Exception {
        List<Candidate> candidates = QuarkusTransaction.requiringNew().call(this::candidates);
        if (candidates.isEmpty()) return new Result(OK, "No users to check.", 0, 0, 0);

        List<Verdict> verdicts = ask(config, candidates);
        int checked = (int) verdicts.stream().filter(Verdict::found).count();
        int notFound = verdicts.size() - checked;
        int blocked = (int) verdicts.stream().filter(Verdict::blocked).count();
        if (blocked >= MASS_BLOCK_MIN && blocked * 2 > checked) {
            QuarkusTransaction.requiringNew().run(() -> audit.logEvent(actor(), "user." + via().replace('-', '_') + "_blocked",
                    "OidcProvider:" + provider(),
                    Map.of("reported", String.valueOf(blocked), "checked", String.valueOf(checked))));
            return new Result(BLOCKED, blocked + " of " + checked + " accounts came back blocked or deleted"
                    + " at once. Nothing was changed: that looks like a setup problem, not a dismissal.", checked, 0, notFound);
        }

        int disabled = QuarkusTransaction.requiringNew().call(() -> apply(verdicts));
        String message = disabled == 0
                ? "All " + checked + " accounts are in order."
                : disabled + " account(s) switched off.";
        return new Result(OK, message, checked, disabled, notFound);
    }

    private String actor() { return "system:" + via(); }

    private int apply(List<Verdict> verdicts) {
        int disabled = 0;
        for (Verdict v : verdicts) {
            User u = User.findById(v.candidate().userId());
            if (u == null) continue;
            if (v.objectId() != null && u.oidcObjectId == null) u.oidcObjectId = v.objectId();
            if (!v.blocked() || !u.enabled) continue;

            u.enabled = false;
            audit.logEvent(actor(), "user.disable", "User:" + u.name + " (" + u.id + ")",
                    Map.of("via", via(), "reason", v.blockedBecause()));
            events.enabledChanged(u, actor(), UserEvents.SOURCE_OIDC);
            access.withdrawPeerAccess(u.id);
            disabled++;
        }
        return disabled;
    }

    private void record(Result r) {
        QuarkusTransaction.requiringNew().run(() -> {
            OidcProvider p = OidcProvider.findById(provider());
            if (p == null) return;
            p.lastSyncAt = Instant.now();
            p.lastSyncStatus = r.status();
            p.lastSyncMessage = r.message().substring(0, Math.min(500, r.message().length()));
            p.lastSyncDisabled = r.disabled();
            p.lastSyncNotFound = r.notFound();
        });
    }

    protected static boolean isBlank(String s) { return s == null || s.isBlank(); }
}
