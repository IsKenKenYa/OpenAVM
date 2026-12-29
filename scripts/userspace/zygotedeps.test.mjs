// SPDX-License-Identifier: AGPL-3.0-only
import assert from 'node:assert/strict';
import test from 'node:test';
import { lookupPreloadClass } from './zygotedeps.mjs';

test('match the native diagnostic IDs and retain original line numbers', () => {
    const lines = ['# header', '', 'android.graphics.Typeface', 'android.net.rtp.RtpStream',
        'com.android.internal.dev.perfetto.sdk.PerfettoTrack'];
    for (const [id, line] of [['368aac36', 3], ['7df78cb1', 4], ['07726f5a', 5]]) {
        assert.deepEqual(lookupPreloadClass(lines, id), { line, name: lines[line - 1] });
    }
});

test('never resolve malformed, unknown, empty or ambiguous class IDs', () => {
    const name = 'android.net.rtp.RtpStream';
    for (const id of ['', '00000000', '7df78cb1a', 'not-a-class', 'ffffffff']) {
        assert.throws(() => lookupPreloadClass([name], id));
    }
    assert.throws(() => lookupPreloadClass([name, name], '7df78cb1'), /found 2/);
    assert.throws(() => lookupPreloadClass(['# ' + name], '7df78cb1'), /found 0/);
});
