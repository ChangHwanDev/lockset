package io.github.changhwandev.lockset;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Holds a lock set around a block of code, for when @LockSet on a whole method is too wide.
 * For example {@code lockSets.on("stock", barcodes).run(() -> deduct(barcodes))}, or with a
 * setting of its own and a result,
 * {@code lockSets.on("stock", barcodes).waitTime(Duration.ofSeconds(1)).call(() -> deduct(barcodes))}.
 *
 * Keys are built as for the annotation: on("stock", barcodes) locks the same keys as
 * {@code @LockSet(namespace = "stock", keys = "#barcodes")}. The wait time, lease time and the two
 * policies come from the lockset properties unless set on the call. Start the transaction inside
 * the block. As with the annotation, a call inside a transaction that has already begun is
 * rejected with IllegalTransactionStateException unless onExistingTransaction allows it, and
 * then the locks are held until that transaction completes.
 */
public class LockSetTemplate {

    private final LockSetExecutor executor;

    private final LockSetKeyResolver keyResolver;

    private final LockSetProperties defaults;

    public LockSetTemplate(LockSetExecutor executor, LockSetKeyResolver keyResolver, LockSetProperties defaults) {
        this.executor = Objects.requireNonNull(executor, "executor");
        this.keyResolver = Objects.requireNonNull(keyResolver, "keyResolver");
        this.defaults = Objects.requireNonNull(defaults, "defaults");
    }

    /**
     * A template that runs every action at once, without taking locks, for example in a test of
     * code that uses the template. The keys are still checked, as they are when lockset.enabled is
     * false.
     */
    public static LockSetTemplate withoutLocks() {
        LockSetProperties defaults = new LockSetProperties();
        return new LockSetTemplate(LockSetExecutor.withoutLocks(), new LockSetKeyResolver(defaults.getKeyPrefix()),
                defaults);
    }

    /**
     * Starts a call that locks the given keys under a namespace.
     *
     * @param namespace placed before each key, as {@code namespace} on the annotation; empty or null for none
     * @param keys      the keys; each one is a single value, or a Collection or array of values. A
     *                  key is the toString() of its value, so a value that keeps Object.toString(),
     *                  and an Iterable that is not a Collection, are rejected with
     *                  IllegalArgumentException. An empty Collection or array adds no key, and with
     *                  no key at all the action runs without locks
     */
    public Locks on(String namespace, Object... keys) {
        Objects.requireNonNull(keys, "keys");
        if (keys.length == 0) {
            throw new IllegalArgumentException("No lock keys given");
        }
        return new Locks(namespace, keys.clone());
    }

    /** Starts a call that locks the given keys without a namespace. */
    public Locks onKeys(Object... keys) {
        return on("", keys);
    }

    /** One call: the keys, the settings that differ from the defaults, and the action. */
    public final class Locks {

        private final String namespace;

        private final Object[] keys;

        private Duration waitTime;

        private Duration leaseTime;

        private RedisFailurePolicy onRedisFailure = RedisFailurePolicy.DEFAULT;

        private ExistingTransactionPolicy onExistingTransaction = ExistingTransactionPolicy.DEFAULT;

        private Locks(String namespace, Object[] keys) {
            this.namespace = namespace;
            this.keys = keys;
        }

        /** Total time allowed for acquiring every key, instead of lockset.wait. */
        public Locks waitTime(Duration waitTime) {
            Objects.requireNonNull(waitTime, "waitTime");
            if (waitTime.isNegative()) {
                throw new IllegalArgumentException("Wait time must not be negative: " + waitTime);
            }
            this.waitTime = waitTime;
            return this;
        }

        /**
         * Lease time, instead of lockset.lease. Zero or negative renews the locks automatically
         * for as long as they are held.
         */
        public Locks leaseTime(Duration leaseTime) {
            this.leaseTime = Objects.requireNonNull(leaseTime, "leaseTime");
            return this;
        }

        /** What to do when Redis cannot be reached, instead of lockset.on-redis-failure. */
        public Locks onRedisFailure(RedisFailurePolicy policy) {
            this.onRedisFailure = Objects.requireNonNull(policy, "policy");
            return this;
        }

        /**
         * What to do when the call is made inside a transaction that has already begun, instead
         * of lockset.on-existing-transaction.
         */
        public Locks onExistingTransaction(ExistingTransactionPolicy policy) {
            this.onExistingTransaction = Objects.requireNonNull(policy, "policy");
            return this;
        }

        /** Runs the action while the locks are held. */
        public void run(Runnable action) {
            Objects.requireNonNull(action, "action");
            call(() -> {
                action.run();
                return null;
            });
        }

        /** Runs the action while the locks are held and returns its result. */
        public <T> T call(Supplier<T> action) {
            Objects.requireNonNull(action, "action");
            List<String> resolved = keyResolver.resolve(this.namespace, this.keys);
            LockSetRequest request = LockSetRequest.of(resolved, this.waitTime, this.leaseTime, this.onRedisFailure,
                    this.onExistingTransaction, defaults);
            try {
                return executor.execute(request, action::get);
            }
            catch (Throwable ex) {
                // Java code cannot throw a checked exception from a Supplier, but Kotlin code and
                // Lombok's @SneakyThrows can. Pass it on unchanged, as the annotation does.
                throw LockSetTemplate.<RuntimeException>rethrow(ex);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> E rethrow(Throwable ex) throws E {
        throw (E) ex;
    }
}
