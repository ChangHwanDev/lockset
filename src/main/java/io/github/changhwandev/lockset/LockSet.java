package io.github.changhwandev.lockset;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Holds distributed locks on several keys for the duration of the annotated method.
 *
 * Keys are de-duplicated and acquired in sorted order, so two callers never wait on each other
 * while each holds half of the same set. If any key cannot be acquired, the locks already taken
 * are released and the method is not invoked. Locks are released after the transaction
 * completes, because releasing before the commit would let the next caller read uncommitted
 * state.
 *
 * The locks are meant to be taken before the transaction begins, as they are when the same
 * method is @Transactional. A call inside a transaction that has already begun is rejected with
 * IllegalTransactionStateException unless onExistingTransaction allows it.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface LockSet {

    /**
     * SpEL expressions that produce the keys to lock. Each expression evaluates to a single
     * value, or to a Collection or array of values. Examples: "#barcodes", "#order.id".
     *
     * A key is the toString() of its value, so a value that keeps Object.toString(), and an
     * Iterable that is not a Collection, are rejected with IllegalArgumentException. An empty
     * Collection or array adds no key, and with no key at all the method runs without locks.
     */
    String[] keys();

    /** Namespace placed before each key. The final key is key-prefix:namespace:key. */
    String namespace() default "";

    /**
     * Total time (ms) allowed for acquiring every key. A negative value uses the global setting.
     */
    long waitMillis() default -1;

    /**
     * Lease time (ms). A negative value uses the global setting; 0 renews the lock automatically
     * for as long as it is held.
     */
    long leaseMillis() default -1;

    /** What to do when the lock store (Redis) cannot be reached. */
    RedisFailurePolicy onRedisFailure() default RedisFailurePolicy.DEFAULT;

    /**
     * What to do when the method is called inside a transaction that has already begun. A method
     * whose own @Transactional is REQUIRES_NEW or NOT_SUPPORTED is not taken as inside one, since
     * it suspends that transaction before it reads anything.
     */
    ExistingTransactionPolicy onExistingTransaction() default ExistingTransactionPolicy.DEFAULT;
}
