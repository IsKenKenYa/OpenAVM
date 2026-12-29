// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.guestsmoke;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.FrameMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.animation.LinearInterpolator;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** Small, permission-free Guest fixture. A visible increment acknowledges a completed disk write. */
public final class MainActivity extends Activity {
    private static final Executor STORAGE = Executors.newSingleThreadExecutor();
    private static final String KEY = "taps";
    private TextView counter;
    private Button button;
    private Button run;
    private TextView result;
    private ObjectAnimator motion;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable finishRun = () -> stopRun(true);
    private Window.OnFrameMetricsAvailableListener listener;
    private int frames, lost;
    private long last;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER);
        page.setBackgroundColor(0xfff4f7ff);
        TextView title = new TextView(this);
        title.setText("OpenAVM · Android 17");
        title.setTextSize(24);
        title.setTextColor(0xff172849);
        page.addView(title);
        counter = new TextView(this);
        counter.setTextSize(42);
        counter.setTextColor(0xff155fc9);
        counter.setText("…");
        page.addView(counter);
        button = new Button(this);
        button.setText("Tap to save +1");
        button.setAllCaps(false);
        button.setEnabled(false);
        button.setOnClickListener(view -> update(true));
        page.addView(button, Math.round(208 * getResources().getDisplayMetrics().density),
                ViewGroup.LayoutParams.WRAP_CONTENT);
        run = new Button(this);
        run.setText("Measure UI frames · 30 s");
        run.setAllCaps(false);
        run.setOnClickListener(view -> startRun());
        page.addView(run);
        result = new TextView(this);
        result.setGravity(Gravity.CENTER);
        result.setTextColor(0xff172849);
        page.addView(result);
        setContentView(page);
        update(false);
    }

    // Keep the platform's default refresh policy. A request here would mask
    // a bad default render rate on a single-mode virtual display.
    private void startRun() {
        if (!ValueAnimator.areAnimatorsEnabled()) {
            result.setText("Animations disabled");
            return;
        }
        final long start = System.nanoTime() + 1_000_000_000L;
        final long end = start + 30_000_000_000L;
        frames = lost = 0;
        last = 0;
        listener = (window, metrics, dropped) -> {
            long vsync = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP);
            if (vsync < start || vsync >= end) return;
            lost += dropped;
            if (vsync > last) {
                last = vsync;
                frames++;
            }
        };
        getWindow().addOnFrameMetricsAvailableListener(listener, ui);
        run.setEnabled(false);
        counter.setKeepScreenOn(true);
        result.setText("Warming up + 30 s");
        float distance = 44 * getResources().getDisplayMetrics().density;
        motion = ObjectAnimator.ofFloat(counter, View.TRANSLATION_X, -distance, distance);
        motion.setInterpolator(new LinearInterpolator());
        motion.setDuration(700);
        motion.setRepeatMode(ValueAnimator.REVERSE);
        motion.setRepeatCount(ValueAnimator.INFINITE);
        motion.start();
        ui.postDelayed(finishRun, 31_500); // drain late frame reports
    }

    private void stopRun(boolean complete) {
        if (listener == null) return;
        ui.removeCallbacks(finishRun);
        getWindow().removeOnFrameMetricsAvailableListener(listener);
        listener = null;
        motion.cancel();
        counter.setTranslationX(0);
        counter.setKeepScreenOn(false);
        run.setEnabled(true);
        if (!complete || frames == 0) {
            result.setText(complete ? "No frame metrics" : "Interrupted");
            return;
        }
        Display display = counter.getDisplay();
        String snapshot = "?";
        int scale = getResources().getIdentifier("config_highResTaskSnapshotScale", "dimen", "android");
        if (scale != 0) {
            try {
                snapshot = Float.toString(getResources().getFloat(scale));
            } catch (Resources.NotFoundException ignored) {
                // This optional resource is ROM-specific. Keep the measured frame counts.
            }
        }
        result.setText(String.format(Locale.ROOT,
                "%d UI frames · %.2f/s · %d lost reports\nMode %.2f Hz · app %.2f Hz\nSnapshot scale %s",
                frames, frames / 30.0, lost, display.getMode().getRefreshRate(), display.getRefreshRate(),
                snapshot));
    }

    @Override protected void onPause() {
        stopRun(false);
        super.onPause();
    }

    private void update(boolean increment) {
        button.setEnabled(false);
        STORAGE.execute(() -> {
            SharedPreferences prefs = getSharedPreferences("smoke", MODE_PRIVATE);
            int count = prefs.getInt(KEY, 0) + (increment ? 1 : 0);
            boolean saved = !increment || prefs.edit().putInt(KEY, count).commit();
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                counter.setText(saved ? "Taps " + count : "Save failed");
                button.setEnabled(saved);
            });
        });
    }
}
