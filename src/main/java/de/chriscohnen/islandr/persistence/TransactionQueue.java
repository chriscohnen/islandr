package de.chriscohnen.islandr.persistence;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Destroyed;
import jakarta.enterprise.context.Initialized;
import jakarta.enterprise.event.Observes;
import jakarta.transaction.TransactionScoped;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Lets one database transaction run at a time, in the order they ask (ADR-0037).
 *
 * <p>SQLite has a single writer. A transaction that has read and then wants to write while
 * another one is writing is refused at once ({@code SQLITE_BUSY}) — no busy timeout applies,
 * because waiting could never help: the writer waits for the reader to finish. Nearly every
 * change in Islandr reads before it writes, so two at the same moment cost one of them its
 * work. Islandr is the only program on its database, which makes a queue inside the process
 * enough. SQLite would do the same with {@code BEGIN IMMEDIATE}, but its JDBC driver opens the
 * next transaction right after each commit and would hold the lock while nothing happens.
 *
 * <p>Reads outside a transaction do not queue, nor does a {@link ReadOnly} method. A transaction must not wait for something slow
 * (another host, another thread's transaction): everybody else waits with it.
 */
@ApplicationScoped
public class TransactionQueue {

    private static final Logger LOG = Logger.getLogger(TransactionQueue.class);

    /** After this long a transaction goes ahead without its turn: a stuck one must not stop Islandr. */
    Duration maxWait = Duration.ofSeconds(10);

    final ReentrantLock turn = new ReentrantLock(true);

    /** This thread's open transactions, innermost first: whether each one holds the turn. */
    private final ThreadLocal<Deque<Boolean>> open = ThreadLocal.withInitial(ArrayDeque::new);

    private final ThreadLocal<Boolean> reading = ThreadLocal.withInitial(() -> false);

    void begun(@Observes @Initialized(TransactionScoped.class) Object transaction) {
        open.get().push(!reading.get() && takeTurn());
    }

    void ended(@Observes @Destroyed(TransactionScoped.class) Object transaction) {
        Deque<Boolean> mine = open.get();
        if (mine.isEmpty()) return;
        if (mine.pop()) turn.unlock();
        if (mine.isEmpty()) open.remove();
    }

    /**
     * Ends the turn of the transaction this thread is just completing — for an
     * {@code afterCompletion} that goes on to wait for another transaction.
     */
    public void letOthersIn() {
        Deque<Boolean> mine = open.get();
        if (mine.isEmpty()) return;
        if (mine.pop()) turn.unlock();
        mine.push(false);
    }

    /** Transactions that {@code work} opens on this thread start at once ({@link ReadOnly}). */
    <T> T withoutQueueing(Callable<T> work) throws Exception {
        boolean before = reading.get();
        reading.set(true);
        try {
            return work.call();
        } finally {
            if (before) reading.set(true);
            else reading.remove();
        }
    }

    private boolean takeTurn() {
        try {
            if (turn.tryLock(maxWait.toMillis(), TimeUnit.MILLISECONDS)) return true;
            LOG.warnf("another database transaction has been open for more than %d ms — going ahead without waiting",
                    maxWait.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }
}
