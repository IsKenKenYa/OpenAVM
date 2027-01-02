// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.guestnetwork;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Offline loopback fixtures. This class is never packaged in the Guest APK. */
public final class LoopbackSampleTest {
    public static void main(String[] args) throws Exception {
        LoopbackSample.Result r = LoopbackSample.run();
        if (r.cancelled || !r.reconnect || !r.tcpTimeout || !r.udpTimeout || !r.cancel) {
            throw new AssertionError("loopback " + r.reconnect + " " + r.tcpTimeout + " "
                    + r.udpTimeout + " " + r.cancel + " cancelled=" + r.cancelled);
        }
        if (!r.fdChecked()) {
            System.out.println("Loopback fixtures passed offline; FD probe unsupported on this host");
        } else {
            if (r.fdDelta != 0) throw new AssertionError("loopback fd delta " + r.fdDelta);
            System.out.println("Loopback fixtures passed offline: fdDelta=0");
        }

        final LoopbackSample.Run run = new LoopbackSample.Run();
        final AtomicReference<LoopbackSample.Result> out = new AtomicReference<>();
        Thread worker = new Thread(() -> out.set(LoopbackSample.run(run)));
        worker.setDaemon(true);
        long started = System.nanoTime();
        worker.start();
        if (!run.awaitActive(1000)) throw new AssertionError("loopback run did not open a socket");
        run.cancel(Runnable::run);
        worker.join(1500);
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        if (worker.isAlive() || elapsed >= 1500) {
            throw new AssertionError("loopback cancel did not stop run: " + elapsed);
        }
        if (out.get() == null || !out.get().cancelled) {
            throw new AssertionError("loopback cancel result");
        }
        System.out.println("Loopback cancel fixture passed offline: " + elapsed + " ms");
    }
}
