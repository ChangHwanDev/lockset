package io.github.changhwandev.lockset;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;

import org.springframework.aop.support.AopUtils;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.interceptor.TransactionAttribute;
import org.springframework.transaction.interceptor.TransactionAttributeSource;
import org.springframework.util.function.SingletonSupplier;

/** Wraps calls to @LockSet methods in a lock set. */
public class LockSetInterceptor implements MethodInterceptor {

    // The bean post-processor is created early, so the executor and settings are looked up on
    // the first call.
    private final Supplier<LockSetExecutor> executor;

    private final Supplier<LockSetKeyResolver> keyResolver;

    private final Supplier<LockSetProperties> properties;

    private final Supplier<Optional<TransactionAttributeSource>> transactionAttributes;

    /** An interceptor that does not look at the @Transactional settings of the methods. */
    public LockSetInterceptor(Supplier<LockSetExecutor> executor, Supplier<LockSetKeyResolver> keyResolver,
            Supplier<LockSetProperties> properties) {
        this(executor, keyResolver, properties, () -> null);
    }

    /**
     * @param transactionAttributes the source that the application's transaction advice reads,
     *                              or a supplier of null when there is none. It tells whether a
     *                              method begins a new transaction of its own
     */
    public LockSetInterceptor(Supplier<LockSetExecutor> executor, Supplier<LockSetKeyResolver> keyResolver,
            Supplier<LockSetProperties> properties, Supplier<TransactionAttributeSource> transactionAttributes) {
        this.executor = SingletonSupplier.of(executor);
        this.keyResolver = SingletonSupplier.of(keyResolver);
        this.properties = SingletonSupplier.of(properties);
        this.transactionAttributes = SingletonSupplier.of(() -> Optional.ofNullable(transactionAttributes.get()));
    }

    @Override
    public Object invoke(MethodInvocation invocation) throws Throwable {
        Object target = invocation.getThis();
        Class<?> targetClass = (target != null ? AopUtils.getTargetClass(target) : null);
        Method method = AopUtils.getMostSpecificMethod(invocation.getMethod(), targetClass);
        LockSet lockSet = AnnotatedElementUtils.findMergedAnnotation(method, LockSet.class);
        if (lockSet == null) {
            return invocation.proceed();
        }
        List<String> keys = this.keyResolver.get().resolve(lockSet, method, invocation.getArguments(), target);
        // A negative value on the annotation means it was left unset.
        Duration wait = (lockSet.waitMillis() >= 0 ? Duration.ofMillis(lockSet.waitMillis()) : null);
        Duration lease = (lockSet.leaseMillis() >= 0 ? Duration.ofMillis(lockSet.leaseMillis()) : null);
        LockSetRequest request = LockSetRequest.of(keys, wait, lease, lockSet.onRedisFailure(),
                lockSet.onExistingTransaction(), this.properties.get());
        return this.executor.get().execute(request, invocation::proceed, suspendsTheCallersTransaction(method, targetClass));
    }

    /**
     * Whether the method's own @Transactional suspends the transaction of its caller. The locks
     * are taken before the transaction advice runs, so such a method reads nothing from before
     * them, even when it is called inside another transaction.
     */
    private boolean suspendsTheCallersTransaction(Method method, Class<?> targetClass) {
        TransactionAttributeSource source = this.transactionAttributes.get().orElse(null);
        if (source == null) {
            // No transaction advice in the application, so the method begins no transaction.
            return false;
        }
        TransactionAttribute attribute = source.getTransactionAttribute(method, targetClass);
        if (attribute == null) {
            return false;
        }
        int propagation = attribute.getPropagationBehavior();
        return propagation == TransactionDefinition.PROPAGATION_REQUIRES_NEW
                || propagation == TransactionDefinition.PROPAGATION_NOT_SUPPORTED;
    }
}
