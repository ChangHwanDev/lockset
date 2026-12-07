package io.github.changhwandev.lockset;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import io.github.changhwandev.lockset.LockSetExceptions.LockSetAcquisitionException;
import io.github.changhwandev.lockset.LockSetExceptions.LockSetUnavailableException;
import org.junit.jupiter.api.Test;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LockSetExecutorTest {

    private final RecordingKeyLockClient client = new RecordingKeyLockClient();

    private final LockSetExecutor executor = new LockSetExecutor(this.client);

    @Test
    void acquiresSortedDistinctKeysAndReleasesInReverseOrder() throws Throwable {
        String result = this.executor.execute(request(false, "b", "a", "b"), () -> {
            this.client.events.add("work");
            return "ok";
        });

        assertThat(result).isEqualTo("ok");
        assertThat(this.client.events).containsExactly("lock:a", "lock:b", "work", "unlock:b", "unlock:a");
    }

    @Test
    void releasesAcquiredLocksAndSkipsActionWhenAnyKeyIsUnavailable() {
        this.client.busy.add("b");

        assertThatThrownBy(() -> this.executor.execute(request(false, "a", "b", "c"), this::work))
                .isInstanceOf(LockSetAcquisitionException.class)
                .satisfies(ex -> assertThat(((LockSetAcquisitionException) ex).getFailedKey()).isEqualTo("b"));

        assertThat(this.client.events).containsExactly("lock:a", "timeout:b", "unlock:a");
    }

    @Test
    void skipsActionByDefaultWhenStoreIsDown() {
        this.client.storeFailsOn = "b";

        assertThatThrownBy(() -> this.executor.execute(request(false, "a", "b"), this::work))
                .isInstanceOf(LockSetUnavailableException.class);

        assertThat(this.client.events).containsExactly("lock:a", "unlock:a");
    }

    @Test
    void runsActionWithoutLocksWhenStoreIsDownAndPolicyIsFailOpen() throws Throwable {
        this.client.storeFailsOn = "b";

        this.executor.execute(request(true, "a", "b"), this::work);

        assertThat(this.client.events).containsExactly("lock:a", "unlock:a", "work");
    }

    @Test
    void releasesLocksWhenActionThrows() {
        assertThatThrownBy(() -> this.executor.execute(request(false, "a"), () -> {
            throw new IllegalStateException("action failed");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(this.client.held).isEmpty();
    }

    @Test
    void releasesAcquiredLocksWhenTheClientFailsUnexpectedly() {
        this.client.breaksOn = "b";

        assertThatThrownBy(() -> this.executor.execute(request(false, "a", "b"), this::work))
                .isInstanceOf(IllegalStateException.class);

        assertThat(this.client.events).containsExactly("lock:a", "unlock:a");
    }

    @Test
    void namesTheKeyItWasWaitingForWhenInterrupted() {
        this.client.interruptedOn = "c";
        try {
            assertThatThrownBy(() -> this.executor.execute(request(false, "a", "b", "c"), this::work))
                    .isInstanceOfSatisfying(LockSetAcquisitionException.class,
                            ex -> assertThat(ex.getFailedKey()).isEqualTo("c"));

            assertThat(this.client.events).containsExactly("lock:a", "lock:b", "unlock:b", "unlock:a");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        }
        finally {
            Thread.interrupted();
        }
    }

    @Test
    void releasesLocksWhenTheActionLeavesTheThreadInterrupted() throws Throwable {
        try {
            this.executor.execute(request(false, "a"), () -> {
                Thread.currentThread().interrupt();
                return null;
            });

            assertThat(this.client.held).isEmpty();
            assertThat(this.client.unlockedWhileInterrupted).isFalse();
            // The interrupt still reaches the caller.
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        }
        finally {
            Thread.interrupted();
        }
    }

    @Test
    void acceptsAWaitTimeTooLongToCountInNanoseconds() throws Throwable {
        LockSetRequest request = new LockSetRequest(List.of("a"), Duration.ofMillis(Long.MAX_VALUE),
                Duration.ZERO, false);

        assertThat(this.executor.execute(request, () -> "ok")).isEqualTo("ok");
    }

    @Test
    void runsActionWithoutLocksWhenThereAreNoKeys() throws Throwable {
        this.executor.execute(request(false), this::work);

        assertThat(this.client.events).containsExactly("work");
    }

    @Test
    void holdsLocksUntilTransactionCompletesWhenCalledInsideTransaction() throws Throwable {
        TransactionSynchronizationManager.initSynchronization();
        try {
            this.executor.execute(request(false, "a"), this::work);
            assertThat(this.client.held).containsExactly("a");

            for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
                synchronization.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
            }
            assertThat(this.client.held).isEmpty();
        }
        finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void laterKeysGetOnlyWhatIsLeftOfTheWaitTime() throws Throwable {
        // The store takes 300ms to hand out "a". That time comes out of the one-second budget.
        this.client.answersAfter.put("a", Duration.ofMillis(300));

        this.executor.execute(request(false, "a", "b"), this::work);

        assertThat(this.client.waits.get("a")).isBetween(Duration.ofMillis(900), Duration.ofSeconds(1));
        assertThat(this.client.waits.get("b")).isLessThan(Duration.ofMillis(800));
    }

    @Test
    void aKeyReachedAfterTheWaitTimeHasRunOutIsNotWaitedFor() throws Throwable {
        this.client.answersAfter.put("a", Duration.ofMillis(300));
        LockSetRequest request = new LockSetRequest(List.of("a", "b"), Duration.ofMillis(100), Duration.ZERO, false);

        this.executor.execute(request, this::work);

        assertThat(this.client.waits.get("b")).isEqualTo(Duration.ZERO);
    }

    @Test
    void reportsEveryRequestedKeyWhenOneCannotBeAcquired() {
        this.client.busy.add("b");

        assertThatThrownBy(() -> this.executor.execute(request(false, "c", "b", "a", "b"), this::work))
                .isInstanceOfSatisfying(LockSetAcquisitionException.class,
                        ex -> assertThat(ex.getKeys()).containsExactly("a", "b", "c"));
    }

    @Test
    void keepsReleasingTheOtherKeysWhenOneReleaseFails() throws Throwable {
        this.client.unlockFailsOn = "b";

        String result = this.executor.execute(request(false, "a", "b", "c"), () -> "ok");

        // The failed release is logged. It does not replace the result of the action.
        assertThat(result).isEqualTo("ok");
        assertThat(this.client.events).containsExactly("lock:a", "lock:b", "lock:c",
                "unlock:c", "unlock-failed:b", "unlock:a");
    }

    @Test
    void aFailedReleaseDoesNotHideTheFailureOfTheAction() {
        this.client.unlockFailsOn = "a";

        assertThatThrownBy(() -> this.executor.execute(request(false, "a"), () -> {
            throw new IllegalStateException("action failed");
        })).isInstanceOf(IllegalStateException.class).hasMessage("action failed");
    }

    @Test
    void handsTheWholeSetToTheClientInOneCallMostRecentKeyFirst() throws Throwable {
        List<List<String>> calls = new ArrayList<>();
        KeyLockClient recording = new RecordingKeyLockClient() {
            @Override
            public Map<String, RuntimeException> unlockAll(List<String> keys) {
                calls.add(keys);
                return super.unlockAll(keys);
            }
        };

        new LockSetExecutor(recording).execute(request(false, "b", "c", "a"), () -> "ok");

        // One call lets the client send the releases together instead of waiting for each in turn.
        assertThat(calls).containsExactly(List.of("c", "b", "a"));
    }

    @Test
    void aClientThatFailsOnTheWholeSetDoesNotHideTheResultOfTheAction() throws Throwable {
        KeyLockClient failing = new RecordingKeyLockClient() {
            @Override
            public Map<String, RuntimeException> unlockAll(List<String> keys) {
                throw new IllegalStateException("release failed");
            }
        };

        assertThat(new LockSetExecutor(failing).execute(request(false, "a", "b"), () -> "ok")).isEqualTo("ok");
    }

    @Test
    void aClientThatReportsNoFailuresAsNullIsTakenToHaveReleasedEverything() throws Throwable {
        KeyLockClient returningNull = new RecordingKeyLockClient() {
            @Override
            public Map<String, RuntimeException> unlockAll(List<String> keys) {
                super.unlockAll(keys);
                return null;
            }
        };

        assertThat(new LockSetExecutor(returningNull).execute(request(false, "a", "b"), () -> "ok")).isEqualTo("ok");
    }

    private Object work() {
        this.client.events.add("work");
        return null;
    }

    private static LockSetRequest request(boolean failOpen, String... keys) {
        return new LockSetRequest(List.of(keys), Duration.ofSeconds(1), Duration.ZERO, failOpen);
    }
}
