package io.github.changhwandev.lockset;

import org.springframework.aop.framework.autoproxy.AbstractBeanFactoryAwareAdvisingPostProcessor;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.annotation.AnnotationMatchingPointcut;

/**
 * Applies the lock advice to beans that have @LockSet methods.
 *
 * The advice is placed before (outside) any existing advisors. When the same method also has
 * a transaction, the locks are acquired before the transaction begins and released after it
 * commits.
 *
 * Proxies are always class-based, as Spring Boot makes them for @Transactional. An interface-based
 * proxy could not be injected as the bean's own class, so a bean that implements an interface
 * would fail to inject as soon as @LockSet was added.
 */
public class LockSetAnnotationBeanPostProcessor extends AbstractBeanFactoryAwareAdvisingPostProcessor {

    public LockSetAnnotationBeanPostProcessor(LockSetInterceptor interceptor) {
        setBeforeExistingAdvisors(true);
        setProxyTargetClass(true);
        this.advisor = new DefaultPointcutAdvisor(
                new AnnotationMatchingPointcut(null, LockSet.class, true), interceptor);
    }
}
