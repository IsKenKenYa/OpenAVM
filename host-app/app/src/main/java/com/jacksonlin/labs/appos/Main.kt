// SPDX-License-Identifier: AGPL-3.0-only
package com.jacksonlin.labs.appos

import androidx.annotation.Keep

/** Static ABI required by AppOS 534fd482 loader/app/jni/gfx_jni.c. No Activity or UI. */
@Keep
internal object Main {
    @JvmStatic external fun gfxStart(surface: Any, width: Int, height: Int, density: Int, name: String): Int
    @JvmStatic external fun gfxSetWindow(surface: Any): Int
    @JvmStatic external fun gfxStatus(): String
    @JvmStatic external fun gfxInput(quads: IntArray, n: Int): Int

    // JNI resolves both callbacks on startup. Deny diagnostic pixel access and gesture playback.
    @JvmStatic fun readback(@Suppress("UNUSED_PARAMETER") xy: IntArray): IntArray = intArrayOf(-1)
    @JvmStatic fun gesture(@Suppress("UNUSED_PARAMETER") steps: IntArray): Int = -1
}
