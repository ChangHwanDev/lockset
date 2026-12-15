package io.github.changhwandev.lockset;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import io.github.changhwandev.lockset.LockSetExceptions.LockSetUnavailableException;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;

import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LockSetAutoConfigurationTest {

    /** The key that ship(List.of("A-1")) locks with the default prefix. */
    private static final String KEY = "lockset:stock:A-1";

    /** The auto-configurations alone, with no bean of the application. */
    private final ApplicationContextRunner bare = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(LockSetAutoConfiguration.class, LockSetDisabledAutoConfiguration.class));

    private final ApplicationContextRunner runner = this.bare.withUserConfiguration(TestConfig.class);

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
                    .executeWithoutResult(status -> service.shipInsideATransaction(List.of("A-1")));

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
                service.shipInsideATransaction(List.of("A-1"));
                throw new IllegalStateException("action failed");
            })).isInstanceOf(IllegalStateException.class);

            assertThat(context.getBean(EventLog.class).entries).containsExactly(
                    "begin", "lock:lockset:stock:A-1", "work", "rollback", "unlock:lockset:stock:A-1");
        });
    }

    @Test
    void rejectsAMethodCalledInsideATransactionThatHasAlreadyBegun() {
        this.runner.run(context -> {
            ShipmentService service = context.getBean(ShipmentService.class);
            TransactionTemplate template = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));

            assertThatThrownBy(() -> template.executeWithoutResult(status -> service.ship(List.of("A-1"))))
                    .isInstanceOf(IllegalTransactionStateException.class)
                    .hasMessageContaining("already begun");

            assertThat(context.getBean(EventLog.class).entries).containsExactly("begin", "rollback");
        });
    }

    @Test
    void rejectsAMethodWithItsOwnTransactionCalledInsideAnother() {
        this.runner.run(context -> {
            ShipmentService service = context.getBean(ShipmentService.class);
            TransactionTemplate template = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));

            // The method would join the transaction of its caller, which began before the locks.
            assertThatThrownBy(() -> template.executeWithoutResult(status -> service.shipInTransaction(List.of("A-1"))))
                    .isInstanceOf(IllegalTransactionStateException.class);

            assertThat(context.getBean(EventLog.class).entries).containsExactly("begin", "rollback");
        });
    }

    @Test
    void propertyCanAllowLockingInsideATransaction() {
        this.runner.withPropertyValues("lockset.on-existing-transaction=allow").run(context -> {
            ShipmentService service = context.getBean(ShipmentService.class);
            new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                    .executeWithoutResult(status -> service.ship(List.of("A-1")));

            assertThat(context.getBean(EventLog.class).entries).containsExactly(
                    "begin", "lock:lockset:stock:A-1", "work", "commit", "unlock:lockset:stock:A-1");
        });
    }

    @Test
    void annotationCanRejectATransactionThatThePropertyAllows() {
        this.runner.withPropertyValues("lockset.on-existing-transaction=allow").run(context -> {
            ShipmentService service = context.getBean(ShipmentService.class);
            TransactionTemplate template = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));

            assertThatThrownBy(() -> template.executeWithoutResult(
                    status -> service.shipOnlyOutsideATransaction(List.of("A-1"))))
                    .isInstanceOf(IllegalTransactionStateException.class);

            assertThat(context.getBean(EventLog.class).entries).containsExactly("begin", "rollback");
        });
    }

    @Test
    void aMethodWithANewTransactionOfItsOwnCanBeCalledInsideAnother() {
        this.runner.run(context -> {
            ShipmentService service = context.getBean(ShipmentService.class);
            // REQUIRES_NEW begins after the locks, so it reads nothing from before them.
            new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                    .executeWithoutResult(status -> service.shipInANewTransaction(List.of("A-1")));

            // Its own transaction has committed when it returns, so the locks need not wait for the outer one.
            assertThat(context.getBean(EventLog.class).entries).containsExactly(
                    "begin", "lock:lockset:stock:A-1", "begin", "work", "commit", "unlock:lockset:stock:A-1",
                    "commit");
        });
    }

    @Test
    void aMethodThatSuspendsTheTransactionCanBeCalledInsideOne() {
        this.runner.run(context -> {
            ShipmentService service = context.getBean(ShipmentService.class);
            new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                    .executeWithoutResult(status -> service.shipWithoutATransaction(List.of("A-1")));

            assertThat(context.getBean(EventLog.class).entries).containsExactly(
                    "begin", "lock:lockset:stock:A-1", "work", "unlock:lockset:stock:A-1", "commit");
        });
    }

    @Test
    void aListenerAfterTheCommitCanLock() {
        this.runner.run(context -> {
            new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                    .executeWithoutResult(status -> context.publishEvent(new ShippedAfterCommit(List.of("A-1"))));

            // The transaction has committed, so nothing it read can be older than the locks.
            assertThat(context.getBean(EventLog.class).entries).containsExactly(
                    "begin", "commit", "lock:lockset:stock:A-1", "work", "unlock:lockset:stock:A-1");
        });
    }

    @Test
    void aListenerAfterTheCommitCanLockInANewTransaction() {
        this.runner.run(context -> {
            new TransactionTemplate(context.getBean(PlatformTransactionManager.class)).executeWithoutResult(
                    status -> context.publishEvent(new ShippedAfterCommitInANewTransaction(List.of("A-1"))));

            assertThat(context.getBean(EventLog.class).entries).containsExactly(
                    "begin", "commit", "lock:lockset:stock:A-1", "begin", "work", "commit",
                    "unlock:lockset:stock:A-1");
        });
    }

    @Test
    void aPlainAfterCommitCallbackIsStillTakenAsInsideTheTransaction() {
        this.runner.run(context -> {
            ShipmentService service = context.getBean(ShipmentService.class);
            // Spring gives no sign there that the commit is done; the listeners run later, in afterCompletion.
            assertThatThrownBy(() -> new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                    .executeWithoutResult(status -> TransactionSynchronizationManager.registerSynchronization(
                            new TransactionSynchronization() {
                                @Override
                                public void afterCommit() {
                                    service.ship(List.of("A-1"));
                                }
                            })))
                    .isInstanceOf(IllegalTransactionStateException.class);

            assertThat(context.getBean(EventLog.class).entries).containsExactly("begin", "commit");
        });
    }

    @Test
    void aListenerAfterTheCompletionCanLock() {
        this.runner.run(context -> {
            new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                    .executeWithoutResult(status -> context.publishEvent(new ShippedAfterCompletion(List.of("A-1"))));

            assertThat(context.getBean(EventLog.class).entries).containsExactly(
                    "begin", "commit", "lock:lockset:stock:A-1", "work", "unlock:lockset:stock:A-1");
        });
    }

    @Test
    void doesNotLockWhenDisabledByProperty() {
        this.runner.withPropertyValues("lockset.enabled=false").run(context -> {
            context.getBean(ShipmentService.class).ship(List.of("A-1"));

            assertThat(context.getBean(EventLog.class).entries).containsExactly("work");
        });
    }

    @Test
    void stillChecksTheKeysWhenDisabledByProperty() {
        // So that a test running without locks finds a key that would fail once they are on.
        this.runner.withPropertyValues("lockset.enabled=false").run(context -> {
            ShipmentService service = context.getBean(ShipmentService.class);
            LockSetTemplate lockSets = context.getBean(LockSetTemplate.class);

            assertThatThrownBy(() -> service.ship(List.of(" ")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Lock key is empty");
            assertThatThrownBy(() -> lockSets.on("stock", new Object()).run(() -> { }))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Object.toString()");

            assertThat(context.getBean(EventLog.class).entries).isEmpty();
        });
    }

    @Test
    void doesNotRejectATransactionWhenDisabledByProperty() {
        // Without locks there is nothing for the transaction to have begun ahead of.
        this.runner.withPropertyValues("lockset.enabled=false").run(context -> {
            ShipmentService service = context.getBean(ShipmentService.class);
            new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                    .executeWithoutResult(status -> service.ship(List.of("A-1")));

            assertThat(context.getBean(EventLog.class).entries).containsExactly("begin", "work", "commit");
        });
    }

    @Test
    void executorCanStillBeInjectedWhenDisabledByProperty() {
        this.runner.withPropertyValues("lockset.enabled=false").run(context -> {
            EventLog log = context.getBean(EventLog.class);
            LockSetRequest request = new LockSetRequest(List.of(KEY), Duration.ofSeconds(1), Duration.ZERO, false);

            context.getBean(LockSetExecutor.class).execute(request, () -> log.entries.add("work"));

            assertThat(log.entries).containsExactly("work");
        });
    }

    @Test
    void refusesToStartWithANegativeWait() {
        this.runner.withPropertyValues("lockset.wait=-1s").run(context -> assertThat(context).getFailure()
                .rootCause().hasMessageContaining("lockset.wait must not be negative"));
    }

    @Test
    void templateLocksTheSameKeysAsTheAnnotation() {
        this.runner.withPropertyValues("lockset.key-prefix=warehouse").run(context -> {
            EventLog log = context.getBean(EventLog.class);
            context.getBean(ShipmentService.class).ship(List.of("A-1"));
            List<String> byAnnotation = List.copyOf(log.entries);
            log.entries.clear();

            context.getBean(LockSetTemplate.class).on("stock", List.of("A-1")).run(() -> log.entries.add("work"));

            assertThat(log.entries).containsExactlyElementsOf(byAnnotation)
                    .containsExactly("lock:warehouse:stock:A-1", "work", "unlock:warehouse:stock:A-1");
        });
    }

    @Test
    void templateCanStartATransactionInsideTheLocks() {
        this.runner.run(context -> {
            EventLog log = context.getBean(EventLog.class);
            TransactionTemplate transaction = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));

            context.getBean(LockSetTemplate.class).on("stock", "A-1")
                    .run(() -> transaction.executeWithoutResult(status -> log.entries.add("work")));

            assertThat(log.entries).containsExactly(
                    "lock:lockset:stock:A-1", "begin", "work", "commit", "unlock:lockset:stock:A-1");
        });
    }

    @Test
    void templateInsideATransactionHoldsTheLocksUntilItCommits() {
        this.runner.run(context -> {
            EventLog log = context.getBean(EventLog.class);
            LockSetTemplate lockSets = context.getBean(LockSetTemplate.class);

            new TransactionTemplate(context.getBean(PlatformTransactionManager.class)).executeWithoutResult(
                    status -> lockSets.on("stock", "A-1").onExistingTransaction(ExistingTransactionPolicy.ALLOW)
                            .run(() -> log.entries.add("work")));

            assertThat(log.entries).containsExactly(
                    "begin", "lock:lockset:stock:A-1", "work", "commit", "unlock:lockset:stock:A-1");
        });
    }

    @Test
    void templateRunsWithoutLocksWhenDisabledByProperty() {
        this.runner.withPropertyValues("lockset.enabled=false").run(context -> {
            EventLog log = context.getBean(EventLog.class);

            context.getBean(LockSetTemplate.class).on("stock", "A-1").run(() -> log.entries.add("work"));

            assertThat(log.entries).containsExactly("work");
        });
    }

    @Test
    void keepsATemplateThatTheApplicationRegistered() {
        LockSetTemplate own = LockSetTemplate.withoutLocks();
        this.runner.withBean(LockSetTemplate.class, () -> own)
                .run(context -> assertThat(context.getBean(LockSetTemplate.class)).isSameAs(own));
        this.runner.withPropertyValues("lockset.enabled=false").withBean(LockSetTemplate.class, () -> own)
                .run(context -> assertThat(context.getBean(LockSetTemplate.class)).isSameAs(own));
    }

    @Test
    void locksWhenTheBeanIsCalledThroughItsInterface() {
        this.runner.run(context -> {
            context.getBean(Warehouse.class).receive(List.of("B-2", "A-1"));

            assertThat(context.getBean(EventLog.class).entries).containsExactly(
                    "lock:lockset:stock:A-1", "lock:lockset:stock:B-2", "work",
                    "unlock:lockset:stock:B-2", "unlock:lockset:stock:A-1");
        });
    }

    @Test
    void aBeanThatImplementsAnInterfaceCanStillBeInjectedAsItsOwnClass() {
        this.runner.run(context -> {
            // DefaultWarehouse has @LockSet and no @Transactional, so only lockset proxies it.
            context.getBean(DefaultWarehouse.class).receive(List.of("A-1"));

            assertThat(context.getBean(EventLog.class).entries).containsExactly(
                    "lock:lockset:stock:A-1", "work", "unlock:lockset:stock:A-1");
        });
    }

    @Test
    void refusesToStartWithoutARedissonClient() {
        this.bare.run(context -> assertThat(context).getFailure().isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("RedissonClient"));
    }

    @Test
    void startsWithoutConnectingWhenARedissonClientIsDefined() {
        this.bare
                .withBean(RedissonClient.class, () -> {
                    throw new AssertionError("the check must not create the client");
                }, definition -> definition.setLazyInit(true))
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void startsWithoutARedissonClientWhenAnotherKeyLockClientIsRegistered() {
        this.bare.withBean(KeyLockClient.class, RecordingKeyLockClient::new)
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void startsWithoutARedissonClientWhenDisabled() {
        this.bare.withPropertyValues("lockset.enabled=false")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void leavesMethodsWithoutTheAnnotationAlone() {
        this.runner.run(context -> {
            context.getBean(ShipmentService.class).count();

            assertThat(context.getBean(EventLog.class).entries).containsExactly("work");
        });
    }

    @Test
    void waitsThreeSecondsAndRenewsAutomaticallyWhenNothingIsConfigured() {
        this.runner.run(context -> {
            context.getBean(ShipmentService.class).ship(List.of("A-1"));

            RecordingKeyLockClient client = context.getBean(RecordingKeyLockClient.class);
            // The client is given what is left of the wait time, which is a little under the setting.
            assertThat(client.waits.get(KEY)).isBetween(Duration.ofSeconds(2), Duration.ofSeconds(3));
            assertThat(client.leases.get(KEY)).isEqualTo(Duration.ZERO);
        });
    }

    @Test
    void takesTheWaitAndLeaseFromTheProperties() {
        this.runner.withPropertyValues("lockset.wait=7s", "lockset.lease=20s").run(context -> {
            context.getBean(ShipmentService.class).ship(List.of("A-1"));

            RecordingKeyLockClient client = context.getBean(RecordingKeyLockClient.class);
            assertThat(client.waits.get(KEY)).isBetween(Duration.ofSeconds(6), Duration.ofSeconds(7));
            assertThat(client.leases.get(KEY)).isEqualTo(Duration.ofSeconds(20));
        });
    }

    @Test
    void annotationOverridesTheWaitAndLeaseFromTheProperties() {
        this.runner.withPropertyValues("lockset.wait=7s", "lockset.lease=20s").run(context -> {
            context.getBean(ShipmentService.class).shipWithItsOwnTimes(List.of("A-1"));

            RecordingKeyLockClient client = context.getBean(RecordingKeyLockClient.class);
            assertThat(client.waits.get(KEY)).isBetween(Duration.ofMillis(1000), Duration.ofMillis(1500));
            assertThat(client.leases.get(KEY)).isEqualTo(Duration.ofMillis(4000));
        });
    }

    @Test
    void zeroOnTheAnnotationIsUsedAsItIsInsteadOfTheProperties() {
        this.runner.withPropertyValues("lockset.wait=7s", "lockset.lease=20s").run(context -> {
            context.getBean(ShipmentService.class).shipWithoutWaiting(List.of("A-1"));

            RecordingKeyLockClient client = context.getBean(RecordingKeyLockClient.class);
            assertThat(client.waits.get(KEY)).isEqualTo(Duration.ZERO);
            assertThat(client.leases.get(KEY)).isEqualTo(Duration.ZERO);
        });
    }

    @Test
    void putsTheConfiguredPrefixBeforeEveryKey() {
        this.runner.withPropertyValues("lockset.key-prefix=warehouse").run(context -> {
            context.getBean(ShipmentService.class).ship(List.of("A-1"));

            assertThat(context.getBean(EventLog.class).entries).containsExactly(
                    "lock:warehouse:stock:A-1", "work", "unlock:warehouse:stock:A-1");
        });
    }

    @Test
    void refusesToRunByDefaultWhenTheStoreIsDown() {
        this.runner.run(context -> {
            context.getBean(RecordingKeyLockClient.class).storeFailsOn = KEY;
            ShipmentService service = context.getBean(ShipmentService.class);

            assertThatThrownBy(() -> service.ship(List.of("A-1"))).isInstanceOf(LockSetUnavailableException.class);

            assertThat(context.getBean(EventLog.class).entries).isEmpty();
        });
    }

    @Test
    void runsWithoutLocksWhenThePropertyAllowsIt() {
        this.runner.withPropertyValues("lockset.on-redis-failure=fail-open").run(context -> {
            context.getBean(RecordingKeyLockClient.class).storeFailsOn = KEY;

            context.getBean(ShipmentService.class).ship(List.of("A-1"));

            assertThat(context.getBean(EventLog.class).entries).containsExactly("work");
        });
    }

    @Test
    void annotationCanAllowRunningWithoutLocks() {
        this.runner.run(context -> {
            context.getBean(RecordingKeyLockClient.class).storeFailsOn = KEY;

            context.getBean(ShipmentService.class).shipEvenWithoutLocks(List.of("A-1"));

            assertThat(context.getBean(EventLog.class).entries).containsExactly("work");
        });
    }

    @Test
    void annotationCanForbidRunningWithoutLocks() {
        this.runner.withPropertyValues("lockset.on-redis-failure=fail-open").run(context -> {
            context.getBean(RecordingKeyLockClient.class).storeFailsOn = KEY;
            ShipmentService service = context.getBean(ShipmentService.class);

            assertThatThrownBy(() -> service.shipOnlyWithLocks(List.of("A-1")))
                    .isInstanceOf(LockSetUnavailableException.class);

            assertThat(context.getBean(EventLog.class).entries).isEmpty();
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

        @LockSet(keys = "#barcodes", namespace = "stock")
        @Transactional(propagation = Propagation.REQUIRES_NEW)
        public void shipInANewTransaction(List<String> barcodes) {
            this.log.entries.add("work");
        }

        @LockSet(keys = "#barcodes", namespace = "stock")
        @Transactional(propagation = Propagation.NOT_SUPPORTED)
        public void shipWithoutATransaction(List<String> barcodes) {
            this.log.entries.add("work");
        }

        @LockSet(keys = "#barcodes", namespace = "stock", waitMillis = 1500, leaseMillis = 4000)
        public void shipWithItsOwnTimes(List<String> barcodes) {
            this.log.entries.add("work");
        }

        @LockSet(keys = "#barcodes", namespace = "stock", waitMillis = 0, leaseMillis = 0)
        public void shipWithoutWaiting(List<String> barcodes) {
            this.log.entries.add("work");
        }

        @LockSet(keys = "#barcodes", namespace = "stock", onRedisFailure = RedisFailurePolicy.FAIL_OPEN)
        public void shipEvenWithoutLocks(List<String> barcodes) {
            this.log.entries.add("work");
        }

        @LockSet(keys = "#barcodes", namespace = "stock", onRedisFailure = RedisFailurePolicy.FAIL_CLOSED)
        public void shipOnlyWithLocks(List<String> barcodes) {
            this.log.entries.add("work");
        }

        @LockSet(keys = "#barcodes", namespace = "stock", onExistingTransaction = ExistingTransactionPolicy.ALLOW)
        public void shipInsideATransaction(List<String> barcodes) {
            this.log.entries.add("work");
        }

        @LockSet(keys = "#barcodes", namespace = "stock", onExistingTransaction = ExistingTransactionPolicy.REJECT)
        public void shipOnlyOutsideATransaction(List<String> barcodes) {
            this.log.entries.add("work");
        }

        public void count() {
            this.log.entries.add("work");
        }
    }

    record ShippedAfterCommit(List<String> barcodes) {
    }

    record ShippedAfterCommitInANewTransaction(List<String> barcodes) {
    }

    record ShippedAfterCompletion(List<String> barcodes) {
    }

    /** Locks after the transaction that published the event, as the Spring documentation suggests. */
    public static class ShipmentListener {

        private final ShipmentService service;

        private final EventLog log;

        ShipmentListener(ShipmentService service, EventLog log) {
            this.service = service;
            this.log = log;
        }

        @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
        public void afterCommit(ShippedAfterCommit event) {
            record(() -> this.service.ship(event.barcodes()));
        }

        @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
        public void afterCommitInANewTransaction(ShippedAfterCommitInANewTransaction event) {
            record(() -> this.service.shipInANewTransaction(event.barcodes()));
        }

        @TransactionalEventListener(phase = TransactionPhase.AFTER_COMPLETION)
        public void afterCompletion(ShippedAfterCompletion event) {
            record(() -> this.service.ship(event.barcodes()));
        }

        /** Spring may only log what a listener throws, so the log records it as well. */
        private void record(Runnable call) {
            try {
                call.run();
            }
            catch (RuntimeException ex) {
                this.log.entries.add("failed:" + ex.getClass().getSimpleName());
                throw ex;
            }
        }
    }

    public interface Warehouse {

        void receive(List<String> barcodes);
    }

    /** The annotation is on the implementation, and callers hold the interface. */
    public static class DefaultWarehouse implements Warehouse {

        private final EventLog log;

        DefaultWarehouse(EventLog log) {
            this.log = log;
        }

        @Override
        @LockSet(keys = "#barcodes", namespace = "stock")
        public void receive(List<String> barcodes) {
            this.log.entries.add("work");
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
        RecordingKeyLockClient keyLockClient(EventLog log) {
            return new RecordingKeyLockClient(log.entries);
        }

        @Bean
        RecordingTransactionManager transactionManager(EventLog log) {
            return new RecordingTransactionManager(log.entries::add);
        }

        @Bean
        ShipmentService shipmentService(EventLog log) {
            return new ShipmentService(log);
        }

        @Bean
        ShipmentListener shipmentListener(ShipmentService service, EventLog log) {
            return new ShipmentListener(service, log);
        }

        @Bean
        Warehouse warehouse(EventLog log) {
            return new DefaultWarehouse(log);
        }
    }
}
