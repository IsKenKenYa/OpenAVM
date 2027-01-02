// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.guestnetwork;

import java.util.concurrent.atomic.AtomicInteger;

/** Offline fixtures only. This class is never packaged in the Guest APK. */
public final class CancelRegistryTest {
    public static void main(String[] args) {
        CancelRegistry registry = new CancelRegistry(2);
        AtomicInteger oldCalls = new AtomicInteger();
        AtomicInteger freshCalls = new AtomicInteger();
        Runnable oldHook = oldCalls::incrementAndGet;
        Runnable freshHook = freshCalls::incrementAndGet;

        int first = registry.nextGeneration();
        if (!registry.watch(0, first, oldHook)) throw new AssertionError("old watch");
        int second = registry.cancelAndNext();
        if (oldCalls.get() != 1) throw new AssertionError("advance did not run old hook");
        if (registry.watch(0, first, oldHook)) throw new AssertionError("stale watch accepted");
        if (!registry.watch(0, second, freshHook)) throw new AssertionError("fresh watch");
        registry.unwatch(0, first, oldHook);
        registry.cancel(0);
        if (freshCalls.get() != 1 || oldCalls.get() != 1) {
            throw new AssertionError("stale unwatch cleared fresh hook");
        }
        int third = registry.nextGeneration();
        if (!registry.watch(1, third, freshHook)) throw new AssertionError("third watch");
        if (registry.current(second)) throw new AssertionError("stale current");
        if (!registry.current(third)) throw new AssertionError("current");
        registry.cancel(1);
        if (freshCalls.get() != 2) throw new AssertionError("cancel");
        System.out.println("Cancel registry fixtures passed offline");
    }
}
