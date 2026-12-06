package io.github.changhwandev.lockset;

import java.util.List;

/** Exceptions thrown by lockset. */
public final class LockSetExceptions {

    private LockSetExceptions() {
    }

    /** Common supertype of lockset exceptions. */
    public static class LockSetException extends RuntimeException {
        public LockSetException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Not every key could be acquired within the wait time. The method was not invoked. */
    public static class LockSetAcquisitionException extends LockSetException {
        private final String failedKey;
        private final List<String> keys;

        public LockSetAcquisitionException(String failedKey, List<String> keys, Throwable cause) {
            super("Could not acquire lock: " + failedKey + " (" + keys.size() + " keys requested)", cause);
            this.failedKey = failedKey;
            this.keys = List.copyOf(keys);
        }

        public String getFailedKey() {
            return failedKey;
        }

        public List<String> getKeys() {
            return keys;
        }
    }

    /** The lock store could not be reached and the policy is FAIL_CLOSED. The method was not invoked. */
    public static class LockSetUnavailableException extends LockSetException {
        public LockSetUnavailableException(List<String> keys, Throwable cause) {
            super("Lock store is unavailable; execution aborted (" + keys.size() + " keys requested)", cause);
        }
    }

    /** Thrown by a KeyLockClient to report that the store cannot be reached. */
    public static class LockStoreException extends LockSetException {
        public LockStoreException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
