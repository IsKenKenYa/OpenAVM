// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import kotlin.math.roundToInt

/** One immutable mode for both Ranchu and the host window throughout a boot. */
internal data class AppOsGpuDisplay(
    val width: Int, val height: Int, val density: Int, val hz: Int, val vulkan: Boolean = false,
) {
    init {
        require(width > 0 && height > 0 && density > 0 && hz in 10..240)
    }

    /** Ranchu accepts a window-sized mode. Downsample both axes by the same
     * integer so the fitted short edge stays within budget and text keeps its dp size. */
    fun fitWindow(windowWidth: Int, windowHeight: Int): AppOsGpuDisplay {
        val short = minOf(windowWidth, windowHeight)
        if (short <= 0) return this
        val budget = minOf(width, height)
        val divisor = 1 + (short - 1) / budget
        val dpi = (density.toDouble() * (short / divisor) / budget).roundToInt()
        if (dpi <= 0) return this
        return copy(width = windowWidth / divisor, height = windowHeight / divisor, density = dpi)
    }

    companion object {
        fun physical(w: Int, h: Int, dpi: Int, rotation: Int, hz: Int): AppOsGpuDisplay? {
            if (w <= 0 || h <= 0 || dpi <= 0) return null
            return when (rotation) {
                android.view.Surface.ROTATION_0, android.view.Surface.ROTATION_180 -> AppOsGpuDisplay(w, h, dpi, hz)
                android.view.Surface.ROTATION_90, android.view.Surface.ROTATION_270 -> AppOsGpuDisplay(h, w, dpi, hz)
                else -> null
            }
        }

        fun fitted(screen: AppOsScreen, hz: Int): AppOsGpuDisplay {
            val dpi = when (minOf(screen.width, screen.height)) {
                512 -> 220
                640 -> 280
                else -> 240
            }
            return AppOsGpuDisplay(screen.width, screen.height, dpi, hz)
        }
    }
}

/** Layouts accepted by the Guest recorder. One layout is fixed for the lifetime of a stream. */
internal enum class AppOsScreen(val code: Char, val width: Int, val height: Int) {
    LEGACY('L', 1024, 768),
    PHONE('P', 640, 1184),
    TALL('T', 640, 1280),
    LONG('X', 640, 1376),
    HD('H', 640, 1136),
    COMPACT('C', 640, 1024),
    TABLET('D', 768, 1024),
    SQUARE('S', 768, 768),
    WIDE('W', 1136, 640),
    CINEMA('F', 1376, 640),
    ULTRAWIDE('U', 1536, 512);

    // DP11 projects its logical display into the centre of a 1024x768
    // headless output. InputReader still expects the *physical* touch panel.
    // A raw, uncropped fallback screenshot already has panel coordinates.
    private val projectedWidth = minOf(1024, width * 768 / height)
    private val projectedLeft = (1024 - projectedWidth) / 2
    private val projectedHeight = minOf(768, height * 1024 / width)
    private val projectedTop = (768 - projectedHeight) / 2

    fun panelX(x: Float, frameWidth: Int, frameHeight: Int): Float {
        if (frameWidth * height != frameHeight * width) return x
        return (projectedLeft + x * projectedWidth) / 1024f
    }

    fun panelY(y: Float, frameWidth: Int, frameHeight: Int): Float {
        if (frameWidth * height != frameHeight * width) return y
        return (projectedTop + y * projectedHeight) / 768f
    }

    companion object {
        /** Window metrics include system bars. Reserve both 48 dp preview controls before fitting. */
        fun fromWindow(
            width: Int, height: Int, left: Int, top: Int, right: Int, bottom: Int, toolbar: Int,
        ): AppOsScreen {
            if (width <= 0 || height <= 0 || minOf(left, top, right, bottom, toolbar) < 0) return LEGACY
            val availableWidth = width.toLong() - left - right
            val availableHeight = height.toLong() - top - bottom - 2L * toolbar
            if (availableWidth <= 0 || availableHeight <= 0) return LEGACY
            return fit(availableWidth.toInt(), availableHeight.toInt())
        }

        /** Maximize the fraction of the viewport occupied by an uncropped FIT_CENTER image. */
        fun fit(width: Int, height: Int): AppOsScreen {
            if (width <= 0 || height <= 0) return LEGACY
            return entries.maxBy { screen ->
                val across = width.toDouble() * screen.height
                val down = height.toDouble() * screen.width
                minOf(across, down) / maxOf(across, down)
            }
        }
    }
}
