package io.github.changhwandev.lockset;

import java.util.function.Consumer;

import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

/**
 * Transaction manager without a database. It only reports "begin", "commit" and "rollback" as
 * they happen, so that a test can check where the locks stand at each transaction boundary.
 */
class RecordingTransactionManager extends AbstractPlatformTransactionManager {

    private final Consumer<String> boundaries;

    RecordingTransactionManager(Consumer<String> boundaries) {
        this.boundaries = boundaries;
    }

    @Override
    protected Object doGetTransaction() {
        return new Object();
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
        this.boundaries.accept("begin");
    }

    @Override
    protected void doCommit(DefaultTransactionStatus status) {
        this.boundaries.accept("commit");
    }

    @Override
    protected void doRollback(DefaultTransactionStatus status) {
        this.boundaries.accept("rollback");
    }
}
