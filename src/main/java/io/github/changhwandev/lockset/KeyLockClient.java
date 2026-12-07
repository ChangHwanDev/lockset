package io.github.changhwandev.lockset;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lock operations on a single key. The default implementation uses Redisson; register a bean of
 * this type to use another store.
 */
public interface KeyLockClient {

    /**
     * @param wait  the longest this key may be waited for
     * @param lease the lease time; zero or negative renews the lock automatically while it is held
     * @return true if the lock was acquired, false if it was not acquired within the wait time
     * @throws LockSetExceptions.LockStoreException if the store cannot be reached
     */
    boolean tryLock(String key, Duration wait, Duration lease) throws InterruptedException;

    /** Releases a lock held by the current thread. */
    void unlock(String key);

    /**
     * Releases several locks held by the current thread. Every key is attempted, also when the
     * release of an earlier one fails.
     *
     * The default releases them one after another, in the order given. A client that can send
     * the releases together should override this. When the store does not answer, each release
     * takes as long as the client's timeout, and one after another those add up.
     *
     * @return what went wrong for each key that could not be released; empty when all were
     */
    default Map<String, RuntimeException> unlockAll(List<String> keys) {
        Map<String, RuntimeException> failures = new LinkedHashMap<>();
        for (String key : keys) {
            try {
                unlock(key);
            }
            catch (RuntimeException ex) {
                failures.put(key, ex);
            }
        }
        return failures;
    }
}
