package io.github.changhwandev.lockset;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import io.github.changhwandev.lockset.LockSetExceptions.LockSetAcquisitionException;
import io.github.changhwandev.lockset.LockSetExceptions.LockSetUnavailableException;
import org.junit.jupiter.api.Test;

import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LockSetTemplateTest {

    private final RecordingKeyLockClient client = new RecordingKeyLockClient();

    private final LockSetProperties properties = new LockSetProperties();

    private final LockSetTemplate template = new LockSetTemplate(new LockSetExecutor(this.client),
            new LockSetKeyResolver("lockset"), this.properties);

    /** Records "begin", "commit" and "rollback" among the events of the client. */
    private final TransactionTemplate transaction = new TransactionTemplate(
            new RecordingTransactionManager(this.client.events::add));

    @Test
    void locksTheKeysInSortedOrderAroundTheBlock() {
        this.template.on("stock", List.of("B-2", "A-1")).run(() -> this.client.events.add("work"));

        assertThat(this.client.events).containsExactly("lock:lockset:stock:A-1", "lock:lockset:stock:B-2", "work",
                "unlock:lockset:stock:B-2", "unlock:lockset:stock:A-1");
    }

    @Test
    void returnsTheResultOfTheBlock() {
        int left = this.template.on("stock", "A-1").call(() -> 9);

        assertThat(left).isEqualTo(9);
        assertThat(this.client.held).isEmpty();
    }

    @Test
    void takesKeysFromSingleValuesCollectionsAndArraysAlike() {
        this.template.on("stock", "C-3", List.of("B-2"), new long[] {7L}, Set.of("A-1")).run(() -> { });

        assertThat(this.client.events).filteredOn(event -> event.startsWith("lock:")).containsExactly(
                "lock:lockset:stock:7", "lock:lockset:stock:A-1", "lock:lockset:stock:B-2",
                "lock:lockset:stock:C-3");
    }

    @Test
    void locksTheSameKeysAsTheAnnotation() throws NoSuchMethodException {
        LockSetKeyResolver resolver = new LockSetKeyResolver("lockset");
        List<String> fromAnnotation = resolver.resolve(
                Shipping.class.getDeclaredMethod("ship", List.class).getAnnotation(LockSet.class),
                Shipping.class.getDeclaredMethod("ship", List.class), new Object[] {List.of("A-1", "B-2")},
                new Shipping());

        this.template.on("stock", List.of("A-1", "B-2")).run(() -> { });

        assertThat(this.client.held).isEmpty();
        assertThat(this.client.events).filteredOn(event -> event.startsWith("lock:"))
                .containsExactlyElementsOf(fromAnnotation.stream().map(key -> "lock:" + key).toList());
    }

    @Test
    void putsNoNamespaceBeforeTheKeysWhenNoneIsGiven() {
        this.template.onKeys("A-1").run(() -> { });

        assertThat(this.client.events).containsExactly("lock:lockset:A-1", "unlock:lockset:A-1");
    }

    @Test
    void usesTheWaitAndLeaseFromThePropertiesByDefault() {
        this.properties.setWait(Duration.ofSeconds(7));
        this.properties.setLease(Duration.ofSeconds(20));

        this.template.on("stock", "A-1").run(() -> { });

        assertThat(this.client.waits.get("lockset:stock:A-1")).isBetween(Duration.ofSeconds(6), Duration.ofSeconds(7));
        assertThat(this.client.leases.get("lockset:stock:A-1")).isEqualTo(Duration.ofSeconds(20));
    }

    @Test
    void readsThePropertiesAtEachCall() {
        this.template.on("stock", "A-1").run(() -> { });
        this.properties.setLease(Duration.ofSeconds(20));
        this.template.on("stock", "B-2").run(() -> { });

        assertThat(this.client.leases.get("lockset:stock:A-1")).isEqualTo(Duration.ZERO);
        assertThat(this.client.leases.get("lockset:stock:B-2")).isEqualTo(Duration.ofSeconds(20));
    }

    @Test
    void settingsOnTheCallOverrideTheProperties() {
        this.properties.setWait(Duration.ofSeconds(7));
        this.properties.setLease(Duration.ofSeconds(20));

        this.template.on("stock", "A-1")
                .waitTime(Duration.ofMillis(1500))
                .leaseTime(Duration.ofSeconds(4))
                .run(() -> { });

        assertThat(this.client.waits.get("lockset:stock:A-1")).isBetween(Duration.ofSeconds(1), Duration.ofMillis(1500));
        assertThat(this.client.leases.get("lockset:stock:A-1")).isEqualTo(Duration.ofSeconds(4));
    }

    @Test
    void refusesToRunByDefaultWhenTheStoreIsDown() {
        this.client.storeFailsOn = "lockset:stock:A-1";

        assertThatThrownBy(() -> this.template.on("stock", "A-1").run(() -> this.client.events.add("work")))
                .isInstanceOf(LockSetUnavailableException.class);

        assertThat(this.client.events).doesNotContain("work");
    }

    @Test
    void callCanAllowRunningWithoutLocksWhenTheStoreIsDown() {
        this.client.storeFailsOn = "lockset:stock:A-1";

        this.template.on("stock", "A-1").onRedisFailure(RedisFailurePolicy.FAIL_OPEN)
                .run(() -> this.client.events.add("work"));

        assertThat(this.client.events).containsExactly("work");
    }

    @Test
    void callCanForbidRunningWithoutLocksThatThePropertiesAllow() {
        this.properties.setOnRedisFailure(RedisFailurePolicy.FAIL_OPEN);
        this.client.storeFailsOn = "lockset:stock:A-1";

        assertThatThrownBy(() -> this.template.on("stock", "A-1").onRedisFailure(RedisFailurePolicy.FAIL_CLOSED)
                .run(() -> this.client.events.add("work")))
                .isInstanceOf(LockSetUnavailableException.class);
    }

    @Test
    void defaultPolicyOnTheCallFollowsTheProperties() {
        this.properties.setOnRedisFailure(RedisFailurePolicy.FAIL_OPEN);
        this.client.storeFailsOn = "lockset:stock:A-1";

        this.template.on("stock", "A-1").onRedisFailure(RedisFailurePolicy.DEFAULT)
                .run(() -> this.client.events.add("work"));

        assertThat(this.client.events).containsExactly("work");
    }

    @Test
    void rejectsACallInsideATransactionBeforeLockingAnything() {
        assertThatThrownBy(() -> this.transaction.executeWithoutResult(
                status -> this.template.on("stock", "A-1").run(() -> this.client.events.add("work"))))
                .isInstanceOf(IllegalTransactionStateException.class);

        assertThat(this.client.events).containsExactly("begin", "rollback");
    }

    @Test
    void callCanAllowLockingInsideATransactionAndHoldsTheLocksUntilItCommits() {
        this.transaction.executeWithoutResult(status -> this.template.on("stock", "A-1")
                .onExistingTransaction(ExistingTransactionPolicy.ALLOW)
                .run(() -> this.client.events.add("work")));

        assertThat(this.client.events).containsExactly("begin", "lock:lockset:stock:A-1", "work", "commit",
                "unlock:lockset:stock:A-1");
    }

    @Test
    void propertiesCanAllowLockingInsideATransaction() {
        this.properties.setOnExistingTransaction(ExistingTransactionPolicy.ALLOW);

        this.transaction.executeWithoutResult(
                status -> this.template.on("stock", "A-1").run(() -> this.client.events.add("work")));

        assertThat(this.client.events).containsExactly("begin", "lock:lockset:stock:A-1", "work", "commit",
                "unlock:lockset:stock:A-1");
    }

    @Test
    void callCanRejectATransactionThatThePropertiesAllow() {
        this.properties.setOnExistingTransaction(ExistingTransactionPolicy.ALLOW);

        assertThatThrownBy(() -> this.transaction.executeWithoutResult(status -> this.template.on("stock", "A-1")
                .onExistingTransaction(ExistingTransactionPolicy.REJECT)
                .run(() -> this.client.events.add("work"))))
                .isInstanceOf(IllegalTransactionStateException.class);

        assertThat(this.client.events).containsExactly("begin", "rollback");
    }

    @Test
    void doesNotRunTheBlockWhenAKeyIsBusy() {
        this.client.busy.add("lockset:stock:B-2");

        assertThatThrownBy(() -> this.template.on("stock", "A-1", "B-2").run(() -> this.client.events.add("work")))
                .isInstanceOf(LockSetAcquisitionException.class);

        assertThat(this.client.events).containsExactly("lock:lockset:stock:A-1", "timeout:lockset:stock:B-2",
                "unlock:lockset:stock:A-1");
    }

    @Test
    void passesOnWhatTheBlockThrowsAndReleasesTheLocks() {
        IllegalStateException failure = new IllegalStateException("block failed");

        assertThatThrownBy(() -> this.template.on("stock", "A-1").run(() -> {
            throw failure;
        })).isSameAs(failure);

        assertThat(this.client.held).isEmpty();
    }

    @Test
    void passesOnACheckedExceptionThrownWithoutBeingDeclaredUnwrapped() {
        // As a Kotlin lambda or Lombok's @SneakyThrows would throw it.
        IOException failure = new IOException("disk full");

        assertThatThrownBy(() -> this.template.on("stock", "A-1").run(() -> throwUnchecked(failure)))
                .isSameAs(failure);

        assertThat(this.client.held).isEmpty();
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void throwUnchecked(Throwable ex) throws E {
        throw (E) ex;
    }

    @Test
    void rejectsAnEmptyKeyBeforeLockingAnything() {
        assertThatThrownBy(() -> this.template.on("stock", List.of("A-1", " ")).run(() -> { }))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("key argument 1");

        assertThat(this.client.events).isEmpty();
    }

    @Test
    void rejectsAKeyThatKeepsObjectToStringBeforeLockingAnything() {
        assertThatThrownBy(() -> this.template.on("stock", "A-1", new Object()).run(() -> { }))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Object.toString()")
                .hasMessageContaining("key argument 2");

        assertThat(this.client.events).isEmpty();
    }

    @Test
    void rejectsAnIterableThatIsNotACollectionBeforeLockingAnything() {
        assertThatThrownBy(() -> this.template.on("stock", "A-1", Path.of("data", "a.txt")).run(() -> { }))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Iterable")
                .hasMessageContaining("key argument 2");

        assertThat(this.client.events).isEmpty();
    }

    @Test
    void rejectsACallWithoutKeys() {
        assertThatThrownBy(() -> this.template.on("stock"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsANegativeWaitTime() {
        assertThatThrownBy(() -> this.template.on("stock", "A-1").waitTime(Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void anEmptyCollectionRunsTheBlockWithoutLocksAsTheAnnotationDoes() {
        this.template.on("stock", List.of()).run(() -> this.client.events.add("work"));

        assertThat(this.client.events).containsExactly("work");
    }

    @Test
    void templateWithoutLocksOnlyRunsTheBlock() {
        String result = LockSetTemplate.withoutLocks().on("stock", "A-1").call(() -> "ran");

        assertThat(result).isEqualTo("ran");
        assertThat(this.client.events).isEmpty();
    }

    @Test
    void templateWithoutLocksStillChecksTheKeys() {
        assertThatThrownBy(() -> LockSetTemplate.withoutLocks().on("stock", new Object()).run(() -> { }))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Object.toString()");
    }

    /** The method is never invoked. Only its annotation and parameter names are read. */
    static class Shipping {

        @LockSet(keys = "#barcodes", namespace = "stock")
        void ship(List<String> barcodes) {
        }
    }
}
