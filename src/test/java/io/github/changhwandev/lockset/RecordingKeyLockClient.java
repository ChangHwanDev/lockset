package io.github.changhwandev.lockset;

import java.time.Duration;
import java.util.List;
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

    /** Whether any key was released while the thread's interrupt flag was set. */
    volatile boolean unlockedWhileInterrupted;

    RecordingKeyLockClient() {
        this(new CopyOnWriteArrayList<>());
    }

    RecordingKeyLockClient(List<String> events) {
        this.events = events;
    }

    @Override
    public boolean tryLock(String key, Duration wait, Duration lease) throws InterruptedException {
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
        this.held.remove(key);
        this.events.add("unlock:" + key);
    }
}
