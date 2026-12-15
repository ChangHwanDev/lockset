package io.github.changhwandev.lockset;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.github.changhwandev.lockset.LockSetExceptions.LockSetAcquisitionException;
import io.github.changhwandev.lockset.LockSetExceptions.LockSetUnavailableException;
import io.github.changhwandev.lockset.LockSetExceptions.LockStoreException;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

import org.springframework.core.Ordered;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Acquires a set of locks, runs the action, and releases them. Can be called directly, without
 * the annotation.
 *
 * Inside a transaction that has already begun, the request is rejected with
 * IllegalTransactionStateException unless it allows an existing transaction. When it does, the
 * locks are held until that transaction completes.
 */
public class LockSetExecutor {

    private static final Log log = LogFactory.getLog(LockSetExecutor.class);

    // Null for an executor that takes no locks.
    private final KeyLockClient client;

    public LockSetExecutor(KeyLockClient client) {
        this.client = Objects.requireNonNull(client, "client");
    }

    private LockSetExecutor() {
        this.client = null;
    }

    /**
     * An executor that takes no locks and only runs the action. It is what is registered when
     * lockset.enabled is false, so that @LockSet, LockSetTemplate and code that calls the executor
     * keep working without a lock store.
     */
    public static LockSetExecutor withoutLocks() {
        return new LockSetExecutor();
    }

    /** The action to run while the locks are held. */
    @FunctionalInterface
    public interface LockedAction<T> {
        T run() throws Throwable;
    }

    public <T> T execute(LockSetRequest request, LockedAction<T> action) throws Throwable {
        return execute(request, action, false);
    }

    /**
     * @param ownTransaction true when the action suspends the caller's transaction before it does
     *                       anything (REQUIRES_NEW, NOT_SUPPORTED). It then reads nothing from
     *                       before the locks, and whatever it commits has committed when it returns,
     *                       so the locks are released then and not when the caller's transaction
     *                       completes
     */
    <T> T execute(LockSetRequest request, LockedAction<T> action, boolean ownTransaction) throws Throwable {
        if (this.client == null) {
            // No locks, so there is no lock that a transaction could have begun ahead of.
            return action.run();
        }
        boolean insideTransaction = !ownTransaction && isInsideRunningTransaction();
        if (insideTransaction && !request.allowExistingTransaction()) {
            // Checked before the keys are looked at, so that a call from inside a transaction
            // fails every time, and not only when it happens to have keys to lock.
            throw insideExistingTransaction();
        }
        List<String> keys = request.sortedKeys();
        if (keys.isEmpty()) {
            // An empty collection of keys names nothing to lock.
            log.debug("No keys to lock; running without locks");
            return action.run();
        }
        Deque<String> held = acquireAll(keys, request);
        if (held == null) {
            // FAIL_OPEN: the store is down, so proceed without locks.
            return action.run();
        }
        if (!ownTransaction && TransactionSynchronizationManager.isSynchronizationActive()) {
            // Inside a transaction that the request allows. Releasing now would release before
            // the commit, so hold the locks until the transaction completes.
            try {
                TransactionSynchronizationManager.registerSynchronization(new ReleaseOnCompletion(held));
            }
            catch (RuntimeException | Error ex) {
                releaseAll(held);
                throw ex;
            }
            if (log.isDebugEnabled()) {
                log.debug("Holding " + held.size() + " lock(s) until the transaction completes");
            }
            return action.run();
        }
        try {
            return action.run();
        }
        finally {
            releaseAll(held);
        }
    }

    /**
     * Whether a transaction is running and has not yet begun to complete.
     *
     * Spring clears the synchronizations before it calls afterCompletion, and marks the
     * transaction inactive only after that. Every @TransactionalEventListener phase after the
     * commit or rollback (AFTER_COMMIT, AFTER_ROLLBACK, AFTER_COMPLETION) runs in afterCompletion,
     * so there the transaction is still marked active although it has ended. Requiring the
     * synchronizations as well leaves those calls out.
     *
     * The plain afterCommit callback of a TransactionSynchronization runs before the
     * synchronizations are cleared, so a call from there is still taken as inside the transaction.
     */
    private static boolean isInsideRunningTransaction() {
        return TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive();
    }

