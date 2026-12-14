package io.github.changhwandev.lockset;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;

import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;

import org.springframework.aop.support.AopUtils;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.util.function.SingletonSupplier;

/** Wraps calls to @LockSet methods in a lock set. */
public class LockSetInterceptor implements MethodInterceptor {

    // The bean post-processor is created early, so the executor and settings are looked up on
    // the first call.
    private final Supplier<LockSetExecutor> executor;

    private final Supplier<LockSetKeyResolver> keyResolver;

    private final Supplier<LockSetProperties> properties;

    public LockSetInterceptor(Supplier<LockSetExecutor> executor, Supplier<LockSetKeyResolver> keyResolver,
            Supplier<LockSetProperties> properties) {
        this.executor = SingletonSupplier.of(executor);
        this.keyResolver = SingletonSupplier.of(keyResolver);
        this.properties = SingletonSupplier.of(properties);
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
        return this.executor.get().execute(request, invocation::proceed);
    }
}
