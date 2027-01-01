// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.guestnetwork;

import android.app.Activity;
import android.net.ConnectivityManager;
import android.net.DnsResolver;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.system.ErrnoException;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.net.ssl.HttpsURLConnection;

/** Guest-only checks. No external inputs, redirects, raw response text or device identifiers. */
public final class MainActivity extends Activity {
    private static final String HOST = "example.com";
    private static final int DNS = 1;
    private static final int[] LABELS = { R.string.network, R.string.dns, R.string.https,
            R.string.tcp, R.string.udp };
    private static final int SOCKET_MS = 3500;
    private static final ExecutorService WORKERS = Executors.newFixedThreadPool(4);
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Future<?>[] pending = new Future<?>[LABELS.length];
    private final TextView[] results = new TextView[LABELS.length];
    private Future<?> selecting;
    private DnsCheck dns;
    private Button run;
    private int generation;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER_VERTICAL);
        page.setBackgroundColor(0xfff4f7ff);
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        page.setPadding(pad, pad * 2, pad, pad * 2);
        row(page, getString(R.string.title), 26, 0xff142a4b);
        row(page, getString(R.string.targets), 15, 0xff405575);
        run = new Button(this);
        run.setAllCaps(false);
        run.setText(R.string.run_checks);
        page.addView(run);
        for (int i = 0; i < LABELS.length; i++) {
            row(page, getString(LABELS[i]), 15, 0xff155fc9).setPadding(0, pad / 2, 0, 0);
            results[i] = row(page, getString(R.string.not_run), 18, 0xff142a4b);
        }
        run.setOnClickListener(v -> startChecks());
        scroll.addView(page);
        setContentView(scroll);
    }

    private TextView row(LinearLayout page, String text, int sp, int color) {
        TextView line = new TextView(this);
        line.setText(text);
        line.setTextSize(sp);
        line.setTextColor(color);
        page.addView(line);
        return line;
    }

    // Pin all checks to one Guest network. Offline boots never send probes.
    private void startChecks() {
        run.setEnabled(false);
        int current = ++generation;
        for (TextView line : results) line.setText(R.string.checking);
        selecting = WORKERS.submit(() -> {
            try {
                ConnectivityManager manager = getSystemService(ConnectivityManager.class);
                Network active = manager == null ? null : manager.getActiveNetwork();
                if (active == null) {
                    String reason = getString(manager == null ? R.string.no_service : R.string.no_network);
                    ui.post(() -> stopSelection(current, reason));
                    return;
                }
                ui.post(() -> {
                    if (generation != current || selecting == null) return;
                    selecting = null;
                    // Network validation and each transport can have different outcomes.
                    check(0, 4000, () -> network(manager, active));
                    dns = new DnsCheck(active);
                    schedule(DNS, 6000, dns);
                    check(2, 12000, () -> https(active));
                    check(3, 8000, () -> tcp(active));
                    check(4, 5000, () -> udp(active));
                });
            } catch (RuntimeException e) {
                String reason = failure(e);
                ui.post(() -> stopSelection(current, reason));
            }
        });
        ui.postDelayed(() -> stopSelection(current, getString(R.string.select_timeout)), 4000);
    }

    private void stopSelection(int current, String reason) {
        if (generation != current || selecting == null) return;
        selecting.cancel(true);
        selecting = null;
        for (TextView line : results) line.setText(reason);
        run.setEnabled(true);
    }

    private void check(int index, int limit, Callable<String> probe) {
        int current = generation;
        schedule(index, limit, () -> {
            try {
                String result = probe.call();
                ui.post(() -> finishCheck(current, index, result));
            } catch (Exception e) {
                String reason = failure(e);
                ui.post(() -> finishCheck(current, index, reason));
            }
        });
    }

    private void schedule(int index, int limit, Runnable task) {
        int current = generation;
        pending[index] = WORKERS.submit(task);
        ui.postDelayed(() -> finishCheck(current, index, getString(R.string.timeout, limit / 1000)), limit);
    }

    private void clearCheck(int index) {
        pending[index].cancel(true);
        pending[index] = null;
        if (index == DNS) {
            // The submission task can finish before the resolver replies. Cancel
            // that query too, without running its native cancellation on the UI.
            WORKERS.execute(dns.signal::cancel);
            dns = null;
        }
    }

    private void finishCheck(int current, int index, String text) {
        if (generation != current || pending[index] == null) return;
        clearCheck(index);
        results[index].setText(text);
        for (Future<?> task : pending) if (task != null) return;
        ui.removeCallbacksAndMessages(null);
        run.setEnabled(true);
    }

    @Override protected void onStop() {
        stopSelection(generation, getString(R.string.cancelled));
        generation++;
        ui.removeCallbacksAndMessages(null);
        for (int i = 0; i < pending.length; i++) {
            if (pending[i] == null) continue;
            clearCheck(i);
            results[i].setText(R.string.cancelled);
        }
        run.setEnabled(true);
        super.onStop();
    }

    private String network(ConnectivityManager manager, Network active) {
        NetworkCapabilities caps = manager.getNetworkCapabilities(active);
        if (caps == null) return getString(R.string.no_capabilities);
        LinkProperties links = manager.getLinkProperties(active);
        return getString(R.string.network_result, caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                links == null ? "?" : Integer.toString(links.getDnsServers().size()));
    }

    // Use the selected Guest network and normal private DNS policy. The host
    // and upstream resolvers may still cache answers independently.
    final class DnsCheck implements Runnable, DnsResolver.Callback<List<InetAddress>> {
        final CancellationSignal signal = new CancellationSignal();
        private final int current = generation;
        private final Network active;

        DnsCheck(Network active) {
            this.active = active;
        }

        @Override public void run() {
            try {
                DnsResolver.getInstance().query(active, HOST, DnsResolver.TYPE_A,
                        DnsResolver.FLAG_NO_CACHE_LOOKUP | DnsResolver.FLAG_NO_CACHE_STORE,
                        WORKERS, signal, this);
            } catch (RuntimeException e) {
                report(failure(e));
            }
        }

        @Override public void onAnswer(List<InetAddress> addresses, int rcode) {
            int v4 = 0;
            for (InetAddress address : addresses) if (address instanceof Inet4Address) v4++;
            report("RCODE " + rcode + " · IPv4 " + v4);
        }

        @Override public void onError(DnsResolver.DnsException e) {
            report(getString(R.string.resolver_error, e.code, failure(e)));
        }

        private void report(String text) {
            ui.post(() -> finishCheck(current, DNS, text));
        }
    }

    // Literal address. Direct probes must not depend on Guest DNS or change its configuration.
    private static InetSocketAddress publicDns() throws Exception {
        return new InetSocketAddress(InetAddress.getByAddress(new byte[]{(byte) 223, 5, 5, 5}), 53);
    }

    private String dnsReply(byte[] query, byte[] reply, int length) {
        int code = DnsSample.responseCode(query, reply, length);
        return code < 0 ? getString(R.string.unmatched) : getString(R.string.dns_reply, code);
    }

    private String tcp(Network active) throws Exception {
        byte[] query = DnsSample.question();
        try (Socket socket = active.getSocketFactory().createSocket()) {
            socket.connect(publicDns(), SOCKET_MS);
            try {
                socket.setSoTimeout(SOCKET_MS);
                if (Thread.currentThread().isInterrupted()) return getString(R.string.cancelled);
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                out.writeShort(query.length);
                out.write(query);
                out.flush();
                DataInputStream in = new DataInputStream(socket.getInputStream());
                byte[] reply = new byte[in.readUnsignedShort()];
                in.readFully(reply);
                return getString(R.string.connected, dnsReply(query, reply, reply.length));
            } catch (Exception e) {
                return getString(R.string.connected, failure(e));
            }
        }
    }

    private String udp(Network active) throws Exception {
        byte[] query = DnsSample.question();
        try (DatagramSocket socket = new DatagramSocket()) {
            active.bindSocket(socket);
            socket.connect(publicDns());
            socket.setSoTimeout(SOCKET_MS);
            if (Thread.currentThread().isInterrupted()) return getString(R.string.cancelled);
            socket.send(new DatagramPacket(query, query.length));
            byte[] bytes = new byte[513]; // No EDNS. Reject overlength responses, including truncation by receive().
            DatagramPacket reply = new DatagramPacket(bytes, bytes.length);
            socket.receive(reply);
            return reply.getLength() > 512 ? getString(R.string.unmatched) : dnsReply(query, bytes, reply.getLength());
        }
    }

    private String https(Network active) throws Exception {
        HttpsURLConnection connection =
                (HttpsURLConnection) active.openConnection(new URL("https://" + HOST + "/"));
        try {
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(5000);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestProperty("User-Agent", "OpenAVM-Network-Test");
            int status = connection.getResponseCode();
            if (status != 200) return getString(R.string.title_unchecked, status);
            try (InputStream stream = connection.getInputStream()) {
                byte[] page = new byte[16384];
                int total = 0;
                while (total < page.length && !Thread.currentThread().isInterrupted()) {
                    int n = stream.read(page, total, page.length - total);
                    if (n < 0) break;
                    total += n;
                }
                boolean matched = new String(page, 0, total, StandardCharsets.UTF_8)
                        .contains("<title>Example Domain</title>");
                return getString(matched ? R.string.title_matched : R.string.title_missing);
            } catch (Exception e) {
                return "HTTP 200 · " + failure(e);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static String failure(Exception e) {
        String name = e.getClass().getSimpleName();
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof ErrnoException) return name + " · errno " + ((ErrnoException) cause).errno;
        }
        return name;
    }
}
