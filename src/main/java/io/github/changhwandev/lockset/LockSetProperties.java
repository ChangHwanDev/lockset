package io.github.changhwandev.lockset;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Global settings under the lockset prefix. */
@ConfigurationProperties(prefix = "lockset")
public class LockSetProperties {

    /**
     * Whether locks are taken. When false, @LockSet methods and LockSetTemplate blocks run without
     * locks and no lock store is needed. Keys are still resolved and checked.
     */
    private boolean enabled = true;

    /** Prefix placed before every lock key. */
    private String keyPrefix = "lockset";

    /** Total time allowed for acquiring every key of a set. Zero does not wait. Must not be negative. */
    private Duration wait = Duration.ofSeconds(3);

    /** Lease time. Zero or negative renews the lock automatically while it is held. */
    private Duration lease = Duration.ZERO;

    /** Default behavior when the lock store cannot be reached. */
    private RedisFailurePolicy onRedisFailure = RedisFailurePolicy.FAIL_CLOSED;

    /** Default behavior when a lock set is requested inside a transaction that has already begun. */
    private ExistingTransactionPolicy onExistingTransaction = ExistingTransactionPolicy.REJECT;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getKeyPrefix() {
        return keyPrefix;
    }

    public void setKeyPrefix(String keyPrefix) {
        this.keyPrefix = keyPrefix;
    }

    public Duration getWait() {
        return wait;
    }

    public void setWait(Duration wait) {
        if (wait.isNegative()) {
            throw new IllegalArgumentException("lockset.wait must not be negative: " + wait);
        }
        this.wait = wait;
    }

    public Duration getLease() {
        return lease;
    }

    public void setLease(Duration lease) {
        this.lease = lease;
    }

    public RedisFailurePolicy getOnRedisFailure() {
        return onRedisFailure;
    }

    public void setOnRedisFailure(RedisFailurePolicy onRedisFailure) {
        this.onRedisFailure = onRedisFailure;
    }

    public ExistingTransactionPolicy getOnExistingTransaction() {
        return onExistingTransaction;
    }

    public void setOnExistingTransaction(ExistingTransactionPolicy onExistingTransaction) {
        this.onExistingTransaction = onExistingTransaction;
    }
}
