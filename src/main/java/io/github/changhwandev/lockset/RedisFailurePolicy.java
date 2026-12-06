package io.github.changhwandev.lockset;

/** What to do when the lock store (Redis) cannot be reached. */
public enum RedisFailurePolicy {

    /** Use the global setting (lockset.on-redis-failure), which defaults to FAIL_CLOSED. */
    DEFAULT,

    /** Never proceed without the locks. The method is not invoked and an exception is thrown. */
    FAIL_CLOSED,

    /**
     * Log a warning and invoke the method without locks. Only for work that can tolerate running
     * twice.
     */
    FAIL_OPEN
}
