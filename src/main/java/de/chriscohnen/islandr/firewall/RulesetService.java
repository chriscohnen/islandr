package de.chriscohnen.islandr.firewall;

import de.chriscohnen.islandr.audit.AuditService;
import de.chriscohnen.islandr.proxy.EnforcementStatus;
import de.chriscohnen.islandr.proxy.ProxyUnavailableException;
import de.chriscohnen.islandr.persistence.TransactionQueue;
import de.chriscohnen.islandr.webhook.WebhookDispatcher;
import de.chriscohnen.islandr.webhook.WebhookEventType;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ManagedContext;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.TransactionSynchronizationRegistry;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Orchestrates recompute → validate → apply and keeps {@link FirewallState}
 * in sync. The flow is the one PRD F-08 and ADR-0003 describe.
 *
 * <p>A change is saved first and reaches the firewall right after its commit
 * (ADR-0037): the domain services call {@link #recomputeFromHook}, which
 * returns at once. One thread does the work, so two ruleset snapshots can
 * never overtake each other (rev-check-ruleset-race), and changes that arrive
 * while it is busy are applied together in the next run.
 *
 * <p>No transaction is open while {@code nft} runs. SQLite has one writer, and
 * even a reader holds up its commit; a slow {@code nft} used to block every
 * save on the hub with it.
 *
 * <p>Nothing here throws at the caller — apply failures go into
 * {@link FirewallState#lastStatus}/{@code stderrText} and surface in the UI.
 * The DB stays the source of truth, the boot apply ({@link FirewallBootstrap})
 * covers a crash between commit and apply, and the operator can retry via
 * {@code /firewall/resync}.
 */
@ApplicationScoped
public class RulesetService {

    private static final Logger LOG = Logger.getLogger(RulesetService.class);

    private static final String HOOK = "system:hook";
    private static final String RETRY = "system:retry";
    private static final String THREAD = "firewall-apply";

    /** nft may take 10 s per call and an apply makes a few; past this the caller stops waiting, the work goes on. */
    private static final long SYNC_WAIT_SECONDS = 45;
    private static final Duration SHUTDOWN_WAIT = Duration.ofSeconds(5);

    @Inject RuleBuilder builder;
    @Inject NftablesAdapter adapter;
    @Inject AuditService audit;
    @Inject EnforcementStatus enforcement;
    @Inject BootTableState bootTable;
    @Inject ForeignForwardCheck foreignForward;
    @Inject RulesetDriftCheck drift;
    @Inject WebhookDispatcher webhooks;
    @Inject TransactionSynchronizationRegistry txRegistry;
    @Inject TransactionQueue transactions;

    /** After an error that is not nft's verdict (a locked database, say): how long until the next try. */
    @ConfigProperty(name = "islandr.firewall.retry-delay", defaultValue = "30s")
    Duration retryDelay;

    /** While nft keeps refusing the ruleset: how often to try again and repeat the webhook (R-202). */
    @ConfigProperty(name = "islandr.firewall.failure-reminder", defaultValue = "1h")
    Duration failureReminder;

    /** Zero in production. The test profile waits, so that a test can look at the ruleset right after a change. */
    @ConfigProperty(name = "islandr.firewall.wait-after-commit", defaultValue = "0s")
    Duration waitAfterCommit;

    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, THREAD);
        t.setDaemon(true);
        return t;
    });

    /** Who asked for the run that has not started yet; null when none is waiting. */
    private final AtomicReference<String> waiting = new AtomicReference<>();
    private final AtomicBoolean retryPlanned = new AtomicBoolean();

    /** The next try while nft keeps refusing the ruleset; null when it is fine. Worker thread only. */
    private Future<?> reminder;

    private final Object idle = new Object();
    /** Runs handed to the worker and not finished; guarded by {@link #idle}. */
    private int open;

    // -- asking for an apply --------------------------------------------------

    /** Hook for the domain services: something that shapes the ruleset has changed. */
    public void recomputeFromHook() {
        requestApply(HOOK);
    }

    /**
     * Applies the ruleset in the background, after the surrounding transaction has committed —
     * or right away when there is none. A transaction that rolls back applies nothing.
     *
     * @param actor who triggered it (free-form principal), for the audit log
     */
    public void requestApply(String actor) {
        int tx = txRegistry.getTransactionStatus();
        if (tx == Status.STATUS_MARKED_ROLLBACK) return;
        if (tx != Status.STATUS_ACTIVE) {
            enqueueAndSettle(actor);
            return;
        }
        txRegistry.registerInterposedSynchronization(new Synchronization() {
            @Override public void beforeCompletion() { }
            @Override public void afterCompletion(int status) {
                if (status == Status.STATUS_ROLLEDBACK) return;
                transactions.letOthersIn(); // the worker's own transactions come next
                enqueueAndSettle(actor);
            }
        });
    }

    /**
     * Applies the ruleset now and returns the resulting state — for boot, reconcile and an
     * explicit resync, which have to know the outcome. Not from inside a transaction: the
     * worker would not see its changes, and would wait for its lock.
     */
    public FirewallState recomputeAndApply(String actor) {
        if (txRegistry.getTransactionStatus() == Status.STATUS_ACTIVE) {
            throw new IllegalStateException("recomputeAndApply inside a transaction — use requestApply");
        }
        opened();
        Future<FirewallState> run;
        try {
            run = worker.submit(() -> {
                try {
                    return applyNow(actor);
                } finally {
                    closed();
                }
            });
        } catch (RejectedExecutionException e) {
            closed();
            throw e;
        }
        try {
            return run.get(SYNC_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            LOG.warnf("firewall apply still running after %d s — it continues in the background", SYNC_WAIT_SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            throw new IllegalStateException("firewall apply failed: " + e.getCause().getMessage(), e.getCause());
        }
        return QuarkusTransaction.requiringNew().call(FirewallState::get);
    }

    /** True while a change is saved but not yet applied. */
    public boolean isApplying() {
        synchronized (idle) {
            return open > 0;
        }
    }

    /** Waits until nothing is left to apply. False when that took longer than {@code max}. */
    public boolean awaitIdle(Duration max) {
        long end = System.nanoTime() + max.toNanos();
        synchronized (idle) {
            while (open > 0) {
                long ms = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime());
                if (ms <= 0) return false;
                try {
                    idle.wait(ms);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    void onStop(@Observes ShutdownEvent ev) {
        if (!awaitIdle(SHUTDOWN_WAIT)) LOG.warn("stopping with a firewall change not applied yet — the next start applies it");
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }

    private void enqueueAndSettle(String actor) {
        enqueue(actor);
        if (!waitAfterCommit.isZero() && !THREAD.equals(Thread.currentThread().getName())) awaitIdle(waitAfterCommit);
    }

    private void enqueue(String actor) {
        opened();
        // A run that has not started reads the database when it does, so it covers this change too.
        if (waiting.getAndAccumulate(actor, RulesetService::together) != null) {
            closed();
            return;
        }
        try {
            worker.execute(() -> {
                try {
                    applyNow(waiting.getAndSet(null));
                } catch (RuntimeException | Error e) {
                    LOG.error("firewall apply ended unexpectedly", e); // or it would vanish in an unread Future
                } finally {
                    closed();
                }
            });
        } catch (RejectedExecutionException e) {
            waiting.set(null);
            closed();
            LOG.warn("firewall change not applied, Islandr is stopping — the next start applies it");
        }
    }

    private static String together(String before, String actor) {
        return before == null || before.equals(actor) ? actor : HOOK;
    }

    private void opened() {
        synchronized (idle) {
            open++;
        }
    }

    private void closed() {
        synchronized (idle) {
            if (--open == 0) idle.notifyAll();
        }
    }

    // -- the worker -----------------------------------------------------------

    /** What came of handing a ruleset to nft. {@code error} is null when it was applied. */
    private record Outcome(boolean reachable, String error) {
        static final Outcome APPLIED = new Outcome(true, null);
        static final Outcome UNREACHABLE = new Outcome(false, null);
        static Outcome refused(String error) { return new Outcome(true, error); }
    }

    /** Only ever on the worker thread. */
    private FirewallState applyNow(String actor) {
        return inRequestContext(() -> applyInContext(actor));
    }

    /** Reads outside a transaction (dry-run switch, foreign-firewall check) need a session. */
    private static <T> T inRequestContext(Supplier<T> work) {
        ManagedContext request = Arc.container().requestContext();
        boolean activated = !request.isActive();
        if (activated) request.activate();
        try {
            return work.get();
        } finally {
            if (activated) request.terminate();
        }
    }

    private FirewallState applyInContext(String actor) {
        try {
            Instant startedAt = Instant.now();
            RuleBuilder.Snapshot snap = QuarkusTransaction.requiringNew().call(builder::build);
            Outcome outcome = push(snap.rulesetText());
            return remindWhileFailing(
                    QuarkusTransaction.requiringNew().call(() -> record(actor, snap, outcome, startedAt)));
        } catch (RuntimeException e) {
            LOG.errorf(e, "firewall apply failed, trying again in %d s", retryDelay.toSeconds());
            retryLater(actor);
            return remindWhileFailing(
                    QuarkusTransaction.requiringNew().call(() -> recordUnexpected(actor, e)));
        }
    }

    /** Validate and apply, with no transaction open. */
    private Outcome push(String rulesetText) {
        try {
            NftablesAdapter.ValidationResult validation = adapter.validate(rulesetText);
            if (!validation.ok()) {
                LOG.warnf("nftables validation failed: %s", validation.stderr());
                return Outcome.refused(validation.stderr());
            }
            adapter.apply(rulesetText);
        } catch (ProxyUnavailableException ex) {
            // Enforcement plane unreachable (socket proxy down): the config is
            // committed, we just cannot push it. Record it honestly — FAILED is
            // reserved for a real nft rejection.
            LOG.warnf("enforcement unavailable — config persisted, not enforced: %s", ex.getMessage());
            enforcement.markUnavailable(ex.getMessage());
            return Outcome.UNREACHABLE;
        } catch (NftablesException ex) {
            LOG.errorf(ex, "nftables apply failed despite validation passing");
            return Outcome.refused(ex.getMessage());
        }

        // Enforcement plane reachable and applied — clear any prior degraded state.
        enforcement.markActive();
        // The boot table goes away only now, after Islandr's own table is
        // live, so there is never a moment with neither (ADR-0031). Retried on
        // any later successful apply while it is still standing: an admin who
        // resumes firewall writes, or fixes whatever made the removal fail,
        // gets the handover on the next change rather than on the next reboot.
        if (bootTable.needsHandover()) {
            bootTable.record(adapter.removeBootTable());
        }
        // One read-only look at the kernel for both: other firewalls on the forward hook, and
        // the reference for changes made behind our back.
        Optional<String> kernel = kernelRuleset();
        foreignForward.refresh(kernel);
        drift.remember(kernel);
        return Outcome.APPLIED;
    }

    /** Empty when it cannot be read. Never throws. */
    private Optional<String> kernelRuleset() {
        try {
            return adapter.listRuleset();
        } catch (RuntimeException e) {
            LOG.debugf("kernel ruleset not readable: %s", e.getMessage());
            return Optional.empty();
        }
    }

    @Scheduled(every = "{islandr.firewall.drift-check-interval}",
               identity = "islandr-ruleset-drift",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledDriftCheck() {
        checkDrift();
    }

    /** Looks for changes made outside Islandr — on the worker, so never while an apply is under way. */
    CompletableFuture<Void> checkDrift() {
        return CompletableFuture.runAsync(() -> inRequestContext(() -> {
            drift.check(kernelRuleset());
            return null;
        }), worker).exceptionally(e -> {
            LOG.warnf("firewall drift check failed: %s", e.getMessage());
            return null;
        });
    }

    private FirewallState record(String actor, RuleBuilder.Snapshot snap, Outcome outcome, Instant startedAt) {
        FirewallState state = FirewallState.get();
        state.lastAttemptAt = startedAt;
        if (!outcome.reachable()) return state;
        if (outcome.error() != null) {
            // Keep the previous ruleset_text + rule_count so the UI can show
            // "last good was N rules at T". Only the freshly attempted text
            // would be misleading here.
            if (!(RETRY.equals(actor) && failedLikeThis(state, outcome.error()))) {
                markFailed(state, actor, outcome.error(), auditDetails(snap, outcome.error()));
            }
            return state;
        }

        // audit-firewall-apply-only-on-change: every mutation that could
        // reach here already writes its own audit row (peer.update,
        // user.update, …) — an apply_ok next to it says nothing new unless
        // the ruleset text itself actually changed, or the previous apply
        // wasn't OK (a recovery belongs in the log even when the text is
        // identical to the last-good one). Captured before the fields below
        // overwrite them.
        boolean rulesetUnchanged = FirewallState.OK.equals(state.lastStatus)
                && snap.rulesetText().equals(state.rulesetText);
        state.lastStatus = FirewallState.OK;
        state.lastOkAt = startedAt;
        state.ruleCount = snap.ruleCount();
        state.rulesetText = snap.rulesetText();
        state.stderrText = null;
        // Audit the successful apply too — operators need to know "what
        // changed and when". Don't dump the full ruleset into the audit
        // JSON (could be MB at scale); just the rule count. Skipped when
        // nothing actually changed (see rulesetUnchanged above) — this was
        // ~90% of the audit log in production, almost always duplicating
        // information another row already carried.
        if (!rulesetUnchanged) {
            audit.logEvent(actor, "firewall.apply_ok", "Firewall:ruleset",
                    Map.of("ruleCount", snap.ruleCount(), "rulesetBytes", snap.rulesetText().length()));
        }
        return state;
    }

    /** An error that is not nft's verdict. Nobody is waiting for it, so it has to show in the UI. */
    private FirewallState recordUnexpected(String actor, RuntimeException e) {
        FirewallState state = FirewallState.get();
        String error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        state.lastAttemptAt = Instant.now();
        if (!failedLikeThis(state, error)) markFailed(state, actor, error, Map.of("stderr", error));
        return state;
    }

    private static boolean failedLikeThis(FirewallState state, String error) {
        return FirewallState.FAILED.equals(state.lastStatus) && error.equals(state.stderrText);
    }

    private void markFailed(FirewallState state, String actor, String error, Map<String, Object> details) {
        boolean alreadyFailed = FirewallState.FAILED.equals(state.lastStatus);
        state.lastStatus = FirewallState.FAILED;
        state.stderrText = error;
        audit.logEvent(actor, "firewall.apply_failed", "Firewall:ruleset", details);
        // One webhook when it starts to fail; from then on the reminder speaks.
        if (!alreadyFailed) {
            webhooks.publish(WebhookEventType.FIREWALL_APPLY_FAILED, "system", "Firewall:ruleset", Map.of());
        }
    }

    /**
     * As long as nft refuses the ruleset, the old one stays active and a withdrawn grant may
     * still be open (R-202). Nobody has to be looking at the console, so say it again.
     */
    private FirewallState remindWhileFailing(FirewallState state) {
        if (!FirewallState.FAILED.equals(state.lastStatus)) {
            if (reminder != null) reminder.cancel(false);
            reminder = null;
        } else if (reminder == null) {
            try {
                reminder = worker.schedule(this::tryAgainAndRemind, failureReminder.toMillis(), TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                LOG.debug("no reminder, Islandr is stopping");
            }
        }
        return state;
    }

    /** Tries first: the cause may be fixed by now, and a reminder has to be true when it is sent. */
    private void tryAgainAndRemind() {
        reminder = null;
        opened();
        try {
            FirewallState state = applyNow(RETRY);
            if (!FirewallState.FAILED.equals(state.lastStatus)) return;
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("stillFailing", true);
            if (state.lastOkAt != null) details.put("lastOkAt", state.lastOkAt.toString());
            webhooks.publish(WebhookEventType.FIREWALL_APPLY_FAILED, "system", "Firewall:ruleset", details);
        } catch (RuntimeException | Error e) {
            LOG.error("firewall retry ended unexpectedly", e);
        } finally {
            closed();
        }
    }

    private void retryLater(String actor) {
        if (!retryPlanned.compareAndSet(false, true)) return;
        try {
            worker.schedule(() -> {
                retryPlanned.set(false);
                enqueue(actor);
            }, retryDelay.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            retryPlanned.set(false);
        }
    }

    private static Map<String, Object> auditDetails(RuleBuilder.Snapshot snap, String stderr) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ruleCount", snap.ruleCount());
        m.put("rulesetBytes", snap.rulesetText().length());
        m.put("stderr", stderr);
        return m;
    }
}
