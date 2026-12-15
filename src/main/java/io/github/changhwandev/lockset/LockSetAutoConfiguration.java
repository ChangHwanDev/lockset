package io.github.changhwandev.lockset;

import org.redisson.api.RedissonClient;

import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Role;
import org.springframework.transaction.interceptor.TransactionAttributeSource;

/**
 * Registers the beans that make @LockSet and LockSetTemplate work once the dependency is added.
 *
 * Only the executor depends on lockset.enabled. The one registered here takes the locks, and the
 * one in LockSetDisabledAutoConfiguration takes none. The key resolver, the template and the
 * advice on @LockSet methods are the same either way, so a key that would be rejected is rejected
 * whether or not locks are taken.
 */
@AutoConfiguration
@EnableConfigurationProperties(LockSetProperties.class)
public class LockSetAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    LockSetKeyResolver lockSetKeyResolver(LockSetProperties properties) {
        return new LockSetKeyResolver(properties.getKeyPrefix());
    }

    @Bean
    @ConditionalOnMissingBean
    LockSetTemplate lockSetTemplate(LockSetExecutor executor, LockSetKeyResolver keyResolver,
            LockSetProperties properties) {
        return new LockSetTemplate(executor, keyResolver, properties);
    }

    // Bean post-processors are created before other beans. Keep this method static and fetch
    // the dependencies lazily through ObjectProvider.
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static LockSetAnnotationBeanPostProcessor lockSetAnnotationBeanPostProcessor(
            ObjectProvider<LockSetExecutor> executor, ObjectProvider<LockSetKeyResolver> keyResolver,
            ObjectProvider<LockSetProperties> properties,
            ObjectProvider<TransactionAttributeSource> transactionAttributes) {
        return new LockSetAnnotationBeanPostProcessor(new LockSetInterceptor(executor::getObject,
                keyResolver::getObject, properties::getObject, transactionAttributes::getIfUnique));
    }

    /** The beans that take locks. Left out when lockset.enabled is false. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "lockset", name = "enabled", havingValue = "true", matchIfMissing = true)
    static class LockingConfiguration {

        @Bean
        @ConditionalOnMissingBean
        LockSetExecutor lockSetExecutor(KeyLockClient keyLockClient) {
            return new LockSetExecutor(keyLockClient);
        }

        @Configuration(proxyBeanMethods = false)
        @ConditionalOnClass(RedissonClient.class)
        static class RedissonConfiguration {

            // The RedissonClient is looked up on the first lock request, so this does not depend
            // on the ordering of Redisson's own auto-configuration.
            @Bean
            @ConditionalOnMissingBean(KeyLockClient.class)
            KeyLockClient redissonKeyLockClient(ObjectProvider<RedissonClient> redisson,
                    ListableBeanFactory beanFactory) {
                return new CheckedRedissonKeyLockClient(redisson, beanFactory);
            }
        }
    }

    /**
     * Checks once every bean has been created that a RedissonClient exists. Without the check
     * the application would start, and the first call to a @LockSet method would fail.
     */
    static final class CheckedRedissonKeyLockClient extends RedissonKeyLockClient implements SmartInitializingSingleton {

        private final ListableBeanFactory beanFactory;

        CheckedRedissonKeyLockClient(ObjectProvider<RedissonClient> redisson, ListableBeanFactory beanFactory) {
            super(redisson::getObject);
            this.beanFactory = beanFactory;
        }

        @Override
        public void afterSingletonsInstantiated() {
            // Looked up by name only, so the check does not create the client or connect to Redis.
            if (this.beanFactory.getBeanNamesForType(RedissonClient.class, true, false).length == 0) {
                throw new IllegalStateException("@LockSet needs a RedissonClient bean, and none was found. "
                        + "Define one, register a KeyLockClient bean to use another store, "
                        + "or set lockset.enabled=false.");
            }
        }
    }
}
