// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.guestnetwork;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Deterministic loopback-only checks. Never contacts external addresses or scans a network. */
final class LoopbackSample {
    static final int FD_UNSUPPORTED = Integer.MIN_VALUE;
    private static final byte[] PING = "ping".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PONG = "pong".getBytes(StandardCharsets.US_ASCII);

    private LoopbackSample() {}

    static final class Result {
        final boolean reconnect;
        final boolean tcpTimeout;
        final boolean udpTimeout;
        final boolean cancel;
        final int fdDelta;
        final boolean cancelled;

        Result(boolean reconnect, boolean tcpTimeout, boolean udpTimeout, boolean cancel,
               int fdDelta, boolean cancelled) {
            this.reconnect = reconnect;
            this.tcpTimeout = tcpTimeout;
            this.udpTimeout = udpTimeout;
            this.cancel = cancel;
            this.fdDelta = fdDelta;
            this.cancelled = cancelled;
        }

        boolean fdChecked() {
            return fdDelta != FD_UNSUPPORTED;
        }
    }

    /** One run's live resources. cancel() closes them so onStop does not leave old sockets behind. */
    static final class Run {
        private final Object lock = new Object();
        private final List<Closeable> active = new ArrayList<>();
        private volatile boolean cancelled;

        boolean cancelled() {
            return cancelled;
        }

        void register(Closeable resource) throws IOException {
            boolean close;
            synchronized (lock) {
                close = cancelled;
                if (!close) {
                    active.add(resource);
                    lock.notifyAll();
                }
            }
            if (close) {
                resource.close();
                throw new IOException("Cancelled");
            }
        }

        void unregister(Closeable resource) {
            synchronized (lock) {
                active.remove(resource);
            }
        }

        boolean awaitActive(long timeoutMillis) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            synchronized (lock) {
                while (active.isEmpty() && !cancelled) {
                    long left = deadline - System.nanoTime();
                    if (left <= 0) return false;
                    TimeUnit.NANOSECONDS.timedWait(lock, left);
                }
                return !active.isEmpty();
            }
        }

