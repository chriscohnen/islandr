package de.chriscohnen.islandr.firewall;

import de.chriscohnen.islandr.proxy.ProxyUnavailableException;
import org.jboss.logging.Logger;

/**
 * In-memory NftablesAdapter for dev/test/macOS. Records the last applied
 * ruleset string in a field so tests can assert what would have hit the
 * kernel. Validation always succeeds — there is no nft binary to disagree.
 *
 * <p>If a test needs to simulate a validation failure, it can set
 * {@link #forceFailure}; the next validate/apply pair will return that
 * stderr verbatim. To simulate the socket proxy being unreachable, set
 * {@link #forceUnavailable}; validate/apply then throw
 * {@link ProxyUnavailableException} exactly as {@code SocketNftablesAdapter}
 * would. {@link #resetForTests} clears both back to OK.
 */
public class MockNftablesAdapter implements NftablesAdapter {

    private static final Logger LOG = Logger.getLogger(MockNftablesAdapter.class);

    public volatile String lastApplied;
    public volatile int applyCount;
    public volatile String forceFailure;
    public volatile boolean forceUnavailable;
    /** What the boot-table handover (ADR-0031) should report; counts the calls. */
    public volatile BootTableHandover bootTableResult = BootTableHandover.UNSUPPORTED;
    public volatile int bootTableRemovalCount;

    /** Test hook: how long validate takes, and the most validate→apply runs seen at once. */
    public volatile long validateDelayMs;
    private final java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
    public final java.util.concurrent.atomic.AtomicInteger maxInFlight = new java.util.concurrent.atomic.AtomicInteger();

    /** Test hook: validate waits here (5 s at most) — an nft that takes its time. */
    public volatile java.util.concurrent.CountDownLatch gate;
    /** Test hook: thrown once by the next validate — an error that is not nft's verdict. */
    public volatile RuntimeException failNext;

    /** What {@link #listRuleset()} returns; null = not readable. */
    public volatile String rulesetJson;
    public volatile int listCount;

    @Override
    public java.util.Optional<String> listRuleset() {
        listCount++;
        if (forceUnavailable) throw new ProxyUnavailableException("mock: proxy unavailable");
        return java.util.Optional.ofNullable(rulesetJson);
    }

    @Override
    public ValidationResult validate(String rulesetText) {
        maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
        if (validateDelayMs > 0) {
            try { Thread.sleep(validateDelayMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        java.util.concurrent.CountDownLatch hold = gate;
        if (hold != null) {
            try { hold.await(5, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        RuntimeException once = failNext;
        if (once != null) { failNext = null; inFlight.decrementAndGet(); throw once; }
        if (forceUnavailable) { inFlight.decrementAndGet(); throw new ProxyUnavailableException("mock: proxy unavailable"); }
        if (forceFailure != null) { inFlight.decrementAndGet(); return ValidationResult.fail(forceFailure); }
        return ValidationResult.success();
    }

    @Override
    public void apply(String rulesetText) {
        try {
            if (forceUnavailable) throw new ProxyUnavailableException("mock: proxy unavailable");
            if (forceFailure != null) {
                throw new NftablesException("mock validation failed: " + forceFailure);
            }
        } catch (RuntimeException e) {
            inFlight.decrementAndGet();
            throw e;
        }
        inFlight.decrementAndGet();
        lastApplied = rulesetText;
        applyCount++;
        LOG.debugf("MockNftablesAdapter applied %d-byte ruleset (#%d)",
                rulesetText.length(), applyCount);
    }

    @Override
    public BootTableHandover removeBootTable() {
        bootTableRemovalCount++;
        return bootTableResult;
    }

    @Override
    public void resetForTests() {
        lastApplied = null;
        rulesetJson = null;
        listCount = 0;
        applyCount = 0;
        forceFailure = null;
        forceUnavailable = false;
        bootTableResult = BootTableHandover.UNSUPPORTED;
        bootTableRemovalCount = 0;
        validateDelayMs = 0;
        gate = null;
        failNext = null;
        inFlight.set(0);
        maxInFlight.set(0);
    }
}
