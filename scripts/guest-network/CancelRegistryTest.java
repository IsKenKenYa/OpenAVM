// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.guestnetwork;

import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicInteger;

/** Offline fixtures only. This class is never packaged in the Guest APK. */
public final class CancelRegistryTest {
    public static void main(String[] args) {
        ArrayDeque<Runnable> queued = new ArrayDeque<>();
        CancelRegistry registry = new CancelRegistry(2, queued::addLast);
        AtomicInteger oldCalls = new AtomicInteger();
        AtomicInteger freshCalls = new AtomicInteger();
        Runnable oldHook = oldCalls::incrementAndGet;
        Runnable freshHook = freshCalls::incrementAndGet;

        int first = registry.cancelAndNext();
        if (!registry.watch(0, first, oldHook)) throw new AssertionError("old watch");
        registry.watch(1, first, () -> { throw new IllegalStateException("cleanup failure"); });
        int second = registry.cancelAndNext();
        if (oldCalls.get() != 0 || queued.size() != 2) throw new AssertionError("inline cleanup");
        if (registry.watch(0, first, oldHook)) throw new AssertionError("stale watch accepted");
        if (!registry.watch(0, second, freshHook)) throw new AssertionError("fresh watch");
        while (!queued.isEmpty()) queued.removeFirst().run();
        if (oldCalls.get() != 1 || freshCalls.get() != 0) throw new AssertionError("stale cleanup");
        registry.unwatch(0, first, oldHook);
        registry.cancel(0);
        if (registry.current(0, second) || registry.watch(0, second, oldHook)) {
            throw new AssertionError("timed-out slot reactivated");
        }
        queued.removeFirst().run();
        if (freshCalls.get() != 1 || oldCalls.get() != 1) {
            throw new AssertionError("stale unwatch cleared fresh hook");
        }
        registry.cancel(1);
        if (registry.watch(1, second, oldHook)) throw new AssertionError("late registration");
        int third = registry.cancelAndNext();
        if (!registry.watch(1, third, freshHook)) throw new AssertionError("third watch");
        if (registry.current(1, second)) throw new AssertionError("stale current");
        if (!registry.current(1, third)) throw new AssertionError("current");
        registry.cancel(1);
        queued.removeFirst().run();
        if (freshCalls.get() != 2) throw new AssertionError("cancel");
        System.out.println("Cancel registry fixtures passed offline");
    }
}
