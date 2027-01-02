// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.guestnetwork;

import java.util.Arrays;
import java.util.concurrent.Executor;

/** Per-generation cancellation hooks; stale workers cannot replace a newer run's hook. */
final class CancelRegistry {
    private final Object lock = new Object();
    private final Runnable[] hooks;
    private final boolean[] closed;
    private final Executor cleanup;
    private int generation;

    CancelRegistry(int slots, Executor cleanup) {
        hooks = new Runnable[slots];
        closed = new boolean[slots];
        this.cleanup = cleanup;
    }

    int generation() {
        synchronized (lock) {
            return generation;
        }
    }

    boolean current(int index, int candidate) {
        synchronized (lock) {
            return generation == candidate && !closed[index];
        }
    }

    /** Detach the old hooks before dispatching potentially blocking socket closes. */
    int cancelAndNext() {
        Runnable[] copy;
        int next;
        synchronized (lock) {
            generation++;
            next = generation;
            copy = hooks.clone();
            Arrays.fill(hooks, null);
            Arrays.fill(closed, false);
        }
        for (Runnable hook : copy) dispatch(hook);
        return next;
    }

    boolean watch(int index, int current, Runnable cancel) {
        synchronized (lock) {
            if (generation != current || closed[index]) return false;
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
            closed[index] = true;
            hook = hooks[index];
            hooks[index] = null;
        }
        dispatch(hook);
    }

    private void dispatch(Runnable hook) {
        if (hook == null) return;
        cleanup.execute(() -> {
            try {
                hook.run();
            } catch (RuntimeException ignored) {
                // The worker also closes its resources in finally. An error during
                // cancellation must not prevent the other sockets from closing.
            }
        });
    }
}
