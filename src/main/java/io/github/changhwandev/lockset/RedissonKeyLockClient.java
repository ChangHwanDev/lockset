package io.github.changhwandev.lockset;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import io.github.changhwandev.lockset.LockSetExceptions.LockStoreException;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;

import org.springframework.util.function.SingletonSupplier;

/**
 * Locks a single key with Redisson's RLock.
 *
 * The lock itself (waiting, automatic renewal, reentrancy) is left to Redisson. An RLock can
 * only be released by the thread that acquired it, so acquisition and release must happen on the
 * same thread.
 */
public class RedissonKeyLockClient implements KeyLockClient {

    private final Supplier<RedissonClient> redisson;

    public RedissonKeyLockClient(Supplier<RedissonClient> redisson) {
        this.redisson = SingletonSupplier.of(redisson);
    }

    @Override
    public boolean tryLock(String key, Duration wait, Duration lease) throws InterruptedException {
        // Checked before anything is sent. Redisson sends the lock command first and notices the
        // interrupt afterwards, which can leave a lock in Redis that nobody releases.
        if (Thread.interrupted()) {
            throw new InterruptedException("Interrupted before acquiring lock: " + key);
        }
        // With no lease time (-1), Redisson keeps renewing the expiry while the lock is held.
        long leaseMillis = (lease == null || lease.isZero() || lease.isNegative() ? -1 : lease.toMillis());
        try {
            return this.redisson.get().getLock(key).tryLock(Math.max(wait.toMillis(), 0), leaseMillis,
                    TimeUnit.MILLISECONDS);
        }
        catch (RedisException ex) {
            if (ex.getCause() instanceof InterruptedException interrupted) {
                // Redisson wraps an interrupt during its first attempt in a RedisException and
                // sets the flag again. The caller was cancelled; Redis is not down.
                Thread.interrupted();
                throw interrupted;
            }
            throw new LockStoreException("Redis unavailable while acquiring lock: " + key, ex);
        }
    }

    @Override
    public void unlock(String key) {
        RuntimeException failure = unlockAll(List.of(key)).get(key);
        if (failure != null) {
            throw failure;
        }
    }

    @Override
    public Map<String, RuntimeException> unlockAll(List<String> keys) {
        // Every release is sent before any answer is awaited. When Redis does not answer, each
        // release ends in a timeout. Awaited one by one, the caller would sit through all of
        // them in turn; sent together, they run out at the same time.
        Map<String, CompletableFuture<Void>> sent = new LinkedHashMap<>();
        Map<String, RuntimeException> failures = new LinkedHashMap<>();
        for (String key : keys) {
            try {
                // No ownership check before unlocking. If that extra call failed, the unlock
                // would never be sent and Redisson would keep renewing the lock. The unlock
                // checks the owner itself and stops the renewal even when it fails.
                // It is called on the thread that holds the lock: Redisson reads the owner here.
                sent.put(key, this.redisson.get().getLock(key).unlockAsync().toCompletableFuture());
            }
            catch (RuntimeException ex) {
                failures.put(key, releaseFailure(key, ex));
            }
        }
        sent.forEach((key, release) -> {
            try {
                release.join();
            }
            catch (CompletionException | CancellationException ex) {
                failures.put(key, releaseFailure(key, (ex.getCause() != null ? ex.getCause() : ex)));
            }
        });
        return failures;
    }

    private static RuntimeException releaseFailure(String key, Throwable ex) {
        if (ex instanceof IllegalMonitorStateException || ex.getCause() instanceof IllegalMonitorStateException) {
            // The lease was shorter than the action and has already expired. Mutual exclusion
            // may have been broken.
            return new IllegalStateException("Lock already expired or held by another thread: " + key, ex);
        }
        if (ex instanceof RedisException) {
            return new LockStoreException("Redis unavailable while releasing lock: " + key, ex);
        }
        return (ex instanceof RuntimeException runtime ? runtime
                : new IllegalStateException("Could not release lock: " + key, ex));
    }
}
