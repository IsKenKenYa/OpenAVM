// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.guestsmoke;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** Small, permission-free Guest fixture. A visible increment acknowledges a completed disk write. */
public final class MainActivity extends Activity {
    private static final Executor STORAGE = Executors.newSingleThreadExecutor();
    private static final String KEY = "taps";
    private TextView counter;
    private Button button;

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
        setContentView(page);
        update(false);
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
