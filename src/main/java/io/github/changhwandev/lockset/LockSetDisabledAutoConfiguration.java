package io.github.changhwandev.lockset;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * Used when lockset.enabled is false. @LockSet is then not applied, and LockSetTemplate runs its
 * actions without locks, so that code injecting the template still starts and behaves the same
 * way as annotated methods.
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "lockset", name = "enabled", havingValue = "false")
public class LockSetDisabledAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    LockSetTemplate lockSetTemplate() {
        return LockSetTemplate.withoutLocks();
    }
}
