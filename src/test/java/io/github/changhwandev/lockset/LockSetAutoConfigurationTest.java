package io.github.changhwandev.lockset;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;

import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LockSetAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(LockSetAutoConfiguration.class))
            .withUserConfiguration(TestConfig.class);

    @Test
    void annotatedMethodRunsWithKeysLockedInSortedOrder() {
        this.runner.run(context -> {
            context.getBean(ShipmentService.class).ship(List.of("B-2", "A-1"));

            assertThat(context.getBean(EventLog.class).entries).containsExactly(
                    "lock:lockset:stock:A-1", "lock:lockset:stock:B-2", "work",
                    "unlock:lockset:stock:B-2", "unlock:lockset:stock:A-1");
        });
    }

    @Test
    void releasesLocksAfterTheMethodsOwnTransactionCommits() {
        this.runner.run(context -> {
            context.getBean(ShipmentService.class).shipInTransaction(List.of("A-1"));

            assertThat(context.getBean(EventLog.class).entries).containsExactly(
                    "lock:lockset:stock:A-1", "begin", "work", "commit", "unlock:lockset:stock:A-1");
        });
    }

    @Test
    void releasesLocksAfterTheSurroundingTransactionCommits() {
        this.runner.run(context -> {
            ShipmentService service = context.getBean(ShipmentService.class);
            new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                    .executeWithoutResult(status -> service.ship(List.of("A-1")));

            assertThat(context.getBean(EventLog.class).entries).containsExactly(
                    "begin", "lock:lockset:stock:A-1", "work", "commit", "unlock:lockset:stock:A-1");
        });
    }

    @Test
    void releasesLocksAfterTheSurroundingTransactionRollsBack() {
        this.runner.run(context -> {
            ShipmentService service = context.getBean(ShipmentService.class);
            TransactionTemplate template = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));

            assertThatThrownBy(() -> template.executeWithoutResult(status -> {
                service.ship(List.of("A-1"));
                throw new IllegalStateException("action failed");
            })).isInstanceOf(IllegalStateException.class);

            assertThat(context.getBean(EventLog.class).entries).containsExactly(
                    "begin", "lock:lockset:stock:A-1", "work", "rollback", "unlock:lockset:stock:A-1");
        });
    }

    @Test
    void doesNotLockWhenDisabledByProperty() {
        this.runner.withPropertyValues("lockset.enabled=false").run(context -> {
            context.getBean(ShipmentService.class).ship(List.of("A-1"));

            assertThat(context.getBean(EventLog.class).entries).containsExactly("work");
        });
    }

    static class EventLog {
        final List<String> entries = new CopyOnWriteArrayList<>();
    }

    public static class ShipmentService {

        private final EventLog log;

        ShipmentService(EventLog log) {
            this.log = log;
        }

        @LockSet(keys = "#barcodes", namespace = "stock")
        public void ship(List<String> barcodes) {
            this.log.entries.add("work");
        }

        @LockSet(keys = "#barcodes", namespace = "stock")
        @Transactional
        public void shipInTransaction(List<String> barcodes) {
            this.log.entries.add("work");
        }
    }

    /** Transaction manager that records the order of transaction boundaries, without a database. */
    static class RecordingTransactionManager extends AbstractPlatformTransactionManager {

        private final EventLog log;

        RecordingTransactionManager(EventLog log) {
            this.log = log;
        }

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            this.log.entries.add("begin");
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            this.log.entries.add("commit");
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            this.log.entries.add("rollback");
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class TestConfig {

        @Bean
        EventLog eventLog() {
            return new EventLog();
        }

        @Bean
        KeyLockClient keyLockClient(EventLog log) {
            return new RecordingKeyLockClient(log.entries);
        }

        @Bean
        RecordingTransactionManager transactionManager(EventLog log) {
            return new RecordingTransactionManager(log);
        }

        @Bean
        ShipmentService shipmentService(EventLog log) {
            return new ShipmentService(log);
        }
    }
}
