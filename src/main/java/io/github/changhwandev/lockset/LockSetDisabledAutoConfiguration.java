package io.github.changhwandev.lockset;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * Used when lockset.enabled is false. The executor it registers takes no locks, so @LockSet
 * methods and LockSetTemplate blocks only run, and no lock store is needed. Everything else is
 * registered by LockSetAutoConfiguration as usual, so keys are still resolved and checked.
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "lockset", name = "enabled", havingValue = "false")
public class LockSetDisabledAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    LockSetExecutor lockSetExecutor() {
        return LockSetExecutor.withoutLocks();
    }
}
