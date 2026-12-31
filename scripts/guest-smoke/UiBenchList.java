/*
 * Copyright (C) 2015, 2017 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
// SPDX-License-Identifier: Apache-2.0
// OpenAVM adapts AOSP UiBench's FadingEdgeListActivity, FadingEdgeListFragment
// and TextUtils to a plain ListView. A longer list keeps the 30 s run in bounds.
package org.openavm.guestsmoke;

import android.content.Context;
import android.graphics.RenderNode;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.ListView;
import java.util.Random;

final class UiBenchList extends ListView {
    private static final int STRING_COUNT = 1200;
    private static final String[] ROWS = buildSimpleStringList(40);

    UiBenchList(Context context) {
        super(context);
        setBackgroundColor(0xfff4f7ff);
        setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_list_item_1, ROWS));
        setVerticalFadingEdgeEnabled(true);
        setFadingEdgeLength(500);
    }

    // Reuse the same rows for an offscreen, display-independent HWUI workload.
    RenderNode recordScene() {
        int w = 1080, h = 2400 + 256;
        UiBenchList source = new UiBenchList(getContext());
        source.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        source.layout(0, 0, w, h);
        RenderNode scene = new RenderNode("UiBenchList");
        scene.setPosition(0, 0, w, h);
        source.draw(scene.beginRecording());
        scene.endRecording();
        return scene;
    }

    private static String randomWord(Random random, int length) {
        String result = "";
        for (int j = 0; j < length; j++) {
            // add random letter
            int base = random.nextInt(2) == 0 ? 'A' : 'a';
            result += (char)(random.nextInt(26) + base);
        }
        return result;
    }

    private static String[] buildSimpleStringList(int stringLength) {
        String[] strings = new String[STRING_COUNT];
        Random random = new Random(0);
        for (int i = 0; i < strings.length; i++) {
            strings[i] = randomWord(random, stringLength);
        }
        return strings;
    }
}
