// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.guestnetwork;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Delegates TLS to the platform factory while exposing the live socket to cancellation. */
final class WatchedTlsFactory extends SSLSocketFactory {
    private final SSLSocketFactory base;
    private final CancelRegistry cancels;
    private final int generation;
    private final AtomicReference<Socket> tls;

    WatchedTlsFactory(SSLSocketFactory base, CancelRegistry cancels, int generation,
                      AtomicReference<Socket> tls) {
        this.base = base;
        this.cancels = cancels;
        this.generation = generation;
        this.tls = tls;
    }

    private Socket watch(Socket socket) throws IOException {
        SSLSocket ssl = (SSLSocket) socket;
        tls.set(ssl);
        if (Thread.currentThread().isInterrupted() || !cancels.current(generation)) {
            try {
                ssl.close();
            } catch (IOException ignored) {}
            throw new IOException("Cancelled");
        }
        return ssl;
    }

    @Override public String[] getDefaultCipherSuites() {
        return base.getDefaultCipherSuites();
    }

    @Override public String[] getSupportedCipherSuites() {
        return base.getSupportedCipherSuites();
    }

    @Override public Socket createSocket(Socket s, String host, int port, boolean autoClose)
            throws IOException {
        return watch(base.createSocket(s, host, port, autoClose));
    }

    @Override public Socket createSocket(String host, int port) throws IOException {
        return watch(base.createSocket(host, port));
    }

    @Override public Socket createSocket(String host, int port, InetAddress localHost, int localPort)
            throws IOException {
        return watch(base.createSocket(host, port, localHost, localPort));
    }

    @Override public Socket createSocket(InetAddress host, int port) throws IOException {
        return watch(base.createSocket(host, port));
    }

    @Override public Socket createSocket(InetAddress address, int port, InetAddress localAddress,
                                         int localPort) throws IOException {
        return watch(base.createSocket(address, port, localAddress, localPort));
    }
}
