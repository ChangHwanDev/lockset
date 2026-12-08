package io.github.changhwandev.lockset;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;

/**
 * The set of locks to hold for one execution.
 *
 * @param keys      the keys to lock; order and duplicates do not matter
 * @param waitTime  total time allowed for acquiring every key
 * @param leaseTime lease time; zero or negative renews automatically
 * @param failOpen  whether to proceed without locks when the store cannot be reached
 */
public record LockSetRequest(Collection<String> keys, Duration waitTime, Duration leaseTime, boolean failOpen) {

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
     * @param waitTime  null to use lockset.wait
     * @param leaseTime null to use lockset.lease
     * @param policy    DEFAULT to use lockset.on-redis-failure
     */
    static LockSetRequest of(List<String> keys, Duration waitTime, Duration leaseTime, RedisFailurePolicy policy,
            LockSetProperties defaults) {
        Duration wait = (waitTime != null ? waitTime : defaults.getWait());
        Duration lease = (leaseTime != null ? leaseTime : defaults.getLease());
        RedisFailurePolicy resolved = (policy != RedisFailurePolicy.DEFAULT ? policy : defaults.getOnRedisFailure());
        return new LockSetRequest(keys, wait, lease, resolved == RedisFailurePolicy.FAIL_OPEN);
    }
}
