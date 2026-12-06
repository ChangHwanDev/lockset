package io.github.changhwandev.lockset;

import java.time.Duration;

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
}
