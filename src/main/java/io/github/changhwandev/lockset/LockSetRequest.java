package io.github.changhwandev.lockset;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;

/**
 * The set of locks to hold for one execution.
 *
 * @param keys                     the keys to lock; order and duplicates do not matter
 * @param waitTime                 total time allowed for acquiring every key; must not be negative
 * @param leaseTime                lease time; zero or negative renews automatically
 * @param failOpen                 whether to proceed without locks when the store cannot be reached
 * @param allowExistingTransaction whether the locks may be taken inside a transaction that has
 *                                 already begun
 */
public record LockSetRequest(Collection<String> keys, Duration waitTime, Duration leaseTime, boolean failOpen,
        boolean allowExistingTransaction) {

    /**
     * Every request is built here, whether it comes from the annotation, the template or the
     * properties, so a negative wait time is refused in one place.
     */
    public LockSetRequest {
        if (waitTime.isNegative()) {
            throw new IllegalArgumentException("Wait time must not be negative: " + waitTime);
        }
    }

    /** A request that is rejected inside a transaction that has already begun. */
    public LockSetRequest(Collection<String> keys, Duration waitTime, Duration leaseTime, boolean failOpen) {
        this(keys, waitTime, leaseTime, failOpen, false);
    }

    /**
     * The keys, de-duplicated and sorted. Every caller must acquire in the same order so that no
     * two callers wait on each other.
     */
    public List<String> sortedKeys() {
        return List.copyOf(new TreeSet<>(keys));
    }

    /**
     * Builds a request from the settings of one call, filling in what the call leaves open from
     * the properties. The annotation and the template both go through here, so they follow the
     * same rules.
     *
     * @param waitTime              null to use lockset.wait
     * @param leaseTime             null to use lockset.lease
     * @param onRedisFailure        DEFAULT to use lockset.on-redis-failure
     * @param onExistingTransaction DEFAULT to use lockset.on-existing-transaction
     */
    static LockSetRequest of(List<String> keys, Duration waitTime, Duration leaseTime,
            RedisFailurePolicy onRedisFailure, ExistingTransactionPolicy onExistingTransaction,
            LockSetProperties defaults) {
        Duration wait = (waitTime != null ? waitTime : defaults.getWait());
        Duration lease = (leaseTime != null ? leaseTime : defaults.getLease());
        RedisFailurePolicy redisFailure = (onRedisFailure != RedisFailurePolicy.DEFAULT ? onRedisFailure
                : defaults.getOnRedisFailure());
        ExistingTransactionPolicy existingTransaction = (onExistingTransaction != ExistingTransactionPolicy.DEFAULT
                ? onExistingTransaction : defaults.getOnExistingTransaction());
        return new LockSetRequest(keys, wait, lease, redisFailure == RedisFailurePolicy.FAIL_OPEN,
                existingTransaction == ExistingTransactionPolicy.ALLOW);
    }
}