    private static IllegalTransactionStateException insideExistingTransaction() {
        String name = TransactionSynchronizationManager.getCurrentTransactionName();
        return new IllegalTransactionStateException("Lock set requested inside a transaction that has already begun"
                + (name != null ? ": " + name : "")
                + ". The transaction may have read the data before the locks were taken, and under snapshot "
                + "isolation it keeps reading from before them. Take the locks before the transaction begins, "
                + "or set onExistingTransaction to ALLOW for this call, or lockset.on-existing-transaction=allow "
                + "for every call. A @LockSet method that is itself @Transactional(propagation = REQUIRES_NEW) "
                + "is not rejected; a new transaction begun further in (inside a LockSetTemplate block, or in "
                + "another method it calls) cannot be seen from here and needs ALLOW");
    }

    /**
     * @return the acquired keys, most recent first; null if the action must proceed without
     * locks (FAIL_OPEN)
     */
    private Deque<String> acquireAll(List<String> keys, LockSetRequest request) {
        Deque<String> held = new ArrayDeque<>(keys.size());
        // The wait time is a budget for the whole set, not per key. More keys must not mean a
        // longer wait.
        long budget = toNanos(request.waitTime());
        long start = System.nanoTime();
        String waitingFor = null;
        boolean complete = false;
        try {
            for (String key : keys) {
                waitingFor = key;
                Duration remaining = Duration.ofNanos(Math.max(budget - (System.nanoTime() - start), 0));
                if (!client.tryLock(key, remaining, request.leaseTime())) {
                    if (log.isDebugEnabled()) {
                        log.debug("Could not acquire lock: " + key + " (holding " + held.size() + " of "
                                + keys.size() + ")");
                    }
                    throw new LockSetAcquisitionException(key, keys, null);
                }
                held.push(key);
                if (log.isDebugEnabled()) {
                    log.debug("Acquired lock: " + key + " (" + held.size() + " of " + keys.size() + ")");
                }
            }
            complete = true;
            return held;
        }
        catch (LockStoreException ex) {
            if (request.failOpen()) {
                log.warn("Lock store is unavailable; proceeding without locks (" + keys.size() + " keys)", ex);
                return null;
            }
            throw new LockSetUnavailableException(keys, ex);
        }
        catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new LockSetAcquisitionException(waitingFor, keys, ex);
        }
        finally {
            if (!complete) {
                // Whatever went wrong, part of the set must not stay locked.
                releaseAll(held);
            }
        }
    }

    /** A wait time too long to count in nanoseconds (about 292 years) means "as long as it takes". */
    private static long toNanos(Duration wait) {
        try {
            return wait.toNanos();
        }
        catch (ArithmeticException ex) {
            return Long.MAX_VALUE;
        }
    }

    /**
     * Hands every held key to the client in one call, most recently acquired first, so that the
     * client can release them together. A failed release is only logged, so that it does not
     * hide the outcome of the action.
     */
    private void releaseAll(Deque<String> held) {
        if (held.isEmpty()) {
            return;
        }
        // A client that blocks on I/O gives up at once on an interrupted thread, and the locks
        // would stay held. Release first, then hand the interrupt back to the caller.
        boolean interrupted = Thread.interrupted();
        try {
            List<String> keys = List.copyOf(held);
            held.clear();
            Map<String, RuntimeException> failures;
            try {
                failures = client.unlockAll(keys);
            }
            catch (RuntimeException ex) {
                log.warn("Failed to release locks: " + keys, ex);
                return;
            }
            for (String key : keys) {
                RuntimeException failure = (failures != null ? failures.get(key) : null);
                if (failure != null) {
                    log.warn("Failed to release lock: " + key, failure);
                }
                else if (log.isDebugEnabled()) {
                    log.debug("Released lock: " + key);
                }
            }
        }
        finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private final class ReleaseOnCompletion implements TransactionSynchronization {

        private final Deque<String> held;

        private ReleaseOnCompletion(Deque<String> held) {
            this.held = held;
        }

        @Override
        public void afterCompletion(int status) {
            releaseAll(held);
        }

        @Override
        public int getOrder() {
            // Release last, after every other completion callback has run.
            return Ordered.LOWEST_PRECEDENCE;
        }
    }
}