        void cancel(Executor cleanup) {
            List<Closeable> copy;
            synchronized (lock) {
                cancelled = true;
                copy = new ArrayList<>(active);
                active.clear();
                lock.notifyAll();
            }
            cleanup.execute(() -> {
                for (Closeable resource : copy) closeQuietly(resource);
            });
        }
    }

    static Result run() {
        return run(new Run());
    }

    static Result run(Run run) {
        boolean reconnect = false;
        boolean tcpTimeout = false;
        boolean udpTimeout = false;
        boolean cancel = false;
        int fdDelta = FD_UNSUPPORTED;
        // Each probe is reduced to a boolean; raw exception text stays off screen.
        if (!run.cancelled()) { try { reconnect = reconnect(run); } catch (Exception ignored) {} }
        if (!run.cancelled()) { try { tcpTimeout = tcpTimeout(run); } catch (Exception ignored) {} }
        if (!run.cancelled()) { try { udpTimeout = udpTimeout(run); } catch (Exception ignored) {} }
        if (!run.cancelled()) { try { cancel = cancelBlockedRead(run); } catch (Exception ignored) {} }
        if (!run.cancelled()) {
            try {
                fdDelta = fdLeak(run);
            } catch (Exception e) {
                // Only an unavailable FD directory is unsupported. A broken
                // socket cycle must fail the offline fixture and the Guest run.
                if (!run.cancelled()) throw new IllegalStateException("FD check failed", e);
            }
        }
        return new Result(reconnect, tcpTimeout, udpTimeout, cancel, fdDelta, run.cancelled());
    }

    private static void closeQuietly(Closeable resource) {
        if (resource == null) return;
        try {
            resource.close();
        } catch (IOException ignored) {}
    }

    private static InetAddress loopback() throws Exception {
        return InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
    }

    // Two connections in sequence: the server closes after each reply, so the
    // client observes EOF and then reconnects with a fresh socket.
    private static boolean reconnect(Run run) throws Exception {
        InetAddress lo = loopback();
        ServerSocket server = new ServerSocket(0, 1, lo);
        run.register(server);
        Thread worker = null;
        try {
            int port = server.getLocalPort();
            final ServerSocket held = server;
            final AtomicBoolean served = new AtomicBoolean(false);
            worker = new Thread(() -> {
                try {
                    for (int i = 0; i < 2; i++) {
                        Socket accepted = held.accept();
                        run.register(accepted);
                        try {
                            accepted.setSoTimeout(2000);
                            byte[] buf = new byte[PING.length];
                            new DataInputStream(accepted.getInputStream()).readFully(buf);
                            if (!Arrays.equals(buf, PING)) return;
                            accepted.getOutputStream().write(PONG);
                            accepted.getOutputStream().flush();
                        } finally {
                            run.unregister(accepted);
                            closeQuietly(accepted);
                        }
                    }
                    served.set(true);
                } catch (Exception ignored) {}
            });
            worker.setDaemon(true);
            worker.start();
            for (int i = 0; i < 2; i++) {
                Socket client = new Socket();
                run.register(client);
                try {
                    client.connect(new InetSocketAddress(lo, port), 1000);
                    client.setSoTimeout(1000);
                    client.getOutputStream().write(PING);
                    client.getOutputStream().flush();
                    DataInputStream in = new DataInputStream(client.getInputStream());
                    byte[] reply = new byte[PONG.length];
                    in.readFully(reply);
                    if (!Arrays.equals(reply, PONG)) return false;
                    if (in.read() != -1) return false;
                } finally {
                    run.unregister(client);
                    closeQuietly(client);
                }
            }
            worker.join(1000);
            return served.get() && !worker.isAlive();
        } finally {
            if (worker != null) worker.interrupt();
            run.unregister(server);
            closeQuietly(server);
            if (worker != null) worker.join(1000);
        }
    }

    private static boolean tcpTimeout(Run run) throws Exception {
        InetAddress lo = loopback();
        ServerSocket server = new ServerSocket(0, 1, lo);
        run.register(server);
        Thread worker = null;
        Socket client = null;
        try {
            final ServerSocket held = server;
            final AtomicBoolean acceptedFlag = new AtomicBoolean(false);
            worker = new Thread(() -> {
                try {
                    Socket accepted = held.accept();
                    run.register(accepted);
                    acceptedFlag.set(true);
                    try {
                        accepted.setSoTimeout(5000);
                        Thread.sleep(1500);
                    } finally {
                        run.unregister(accepted);
                        closeQuietly(accepted);
                    }
                } catch (Exception ignored) {}
            });
            worker.setDaemon(true);
            worker.start();
            client = new Socket();
            run.register(client);
            client.connect(new InetSocketAddress(lo, server.getLocalPort()), 1000);
            client.setSoTimeout(300);
            long started = System.nanoTime();
            try {
                client.getInputStream().read();
                return false;
            } catch (SocketTimeoutException expected) {
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                return elapsed >= 200 && elapsed < 2000 && acceptedFlag.get();
            }
        } finally {
            if (worker != null) worker.interrupt();
            if (client != null) {
                run.unregister(client);
                closeQuietly(client);
            }
            run.unregister(server);
            closeQuietly(server);
            if (worker != null) worker.join(1000);
        }
    }

    private static boolean udpTimeout(Run run) throws Exception {
        InetAddress lo = loopback();
        DatagramSocket server = new DatagramSocket(0, lo);
        run.register(server);
        Thread worker = null;
        DatagramSocket client = null;
        try {
            server.setSoTimeout(2000);
            final DatagramSocket held = server;
            final AtomicBoolean received = new AtomicBoolean(false);
            worker = new Thread(() -> {
                try {
                    held.receive(new DatagramPacket(new byte[16], 16));
                    received.set(true);
                } catch (Exception ignored) {}
            });
            worker.setDaemon(true);
            worker.start();
            client = new DatagramSocket(0, lo);
            run.register(client);
            client.setSoTimeout(300);
            client.send(new DatagramPacket(PING, PING.length, lo, server.getLocalPort()));
            long started = System.nanoTime();
            try {
                client.receive(new DatagramPacket(new byte[16], 16));
                return false;
            } catch (SocketTimeoutException expected) {
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                worker.join(1000);
                return elapsed >= 200 && elapsed < 2000 && received.get() && !worker.isAlive();
            }
        } finally {
            if (worker != null) worker.interrupt();
            if (client != null) {
                run.unregister(client);
                closeQuietly(client);
            }
            run.unregister(server);
            closeQuietly(server);
            if (worker != null) worker.join(1000);
        }
    }

    // Cancel a blocking read by closing the socket, matching the app's timeout
    // and lifecycle path. Latches replace fixed sleeps; closing the socket also
    // covers a reader that has not yet entered read().
    private static boolean cancelBlockedRead(Run run) throws Exception {
        InetAddress lo = loopback();
        ServerSocket server = new ServerSocket(0, 1, lo);
        run.register(server);
        Thread worker = null;
        Socket client = null;
        try {
            final ServerSocket held = server;
            final CountDownLatch accepted = new CountDownLatch(1);
            worker = new Thread(() -> {
                try {
                    Socket socket = held.accept();
                    run.register(socket);
                    accepted.countDown();
                    try {
                        socket.setSoTimeout(5000);
                        socket.getInputStream().read();
                    } finally {
                        run.unregister(socket);
                        closeQuietly(socket);
                    }
                } catch (Exception ignored) {}
            });
            worker.setDaemon(true);
            worker.start();
            client = new Socket();
            run.register(client);
            client.connect(new InetSocketAddress(lo, server.getLocalPort()), 1000);
            client.setSoTimeout(5000);
            final Socket heldClient = client;
            final CountDownLatch entered = new CountDownLatch(1);
            final AtomicBoolean closed = new AtomicBoolean(false);
            Thread reader = new Thread(() -> {
                entered.countDown();
                try {
                    heldClient.getInputStream().read();
                } catch (Exception ignored) {
                } finally {
                    closed.set(true);
                }
            });
            reader.setDaemon(true);
            reader.start();
            if (!entered.await(1000, TimeUnit.MILLISECONDS)) return false;
            if (!accepted.await(1000, TimeUnit.MILLISECONDS)) return false;
            long started = System.nanoTime();
            closeQuietly(client);
            reader.join(1000);
            worker.join(1000);
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            return !reader.isAlive() && closed.get() && !worker.isAlive() && elapsed < 1000;
        } finally {
            if (worker != null) worker.interrupt();
            if (client != null) {
                run.unregister(client);
                closeQuietly(client);
            }
            run.unregister(server);
            closeQuietly(server);
            if (worker != null) worker.join(1000);
        }
    }

    private static int fdLeak(Run run) throws Exception {
        InetAddress lo = loopback();
        ServerSocket tcp = new ServerSocket(0, 4, lo);
        run.register(tcp);
        try {
            DatagramSocket udp = new DatagramSocket(0, lo);
            run.register(udp);
            try {
                udp.setSoTimeout(1000);
                cycle(run, lo, tcp, udp, 2);
                int before = fdCount();
                cycle(run, lo, tcp, udp, 12);
                int after = fdCount();
                if (before < 0 || after < 0) return FD_UNSUPPORTED;
                return after - before;
            } finally {
                run.unregister(udp);
                closeQuietly(udp);
            }
        } finally {
            run.unregister(tcp);
            closeQuietly(tcp);
        }
    }

    private static void cycle(Run run, InetAddress lo, ServerSocket tcp, DatagramSocket udp, int count)
            throws Exception {
        int tcpPort = tcp.getLocalPort();
        int udpPort = udp.getLocalPort();
        for (int i = 0; i < count; i++) {
            final AtomicBoolean tcpServed = new AtomicBoolean(false);
            final ServerSocket heldTcp = tcp;
            Thread tcpWorker = new Thread(() -> {
                try {
                    Socket accepted = heldTcp.accept();
                    run.register(accepted);
                    try {
                        accepted.setSoTimeout(1000);
                        byte[] buf = new byte[PING.length];
                        new DataInputStream(accepted.getInputStream()).readFully(buf);
                        if (Arrays.equals(buf, PING)) {
                            accepted.getOutputStream().write(PONG);
                            accepted.getOutputStream().flush();
                            tcpServed.set(true);
                        }
                    } finally {
                        run.unregister(accepted);
                        closeQuietly(accepted);
                    }
                } catch (Exception ignored) {}
            });
            tcpWorker.setDaemon(true);
            tcpWorker.start();
            Socket client = new Socket();
            run.register(client);
            try {
                client.connect(new InetSocketAddress(lo, tcpPort), 1000);
                client.setSoTimeout(1000);
                client.getOutputStream().write(PING);
                client.getOutputStream().flush();
                DataInputStream in = new DataInputStream(client.getInputStream());
                byte[] reply = new byte[PONG.length];
                in.readFully(reply);
                if (!Arrays.equals(reply, PONG)) throw new IllegalStateException("loopback TCP");
            } finally {
                run.unregister(client);
                closeQuietly(client);
            }
            tcpWorker.join(1000);
            if (!tcpServed.get() || tcpWorker.isAlive()) throw new IllegalStateException("loopback TCP worker");

            final AtomicBoolean udpServed = new AtomicBoolean(false);
            final DatagramSocket heldUdp = udp;
            Thread udpWorker = new Thread(() -> {
                try {
                    heldUdp.receive(new DatagramPacket(new byte[16], 16));
                    udpServed.set(true);
                } catch (Exception ignored) {}
            });
            udpWorker.setDaemon(true);
            udpWorker.start();
            DatagramSocket udpClient = new DatagramSocket(0, lo);
            run.register(udpClient);
            try {
                udpClient.setSoTimeout(1000);
                udpClient.send(new DatagramPacket(PING, PING.length, lo, udpPort));
            } finally {
                run.unregister(udpClient);
                closeQuietly(udpClient);
            }
            udpWorker.join(1000);
            if (!udpServed.get() || udpWorker.isAlive()) throw new IllegalStateException("loopback UDP worker");
        }
    }

    private static int fdCount() {
        String[] entries = new File("/proc/self/fd").list();
        if (entries == null) entries = new File("/dev/fd").list();
        return entries == null ? -1 : entries.length;
    }
}
