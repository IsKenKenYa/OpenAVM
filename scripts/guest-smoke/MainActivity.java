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
import android.view.Choreographer;
import android.view.Display;
import android.view.FrameMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.LinearInterpolator;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.Locale;
import java.util.LongSummaryStatistics;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** Small, permission-free Guest fixture. A visible increment acknowledges a completed disk write. */
public final class MainActivity extends Activity {
    private static final Executor STORAGE = Executors.newSingleThreadExecutor();
    private static final String KEY = "taps";
    private TextView counter;
    private Button button;
    private Button run;
    private CheckBox peak;
    private float previousRate;
    private String policy, firstRates;
    private LongSummaryStatistics gpuNs, stepNs;
    private Choreographer.VsyncCallback timeline;
    private long nextSample;
    private int samples, budgeted, atBudget;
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
        peak = new CheckBox(this);
        peak.setText("Request peak refresh rate");
        page.addView(peak);
        run = new Button(this);
        run.setText("Measure UI frames · 30 s");
        run.setAllCaps(false);
        run.setOnClickListener(view -> startRun());
        page.addView(run);
        result = new TextView(this);
        result.setGravity(Gravity.CENTER);
        result.setTextColor(0xff172849);
        page.addView(result);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(page);
        setContentView(scroll);
        update(false);
    }

    private static String rates(Display display) {
        return String.format(Locale.ROOT, "%.2f/%.2f",
                display.getMode().getRefreshRate(), display.getRefreshRate());
    }

    // EventThread spaces the candidates of ONE callback by the app's period.
    // Gaps between callbacks can also include missed frames. Reject ambiguous samples.
    static long candidateStep(Choreographer.FrameTimeline[] choices) {
        long step = 0;
        for (int i = 1; i < choices.length; i++) {
            long gap = choices[i].getExpectedPresentationTimeNanos()
                    - choices[i - 1].getExpectedPresentationTimeNanos();
            if (gap <= 0 || (i > 1 && gap != step)
                    || gap != choices[i].getDeadlineNanos() - choices[i - 1].getDeadlineNanos()) {
                return 0;
            }
            step = gap;
        }
        return step;
    }

    // The default run leaves Android's refresh policy untouched. The paired
    // run votes on this window only, with the same workload and warm-up.
    private void startRun() {
        if (!ValueAnimator.areAnimatorsEnabled()) {
            result.setText("Animations disabled");
            return;
        }
        Display display = counter.getDisplay();
        Display.Mode current = display.getMode();
        float max = current.getRefreshRate(), seamless = max;
        for (Display.Mode mode : display.getSupportedModes()) {
            if (mode.getPhysicalWidth() == current.getPhysicalWidth()
                    && mode.getPhysicalHeight() == current.getPhysicalHeight()) {
                max = Math.max(max, mode.getRefreshRate());
            }
        }
        for (float hz : current.getAlternativeRefreshRates()) seamless = Math.max(seamless, hz);
        policy = String.format(Locale.ROOT, "%s · peak %.2f · seamless %.2f Hz",
                peak.isChecked() ? "Requested" : "Default", max, seamless);
        if (peak.isChecked()) {
            WindowManager.LayoutParams params = getWindow().getAttributes();
            if (params.preferredDisplayModeId != 0) {
                result.setText("Window has a display mode override");
                return;
            }
            previousRate = params.preferredRefreshRate;
            params.preferredRefreshRate = max;
            getWindow().setAttributes(params);
        }
        peak.setEnabled(false);
        gpuNs = new LongSummaryStatistics();
        final long start = System.nanoTime() + 1_000_000_000L;
        final long end = start + 30_000_000_000L;
        frames = lost = 0;
        last = 0;
        samples = budgeted = atBudget = 0;
        LongSummaryStatistics steps = new LongSummaryStatistics();
        stepNs = steps;
        nextSample = start;
        Choreographer choreographer = Choreographer.getInstance();
        Choreographer.VsyncCallback sample = data -> {
            if (timeline == null || stepNs != steps) return;
            long time = data.getFrameTimeNanos();
            nextSample = time + 500_000_000L;
            if (time < start || time >= end) return;
            samples++;
            long step = candidateStep(data.getFrameTimelines());
            if (step > 0) steps.accept(step);
        };
        timeline = sample;
        listener = (window, metrics, dropped) -> {
            if (timeline != sample) return;
            long vsync = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP);
            if (vsync < start || vsync >= end) return;
            lost += dropped;
            if (vsync > last) {
                if (frames == 0) firstRates = rates(display);
                long duration = metrics.getMetric(FrameMetrics.GPU_DURATION);
                if (duration > 0) gpuNs.accept(duration);
                long budget = metrics.getMetric(FrameMetrics.DEADLINE);
                long total = metrics.getMetric(FrameMetrics.TOTAL_DURATION);
                if (budget > 0 && total > 0) {
                    budgeted++;
                    if (total >= budget) atBudget++;
                }
                if (vsync >= nextSample) {
                    nextSample = Long.MAX_VALUE; // at most one outstanding callback
                    choreographer.postVsyncCallback(sample);
                }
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
        Choreographer.getInstance().removeVsyncCallback(timeline);
        timeline = null;
        String finalRates = complete ? rates(counter.getDisplay()) : "";
        if (peak.isChecked()) {
            WindowManager.LayoutParams params = getWindow().getAttributes();
            params.preferredRefreshRate = previousRate;
            getWindow().setAttributes(params);
        }
        peak.setEnabled(true);
        motion.cancel();
        counter.setTranslationX(0);
        counter.setKeepScreenOn(false);
        run.setEnabled(true);
        if (!complete || frames == 0) {
            result.setText(complete ? "No frame metrics" : "Interrupted");
            return;
        }
        String gpu = gpuNs.getCount() == 0 ? "unavailable" :
                String.format(Locale.ROOT, "%.2f ms (%d)", gpuNs.getAverage() / 1e6, gpuNs.getCount());
        String step = stepNs.getCount() == 0 ? "unavailable" :
                String.format(Locale.ROOT, "%.2f–%.2f ms", stepNs.getMin() / 1e6, stepNs.getMax() / 1e6);
        String budget = budgeted == 0 ? "unavailable" : atBudget + "/" + budgeted;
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
                "%d UI frames · %.2f/s · %d lost reports\n%s\nMode/app Hz %s\n"
                + "Timeline step %s (%d/%d)\nAt/over budget %s\nHWUI GPU %s\nSnapshot scale %s",
                frames, frames / 30.0, lost, policy,
                firstRates.equals(finalRates) ? firstRates : firstRates + " → " + finalRates,
                step, stepNs.getCount(), samples, budget, gpu, snapshot));
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused) stopRun(false);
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
