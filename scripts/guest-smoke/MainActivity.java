// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.guestsmoke;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.graphics.HardwareBufferRenderer;
import android.graphics.RenderNode;
import android.hardware.HardwareBuffer;
import android.hardware.SyncFence;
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
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.LongSummaryStatistics;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Small, permission-free Guest fixture. A visible increment acknowledges a completed disk write. */
public final class MainActivity extends Activity {
    private static final Executor STORAGE = Executors.newSingleThreadExecutor();
    private static final String KEY = "taps";
    private static final String SCENES = "fill,texture,draws,passes,compute,bandwidth";
    private TextView counter;
    private Button button;
    private Button run;
    private Button scrollRun, vk, replay, bench;
    private File benchTool;
    private UiBenchList list;
    private int scrollOffset;
    private volatile boolean cancelReplay, cancelBench;
    private CheckBox peak;
    private float previousRate;
    private String policy, firstRates;
    private LongSummaryStatistics gpuNs, stepNs;
    private Choreographer.VsyncCallback timeline;
    private long nextSample;
    private int samples, budgeted, atBudget;
    private TextView result;
    private ValueAnimator motion;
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
        run.setOnClickListener(view -> startRun(false));
        page.addView(run);
        scrollRun = action(page, "Scroll list · 30 s", view -> startRun(true));
        vk = action(page, "Check Vulkan", this::diagnostic);
        replay = action(page, "Replay list offscreen · 6 s", this::diagnostic);
        bench = action(page, "Vulkan scenes · 30 s", this::diagnostic);
        bench.setVisibility(View.GONE);
        benchTool = new File(getApplicationInfo().nativeLibraryDir, "libdlbench.so");
        STORAGE.execute(() -> {
            if (benchTool.isAbsolute() && benchTool.isFile()) ui.post(() -> {
                if (!isFinishing() && !isDestroyed()) bench.setVisibility(View.VISIBLE);
            });
        });
        result = new TextView(this);
        result.setGravity(Gravity.CENTER);
        result.setTextColor(0xff172849);
        page.addView(result);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(page);
        setContentView(scroll);
        list = new UiBenchList(this);
        list.setVisibility(View.GONE);
        addContentView(list, new ViewGroup.LayoutParams(-1, -1));
        update(false);
    }

    private Button action(LinearLayout page, String title, View.OnClickListener click) {
        Button control = new Button(this);
        control.setAllCaps(false);
        control.setText(title);
        control.setOnClickListener(click);
        page.addView(control);
        return control;
    }

    private void busy(boolean value) {
        for (View v : new View[] {run, scrollRun, vk, replay, bench, peak}) v.setEnabled(!value);
        counter.setKeepScreenOn(value);
    }

    private static native String vulkanInfo();

    private void diagnostic(View source) {
        boolean offscreen = source == replay, benchmark = source == bench;
        busy(true);
        cancelReplay = cancelBench = false;
        result.setText(benchmark ? "Running six Vulkan scenes at 1080p…" :
                offscreen ? "Rendering without a display surface…" : "Checking Vulkan…");
        // Only touch Views on the UI thread. Replay an immutable recording on the worker.
        RenderNode scene = offscreen ? list.recordScene() : null;
        STORAGE.execute(() -> {
            String message;
            try {
                if (benchmark) message = runBench();
                else if (scene != null) message = replayScene(scene);
                else {
                    System.loadLibrary("smokevk");
                    message = vulkanInfo();
                }
            } catch (Exception | LinkageError e) {
                message = "Unavailable: " + e.getClass().getSimpleName();
            }
            String report = message;
            ui.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                busy(false);
                result.setText((benchmark ? cancelBench : cancelReplay) ? "Interrupted" : report);
            });
        });
    }

    // Only the APK's optional executable, using its default system Vulkan driver.
    private String runBench() throws IOException, InterruptedException {
        if (cancelBench) return "Interrupted";
        File log = new File(getFilesDir(), "dlbench-latest.txt");
        Process process = new ProcessBuilder(benchTool.getAbsolutePath(), "--scenes", SCENES,
                "--width", "1920", "--height", "1080", "--warmup", "1", "--seconds", "4")
                .redirectErrorStream(true).redirectOutput(log).start();
        boolean finished = false;
        try {
            process.getOutputStream().close();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
            while (!cancelBench && System.nanoTime() < deadline) {
                if (process.waitFor(200, TimeUnit.MILLISECONDS)) {
                    finished = true;
                    break;
                }
            }
        } finally {
            if (!finished) {
                process.destroyForcibly();
                if (!process.waitFor(3, TimeUnit.SECONDS)) throw new IOException("Cannot stop dlbench");
            }
        }
        if (cancelBench) return "Interrupted";
        return benchReport(log, process.exitValue(), !finished);
    }

    private static String benchReport(File log, int exit, boolean timeout) throws IOException {
        Map<String, String> rows = new HashMap<>();
        Matcher sample = Pattern.compile("DLBENCH result scene=(\\w+) frames=[1-9]\\d* .* "
                + "avg_ms=(\\d+\\.\\d+) .* gpu_ms=(-|\\d+\\.\\d+) .* check=(\\w+)").matcher("");
        Matcher error = Pattern.compile("DLBENCH error scene=(\\S+) msg=(.*)").matcher("");
        boolean done = false;
        String current = "startup", problem = "";
        try (BufferedReader reader = Files.newBufferedReader(log.toPath())) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("DLBENCH start scene=")) {
                    current = line.substring("DLBENCH start scene=".length());
                } else if (sample.reset(line).matches()) {
                    boolean valid = "ok".equals(sample.group(4)) && Double.parseDouble(sample.group(2)) > 0;
                    rows.put(sample.group(1), sample.group(2) + " / " + sample.group(3)
                            + (valid ? " OK" : " INVALID"));
                } else if (error.reset(line).matches()) {
                    if ("-".equals(error.group(1))) problem = error.group(2);
                    else rows.put(error.group(1), "ERROR " + error.group(2));
                } else if (line.equals("DLBENCH done")) done = true;
            }
        }
        StringBuilder out = new StringBuilder("Vulkan 1080p · avg / GPU (ms)");
        if (timeout) out.append("\nTimeout at ").append(current);
        else if (exit != 0 || !done) out.append("\nIncomplete · exit ").append(exit)
                .append(done ? "" : " at " + current);
        if (!problem.isEmpty()) out.append('\n').append(problem);
        for (String scene : SCENES.split(",")) {
            out.append('\n').append(scene).append("  ").append(rows.getOrDefault(scene, "missing"));
        }
        return out.toString();
    }

    // Measure completed HWUI work, not on-screen FPS. One request in flight, no readback.
    private String replayScene(RenderNode scene) throws Exception {
        int width = scene.getWidth(), height = scene.getHeight() - 256;
        try (HardwareBuffer buffer = HardwareBuffer.create(width, height, HardwareBuffer.RGBA_8888,
                1, HardwareBuffer.USAGE_GPU_COLOR_OUTPUT | HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE);
             HardwareBufferRenderer renderer = new HardwareBufferRenderer(buffer)) {
            renderer.setContentRoot(scene);
            long start = System.nanoTime();
            int count = 0, frame = 0;
            boolean warm = true;
            while (!cancelReplay) {
                scene.setTranslationY(-((frame++ * 13) & 255));
                CompletableFuture<HardwareBufferRenderer.RenderResult> next = new CompletableFuture<>();
                renderer.obtainRenderRequest().draw(Runnable::run, next::complete);
                HardwareBufferRenderer.RenderResult drawn = next.get(3, TimeUnit.SECONDS);
                try (SyncFence fence = drawn.getFence()) {
                    if (drawn.getStatus() != HardwareBufferRenderer.RenderResult.SUCCESS
                            || !fence.await(Duration.ofSeconds(2))) return "Render or fence failed";
                }
                long now = System.nanoTime();
                if (warm) {
                    if (now - start >= 1_000_000_000L) { warm = false; start = now; }
                } else {
                    count++;
                    if (now - start < 5_000_000_000L) continue;
                    return String.format(Locale.ROOT, "Offscreen HWUI %dx%d\n%d in %.3f s · %.2f/s",
                            width, height, count, (now - start) / 1e9, count * 1e9 / (now - start));
                }
            }
            return "Interrupted";
        }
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
    private void startRun(boolean scrolling) {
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
        busy(true);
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
        result.setText("Warming up + 30 s");
        if (scrolling) {
            list.setSelection(0);
            list.setVisibility(View.VISIBLE);
            scrollOffset = 0;
            motion = ValueAnimator.ofInt(0, 63_000);
            motion.setDuration(Math.round(31_500 / ValueAnimator.getDurationScale()));
            motion.addUpdateListener(animation -> {
                int offset = (int) animation.getAnimatedValue();
                list.scrollListBy(offset - scrollOffset);
                scrollOffset = offset;
            });
        } else {
            float distance = 44 * getResources().getDisplayMetrics().density;
            motion = ObjectAnimator.ofFloat(counter, View.TRANSLATION_X, -distance, distance);
            motion.setDuration(700);
            motion.setRepeatMode(ValueAnimator.REVERSE);
            motion.setRepeatCount(ValueAnimator.INFINITE);
        }
        motion.setInterpolator(new LinearInterpolator());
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
        motion.cancel();
        boolean scrolling = list.getVisibility() == View.VISIBLE;
        list.setVisibility(View.GONE);
        counter.setTranslationX(0);
        busy(false);
        if (scrolling && complete) {
            if (list.getFirstVisiblePosition() <= 0 || !list.canScrollVertically(1)) {
                result.setText("Incomplete scroll");
                return;
            }
            policy = "List row " + list.getFirstVisiblePosition() + " · " + policy;
        }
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
        if (!focused) {
            cancelReplay = true;
            stopRun(false);
        }
    }

    @Override protected void onPause() {
        cancelReplay = true;
        stopRun(false);
        super.onPause();
    }

    @Override protected void onStop() {
        cancelBench = true;
        super.onStop();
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
