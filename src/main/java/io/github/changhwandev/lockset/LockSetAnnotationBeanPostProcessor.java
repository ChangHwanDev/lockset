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
 */
public class LockSetAnnotationBeanPostProcessor extends AbstractBeanFactoryAwareAdvisingPostProcessor {

    public LockSetAnnotationBeanPostProcessor(LockSetInterceptor interceptor) {
        setBeforeExistingAdvisors(true);
        this.advisor = new DefaultPointcutAdvisor(
                new AnnotationMatchingPointcut(null, LockSet.class, true), interceptor);
    }
}
