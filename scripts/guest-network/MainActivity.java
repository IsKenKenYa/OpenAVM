// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.guestnetwork;

import android.app.Activity;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.system.ErrnoException;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.net.ssl.HttpsURLConnection;

/** Guest-only checks. No external inputs, redirects, raw response text or device identifiers. */
public final class MainActivity extends Activity {
    private static final String HOST = "example.com";
    private static final ExecutorService WORKERS = Executors.newFixedThreadPool(3);
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Future<?>[] pending = new Future<?>[3];
    private final TextView[] results = new TextView[3];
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
        row(page, "Guest network", 26, 0xff142a4b);
        row(page, "https://" + HOST + "/", 16, 0xff405575);
        run = new Button(this);
        run.setAllCaps(false);
        run.setText("Run checks");
        page.addView(run);
        String[] labels = {"Default network", "DNS", "HTTPS and page title"};
        for (int i = 0; i < labels.length; i++) {
            row(page, labels[i], 15, 0xff155fc9).setPadding(0, pad, 0, 0);
            results[i] = row(page, "Not run", 18, 0xff142a4b);
            results[i].setMinLines(2);
        }
        run.setOnClickListener(v -> {
            run.setEnabled(false);
            generation++;
            check(0, 4000, this::network);
            check(1, 6000, MainActivity::dns);
            check(2, 12000, MainActivity::https);
        });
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

    // No dependence on a positive ConnectivityManager result. The three paths can disagree.
    private void check(int index, int limit, Callable<String> probe) {
        int current = generation;
        results[index].setText("Checking…");
        pending[index] = WORKERS.submit(() -> {
            try {
                String result = probe.call();
                ui.post(() -> finishCheck(current, index, result));
            } catch (Exception e) {
                String reason = failure(e);
                ui.post(() -> finishCheck(current, index, reason));
            }
        });
        ui.postDelayed(() -> finishCheck(current, index, "Timeout after " + limit / 1000 + " s"), limit);
    }

    private void finishCheck(int current, int index, String text) {
        if (generation != current || pending[index] == null) return;
        pending[index].cancel(true);
        pending[index] = null;
        results[index].setText(text);
        for (Future<?> task : pending) if (task != null) return;
        ui.removeCallbacksAndMessages(null);
        run.setEnabled(true);
    }

    @Override protected void onStop() {
        generation++;
        ui.removeCallbacksAndMessages(null);
        for (int i = 0; i < pending.length; i++) {
            if (pending[i] == null) continue;
            pending[i].cancel(true);
            pending[i] = null;
            results[i].setText("Cancelled");
        }
        run.setEnabled(true);
        super.onStop();
    }

    private String network() {
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        if (manager == null) return "Service unavailable";
        Network active = manager.getActiveNetwork();
        if (active == null) return "No active network";
        NetworkCapabilities caps = manager.getNetworkCapabilities(active);
        if (caps == null) return "No capabilities";
        LinkProperties links = manager.getLinkProperties(active);
        return "Internet " + caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                + " · Validated " + caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                + "\nDNS servers " + (links == null ? "unknown" : links.getDnsServers().size());
    }

    private static String dns() throws Exception {
        InetAddress[] addresses = InetAddress.getAllByName(HOST);
        int v4 = 0;
        for (InetAddress address : addresses) if (address instanceof Inet4Address) v4++;
        return "IPv4 " + v4 + " · IPv6 " + (addresses.length - v4);
    }

    private static String https() throws Exception {
        HttpsURLConnection connection = (HttpsURLConnection) new URL("https://" + HOST + "/").openConnection();
        try {
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(5000);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestProperty("User-Agent", "OpenAVM-Network-Test");
            int status = connection.getResponseCode();
            if (status != 200) return "HTTP " + status + " · Title not checked";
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
                return "HTTP 200 · Title " + (matched ? "matched" : "missing");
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
