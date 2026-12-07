package io.github.changhwandev.lockset;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import io.github.changhwandev.lockset.LockSetExceptions.LockStoreException;

/** Test implementation that checks lock ordering without Redis. Records what happened, in order. */
class RecordingKeyLockClient implements KeyLockClient {

    final List<String> events;

    /** Keys held by another caller, which therefore cannot be acquired. */
    final Set<String> busy = ConcurrentHashMap.newKeySet();

    final Set<String> held = ConcurrentHashMap.newKeySet();

    /** Simulates a store failure when this key is requested. */
    volatile String storeFailsOn;

    /** Simulates the caller being interrupted while waiting for this key. */
    volatile String interruptedOn;

    /** Simulates an unexpected failure when this key is requested. */
    volatile String breaksOn;

    /** Simulates a failure when this key is released. */
    volatile String unlockFailsOn;

    /** Whether any key was released while the thread's interrupt flag was set. */
    volatile boolean unlockedWhileInterrupted;

    /** The wait time each key was requested with. */
    final Map<String, Duration> waits = new ConcurrentHashMap<>();

    /** The lease time each key was requested with. */
    final Map<String, Duration> leases = new ConcurrentHashMap<>();

    /** Simulates a store that takes this long to answer for a key. */
    final Map<String, Duration> answersAfter = new ConcurrentHashMap<>();

    RecordingKeyLockClient() {
        this(new CopyOnWriteArrayList<>());
    }

    RecordingKeyLockClient(List<String> events) {
        this.events = events;
    }

    @Override
    public boolean tryLock(String key, Duration wait, Duration lease) throws InterruptedException {
        this.waits.put(key, wait);
        this.leases.put(key, lease);
        Duration delay = this.answersAfter.get(key);
        if (delay != null) {
            Thread.sleep(delay.toMillis());
        }
        if (key.equals(this.storeFailsOn)) {
            throw new LockStoreException("store down", null);
        }
        if (key.equals(this.interruptedOn)) {
            throw new InterruptedException("interrupted while waiting for " + key);
        }
        if (key.equals(this.breaksOn)) {
            throw new IllegalStateException("unexpected failure on " + key);
        }
        if (this.busy.contains(key)) {
            this.events.add("timeout:" + key);
            return false;
        }
        this.held.add(key);
        this.events.add("lock:" + key);
        return true;
    }

    @Override
    public void unlock(String key) {
        if (Thread.currentThread().isInterrupted()) {
            this.unlockedWhileInterrupted = true;
        }
        if (key.equals(this.unlockFailsOn)) {
            this.events.add("unlock-failed:" + key);
            throw new IllegalStateException("release failed on " + key);
        }
        this.held.remove(key);
        this.events.add("unlock:" + key);
    }
}
