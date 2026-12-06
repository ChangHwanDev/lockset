package io.github.changhwandev.lockset;

import org.redisson.api.RedissonClient;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Role;

/** Registers the beans that make @LockSet work once the dependency is added. */
@AutoConfiguration
@ConditionalOnProperty(prefix = "lockset", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(LockSetProperties.class)
public class LockSetAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    LockSetKeyResolver lockSetKeyResolver(LockSetProperties properties) {
        return new LockSetKeyResolver(properties.getKeyPrefix());
    }

    @Bean
    @ConditionalOnMissingBean
    LockSetExecutor lockSetExecutor(KeyLockClient keyLockClient) {
        return new LockSetExecutor(keyLockClient);
    }

    // Bean post-processors are created before other beans. Keep this method static and fetch
    // the dependencies lazily through ObjectProvider.
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static LockSetAnnotationBeanPostProcessor lockSetAnnotationBeanPostProcessor(
            ObjectProvider<LockSetExecutor> executor, ObjectProvider<LockSetKeyResolver> keyResolver,
            ObjectProvider<LockSetProperties> properties) {
        return new LockSetAnnotationBeanPostProcessor(
                new LockSetInterceptor(executor::getObject, keyResolver::getObject, properties::getObject));
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(RedissonClient.class)
    static class RedissonConfiguration {

        // The RedissonClient is looked up on the first lock request, so this does not depend on
        // the ordering of Redisson's own auto-configuration.
        @Bean
        @ConditionalOnMissingBean(KeyLockClient.class)
        KeyLockClient redissonKeyLockClient(ObjectProvider<RedissonClient> redisson) {
            return new RedissonKeyLockClient(redisson::getObject);
        }
    }
}
