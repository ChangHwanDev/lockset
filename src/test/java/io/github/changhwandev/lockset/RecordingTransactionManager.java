package io.github.changhwandev.lockset;

import java.util.function.Consumer;

import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Transaction manager without a database. It only reports "begin", "commit" and "rollback" as
 * they happen, so that a test can check where the locks stand at each transaction boundary.
 *
 * It knows whether a transaction of its own is running on the thread, so that REQUIRED joins it
 * and REQUIRES_NEW suspends it, as with a real transaction manager.
 */
class RecordingTransactionManager extends AbstractPlatformTransactionManager {

    private final Consumer<String> boundaries;

    RecordingTransactionManager(Consumer<String> boundaries) {
        this.boundaries = boundaries;
    }

    @Override
    protected Object doGetTransaction() {
        return new Handle(TransactionSynchronizationManager.hasResource(this));
    }

    @Override
    protected boolean isExistingTransaction(Object transaction) {
        return ((Handle) transaction).existing;
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
        TransactionSynchronizationManager.bindResource(this, Boolean.TRUE);
        this.boundaries.accept("begin");
    }

    @Override
    protected Object doSuspend(Object transaction) {
        return TransactionSynchronizationManager.unbindResource(this);
    }

    @Override
    protected void doResume(Object transaction, Object suspendedResources) {
        TransactionSynchronizationManager.bindResource(this, suspendedResources);
    }

    @Override
    protected void doCommit(DefaultTransactionStatus status) {
        this.boundaries.accept("commit");
    }

    @Override
    protected void doRollback(DefaultTransactionStatus status) {
        this.boundaries.accept("rollback");
    }

    @Override
    protected void doSetRollbackOnly(DefaultTransactionStatus status) {
        // The outer transaction rolls back when it completes; nothing to mark here.
    }

    @Override
    protected void doCleanupAfterCompletion(Object transaction) {
        TransactionSynchronizationManager.unbindResourceIfPossible(this);
    }

    private record Handle(boolean existing) {
    }
}
