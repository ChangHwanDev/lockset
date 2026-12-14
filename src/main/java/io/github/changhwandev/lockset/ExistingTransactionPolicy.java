package io.github.changhwandev.lockset;

/** What to do when a lock set is requested inside a transaction that has already begun. */
public enum ExistingTransactionPolicy {

    /** Use the global setting (lockset.on-existing-transaction), which defaults to REJECT. */
    DEFAULT,

    /**
     * Take no lock and throw IllegalTransactionStateException. The transaction may have read the
     * data before the locks were taken, and under snapshot isolation it keeps reading from before
     * them.
     */
    REJECT,

    /**
     * Take the locks and hold them until the transaction completes. Only for a transaction that
     * does not rely on what it read before the locks, for example because it reads the data again
     * with a locking read, or because the locks protect something outside the database.
     */
    ALLOW
}
