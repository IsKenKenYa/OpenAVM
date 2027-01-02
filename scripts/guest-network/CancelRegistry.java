// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.guestnetwork;

/** Per-generation cancellation hooks; stale workers cannot replace a newer run's hook. */
final class CancelRegistry {
    private final Object lock = new Object();
    private final Runnable[] hooks;
    private int generation;

    CancelRegistry(int slots) {
        hooks = new Runnable[slots];
    }

    int generation() {
        synchronized (lock) {
            return generation;
        }
    }

    boolean current(int candidate) {
        synchronized (lock) {
            return generation == candidate;
        }
    }

    int nextGeneration() {
        synchronized (lock) {
            generation++;
            for (int i = 0; i < hooks.length; i++) hooks[i] = null;
            return generation;
        }
    }

    /** Advance, clear hooks, and run the previous generation's hooks outside the lock. */
    int cancelAndNext() {
        Runnable[] copy;
        int next;
        synchronized (lock) {
            generation++;
            next = generation;
            copy = hooks.clone();
            for (int i = 0; i < hooks.length; i++) hooks[i] = null;
        }
        for (Runnable hook : copy) if (hook != null) hook.run();
        return next;
    }

    boolean watch(int index, int current, Runnable cancel) {
        synchronized (lock) {
            if (generation != current) return false;
            hooks[index] = cancel;
            return true;
        }
    }

    void unwatch(int index, int current, Runnable cancel) {
        synchronized (lock) {
            if (generation == current && hooks[index] == cancel) hooks[index] = null;
        }
    }

    void cancel(int index) {
        Runnable hook;
        synchronized (lock) {
            hook = hooks[index];
            hooks[index] = null;
        }
        if (hook != null) hook.run();
    }
}
