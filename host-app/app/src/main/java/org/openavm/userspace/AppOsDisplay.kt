// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import android.graphics.Bitmap
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.core.graphics.createBitmap
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val TAG = "OpenAvmDisplay"
private const val FRAME_TIMEOUT_MS = 2_000L

/** Count host deliveries in non-overlapping seconds from the first frame.
 * Ignore the last, possibly incomplete second. No per-frame allocations. */
internal class AppOsDeliveryPeak {
    private var start = 0L
    private var count = 0
    private var peak = 0

    fun delivered(time: Long) {
        if (count == 0) start = time
        val seconds = (time - start) / 1000
        if (seconds > 0) {
            peak = maxOf(peak, count)
            start += seconds * 1000
            count = 0
        }
        count++
    }

    fun completedPeak(time: Long): Int = if (time - start >= 1000) maxOf(peak, count) else peak
}

/** Idle displays send nothing. Once a header starts, one deadline covers the entire frame. */
internal class AppOsDisplayReader(
    private val now: () -> Long,
    screen: AppOsScreen = AppOsScreen.LEGACY,
    private val read: suspend (target: ByteBuffer, deadline: Long) -> Unit,
) {
    val layout = AppOsPreviewFormat(screen.width, screen.height, format = 2, color = 1)
    private val header = ByteBuffer.allocate(16)
    private val pixels by lazy(LazyThreadSafetyMode.NONE) { ByteBuffer.allocateDirect(layout.bytes) }

    private suspend fun fill(buffer: ByteBuffer, initialDeadline: Long): Long {
        var deadline = initialDeadline
        buffer.clear()
        while (buffer.hasRemaining()) {
            currentCoroutineContext().ensureActive()
            val before = buffer.position()
            read(buffer, deadline)
            if (buffer.position() <= before) throw IOException("Guest display EOF")
            val time = now()
            if (time >= deadline) throw IOException("Incomplete Guest frame timed out")
            if (deadline == Long.MAX_VALUE) deadline = time + FRAME_TIMEOUT_MS
        }
        buffer.flip()
        return deadline
    }

    // The buffer belongs to this reader and remains valid only until the next call.
    suspend fun next(): ByteBuffer {
        val deadline = fill(header, Long.MAX_VALUE)
        if (appOsPreviewHeader(header.array(), header.capacity().toLong() + layout.bytes) != layout) {
            throw IOException("Invalid Guest display layout")
        }
        fill(pixels, deadline)
        return pixels
    }
}

// RGBX has no power-state metadata. Check the entire frame on the reader thread
// before publication, stopping at the first nonblack pixel. Leave the cursor intact.
internal fun isBlackAppOsFrame(pixels: ByteBuffer): Boolean {
    if (!pixels.hasRemaining() || pixels.remaining() % 4 != 0) return false
    val rgb = if (pixels.order() == ByteOrder.BIG_ENDIAN) -256 else 0x00ffffff
    var index = pixels.position()
    while (index < pixels.limit()) {
        if ((pixels.getInt(index) and rgb) != 0) return false
        index += 4
    }
    return true
}

internal suspend fun receiveAppOsDisplay(
    fd: FileDescriptor,
    runId: String,
    screen: AppOsScreen,
    input: AppOsInput?,
    onDisplay: (String, Bitmap?) -> Unit,
) {
    val reader = AppOsDisplayReader(SystemClock::elapsedRealtime, screen) { target, deadline ->
        awaitAppOsFd(fd, OsConstants.POLLIN, deadline)
        Os.read(fd, target)
    }
    val layout = reader.layout
    var bitmap: Bitmap? = null
    var frames = 0L
    var first = 0L
    var last = 0L
    var longest = 0L
    val peak = AppOsDeliveryPeak()
    try {
        while (true) {
            val pixels = reader.next()
            val black = input != null && isBlackAppOsFrame(pixels)
            val image = bitmap ?: createBitmap(layout.width, layout.height, Bitmap.Config.ARGB_8888, false).also {
                if (it.byteCount != layout.bytes) throw IOException("Unexpected Guest bitmap stride")
                bitmap = it
            }
            // The view retains this bitmap. Finish the copy on its thread before invalidation.
            withContext(Dispatchers.Main.immediate) {
                image.copyPixelsFromBuffer(pixels)
                input?.onFrame(image, black)
                onDisplay(runId, image)
            }
            val time = SystemClock.elapsedRealtime()
            peak.delivered(time)
            if (frames == 0L) {
                first = time
                Log.i(TAG, "Guest display first frame run=$runId layout=$layout")
            } else {
                longest = maxOf(longest, time - last)
            }
            last = time
            frames++
        }
    } finally {
        // Includes idle intervals. These numbers measure delivery, not compositor FPS.
        val interval = if (frames > 1) (last - first) / (frames - 1) else 0L
        Log.i(TAG, "Guest display stopped run=$runId frames=$frames spanMs=${last - first} " +
            "meanIntervalMs=$interval maxIntervalMs=$longest " +
            "peakDeliveredPerSec=${peak.completedPeak(SystemClock.elapsedRealtime())}")
    }
}
