// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import android.graphics.Bitmap
import android.hardware.HardwareBuffer
import android.media.Image
import android.media.ImageWriter
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.core.graphics.createBitmap
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openavm.nativebridge.OpenAvmNativeBridge

private const val TAG = "OpenAvmDisplay"
private const val FRAME_TIMEOUT_MS = 2_000L
internal enum class AppOsFramePath { BITMAP, PLANE, SHARED }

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

    // Do not hold a BufferQueue slot while an idle Guest waits for input.
    suspend fun begin(): Long {
        val deadline = fill(header, Long.MAX_VALUE)
        if (appOsPreviewHeader(header.array(), header.capacity().toLong() + layout.bytes) != layout) {
            throw IOException("Invalid Guest display layout")
        }
        return deadline
    }

    suspend fun payload(deadline: Long, destination: ByteBuffer?): ByteBuffer {
        val target = destination ?: pixels
        if (target.capacity() != layout.bytes || !target.isDirect || target.isReadOnly) {
            throw IOException("Invalid Guest pixel destination")
        }
        fill(target, deadline)
        return target
    }

    suspend fun next(destination: () -> ByteBuffer? = { null }): ByteBuffer = payload(begin(), destination())
}

// The producer replies only after synchronously unlocking the shared slot.
// On rejection this same frame follows on the original stream.
internal fun appOsSharedResult(code: Int): Boolean? = when (code) {
    0 -> null
    1 -> false
    2 -> true
    else -> throw IOException("Invalid Guest buffer reply")
}

private class AppOsDisplayBuffers(private val socket: ParcelFileDescriptor) {
    private val message = ByteArray(2)
    private var enabled = OpenAvmNativeBridge.ensureLoaded().isSuccess

    private fun borrow(image: Image): HardwareBuffer? {
        // Never call getPlanes() before the producer releases the handle:
        // it would lock the very same gralloc allocation for CPU access.
        try {
            image.fence.use { fence ->
                if (fence.isValid && !fence.await(Duration.ofMillis(150))) {
                    Log.w(TAG, "Guest display acquire fence timed out")
                    return null
                }
            }
            return image.hardwareBuffer
        } catch (e: Exception) {
            Log.w(TAG, "Guest hardware buffer unavailable", e)
            return null
        }
    }

    suspend fun write(image: Image?, deadline: Long): Boolean? {
        val fd = socket.fileDescriptor
        awaitAppOsFd(fd, OsConstants.POLLOUT, deadline)
        val handle = if (enabled && image != null) borrow(image) else null
        handle.use {
            message[0] = if (it == null) 0 else 1
            if (Os.write(fd, message, 0, 1) != 1) throw IOException("Guest buffer request failed")
            if (it == null) {
                if (image != null) enabled = false
                return null
            }
            val status = OpenAvmNativeBridge.nativeSendHardwareBuffer(it, socket.fd)
            if (status != 0) throw IOException("Guest handle transfer failed: $status")
            awaitAppOsFd(fd, OsConstants.POLLIN, deadline)
            if (Os.read(fd, message, 0, message.size) != 1) throw IOException("Invalid Guest buffer reply size")
            val black = appOsSharedResult(message[0].toInt())
            if (black == null) {
                enabled = false
                Log.w(TAG, "Guest gralloc import rejected, using packed frames")
            }
            return black
        }
    }
}

/** The live protocol is packed RGBX with X=255. A padded plane cannot be
 * filled by a single stream read. Never consume bytes of the next frame. */
internal fun appOsPackedPlane(
    layout: AppOsPreviewFormat, buffer: ByteBuffer, rowStride: Int, pixelStride: Int,
): ByteBuffer? {
    if (pixelStride != 4 || rowStride != layout.width * 4 ||
        !buffer.isDirect || buffer.isReadOnly || buffer.remaining() < layout.bytes
    ) return null
    return buffer.slice(buffer.position(), layout.bytes)
}

/** Platform ImageWriter operations, kept behind a seam for JVM retry/release tests. */
internal interface AppOsImageQueue : AutoCloseable {
    fun dequeue(): Any
    fun plane(image: Any): ByteBuffer?
    fun present(image: Any)
}

private class AppOsImageWriterQueue(
    private val writer: ImageWriter,
    private val layout: AppOsPreviewFormat,
) : AppOsImageQueue {
    override fun dequeue(): Any = writer.dequeueInputImage()

    override fun plane(image: Any): ByteBuffer? {
        val plane = (image as Image).planes.single()
        return checkNotNull(appOsPackedPlane(layout, plane.buffer, plane.rowStride, plane.pixelStride)) {
            "Unsupported Guest plane row=${plane.rowStride} pixel=${plane.pixelStride}"
        }
    }

    override fun present(image: Any) {
        writer.queueInputImage(image as Image)
    }

    override fun close() = writer.close()
}

/** Retry a failed Surface writer after a short cooldown, or immediately for a new attachment. */
internal class AppOsSurfaceRetry(private val delayMs: Long = 1_000L) {
    private var failedAt: Long? = null

    fun allow(nowMs: Long): Boolean {
        val at = failedAt ?: return true
        return nowMs - at >= delayMs
    }

    fun failed(nowMs: Long) { failedAt = nowMs }
    fun succeeded() { failedAt = null }
    fun reset() { failedAt = null }
}

/** Android owns the graphics buffers, presentation queue and release fences.
 * The IO coroutine dequeues and presents; a lifecycle watcher may release the
 * queue concurrently so a blocked dequeueInputImage unblocks on detach/stop. */
internal class AppOsSurfaceWriter<A : Any>(
    private val open: (A) -> AppOsImageQueue?,
    private val now: () -> Long = { SystemClock.elapsedRealtime() },
    private val retry: AppOsSurfaceRetry = AppOsSurfaceRetry(),
    private val log: (String, Throwable) -> Unit = { message, error -> Log.w(TAG, message, error) },
) : AutoCloseable {
    private val lock = Any()
    private var attachment: A? = null
    private var queue: AppOsImageQueue? = null
    private var pending: Any? = null
    private var generation = 0L
    private var releaseAfterFrame = false

    fun acquire(next: A?): Any? {
        var oldQueue: AppOsImageQueue? = null
        var active: AppOsImageQueue? = null
        var activeGeneration = 0L
        var failure: RuntimeException? = null
        synchronized(lock) {
            if (releaseAfterFrame) {
                oldQueue = queue
                queue = null
                pending = null
                attachment = null
                generation++
                retry.reset()
                releaseAfterFrame = false
            }
            if (next !== attachment) {
                if (queue != null) oldQueue = queue
                queue = null
                pending = null
                attachment = next
                generation++
                retry.reset()
            }
            if (next != null && retry.allow(now())) {
                var current = queue
                if (current == null) {
                    try {
                        current = open(next)
                    } catch (e: RuntimeException) {
                        failure = e
                        current = null
                    }
                    if (current == null) {
                        retry.failed(now())
                    } else {
                        queue = current
                        generation++
                    }
                }
                if (current != null) {
                    active = current
                    activeGeneration = generation
                }
            }
        }
        closeQuietly(oldQueue)
        failure?.let { log("Guest Surface unavailable, using bitmap", it) }
        val target = active ?: return null
        try {
            val image = target.dequeue()
            var stale = false
            synchronized(lock) {
                if (queue !== target || generation != activeGeneration) {
                    stale = true
                } else {
                    pending = image
                    retry.succeeded()
                }
            }
            if (stale) {
                // The Surface was detached while dequeueInputImage was waiting.
                try {
                    (image as? AutoCloseable)?.close()
                } catch (_: RuntimeException) {
                    // The released queue may already own the abandoned image.
                }
                return null
            }
            return image
        } catch (e: RuntimeException) {
            fail(target, activeGeneration)
            log("Guest Surface dequeue failed, using bitmap", e)
            return null
        }
    }

    fun plane(): ByteBuffer? {
        val image: Any
        val target: AppOsImageQueue
        val activeGeneration: Long
        synchronized(lock) {
            image = pending ?: return null
            target = queue ?: return null
            activeGeneration = generation
        }
        try {
            return target.plane(image)
        } catch (e: RuntimeException) {
            fail(target, activeGeneration)
            log("Guest Surface mapping failed, using bitmap", e)
            return null
        }
    }

    fun present(): Boolean {
        val image: Any
        val target: AppOsImageQueue
        val activeGeneration: Long
        synchronized(lock) {
            image = pending ?: return false
            target = queue ?: return false
            activeGeneration = generation
        }
        try {
            target.present(image)
            synchronized(lock) {
                if (pending === image) pending = null
                if (queue === target && generation == activeGeneration) retry.succeeded()
            }
            return true
        } catch (e: RuntimeException) {
            // queueInputImage may already have invalidated the plane. Drop
            // this frame and retry the same Surface after the retry cooldown.
            fail(target, activeGeneration)
            log("Guest Surface lost during presentation", e)
            return false
        }
    }

    val acquired: Boolean get() = synchronized(lock) { pending != null }

    /** Called by the surface watcher when the host no longer owns [next]. */
    fun releaseUnless(next: A?) {
        var oldQueue: AppOsImageQueue? = null
        synchronized(lock) {
            if (attachment === next && !releaseAfterFrame) return
            if (pending != null) {
                // A frame is between dequeue and present/plane. Let it finish
                // on the live writer; the next acquire or close releases it.
                releaseAfterFrame = true
                attachment = null
                generation++
                retry.reset()
                return
            }
            releaseAfterFrame = false
            oldQueue = queue
            queue = null
            pending = null
            attachment = null
            generation++
            retry.reset()
        }
        closeQuietly(oldQueue)
    }

    private fun fail(target: AppOsImageQueue, activeGeneration: Long) {
        var oldQueue: AppOsImageQueue? = null
        synchronized(lock) {
            if (queue === target && generation == activeGeneration) {
                oldQueue = queue
                queue = null
                pending = null
                generation++
                retry.failed(now())
            }
        }
        closeQuietly(oldQueue)
    }

    private fun closeQuietly(target: AppOsImageQueue?) {
        if (target == null) return
        try {
            target.close()
        } catch (e: RuntimeException) {
            log("Guest Surface release failed", e)
        }
    }

    override fun close() {
        var oldQueue: AppOsImageQueue? = null
        synchronized(lock) {
            oldQueue = queue
            queue = null
            pending = null
            attachment = null
            generation++
            retry.reset()
            releaseAfterFrame = false
        }
        closeQuietly(oldQueue)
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
    buffers: ParcelFileDescriptor?,
    runId: String,
    screen: AppOsScreen,
    input: AppOsInput?,
    onDisplay: (String, Bitmap, AppOsFramePath) -> Unit,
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
    val surface = AppOsSurfaceWriter<AppOsInput.Attachment>(
        open = { attachment ->
            AppOsImageWriterQueue(
                ImageWriter.Builder(attachment.surface)
                    .setWidthAndHeight(layout.width, layout.height)
                    .setHardwareBufferFormat(HardwareBuffer.RGBA_8888)
                    .setUsage(HardwareBuffer.USAGE_CPU_WRITE_OFTEN or HardwareBuffer.USAGE_CPU_READ_RARELY)
                    .setMaxImages(1).build(),
                layout,
            )
        },
    )
    val shared = buffers?.let(::AppOsDisplayBuffers)
    val watcherJob = SupervisorJob()
    val watcher = input?.let { source ->
        CoroutineScope(watcherJob + Dispatchers.IO).launch {
            source.displaySurfaces.collect { next -> surface.releaseUnless(next) }
        }
    }
    var queued = 0L
    var dropped = 0L
    try {
        while (true) {
            val deadline = reader.begin()
            // A detached Surface falls back to packed bitmap frames; the
            // writer closes on this next header before any BufferQueue wait.
            val attachment = if (bitmap == null) null else input?.displaySurface
            val slot = surface.acquire(attachment) as Image?
            val sharedBlack = shared?.write(slot, deadline)
            val pixels = if (sharedBlack == null) reader.payload(deadline, surface.plane()) else null
            val black = sharedBlack ?: (input != null && isBlackAppOsFrame(checkNotNull(pixels)))
            val image = bitmap ?: createBitmap(layout.width, layout.height, Bitmap.Config.ARGB_8888, false).also {
                if (it.byteCount != layout.bytes) throw IOException("Unexpected Guest bitmap stride")
                bitmap = it
            }
            val path = when {
                sharedBlack != null -> AppOsFramePath.SHARED
                surface.acquired -> AppOsFramePath.PLANE
                else -> AppOsFramePath.BITMAP
            }
            if (path != AppOsFramePath.BITMAP) {
                if (!surface.present()) {
                    dropped++
                    continue
                }
                if (++queued == 1L) Log.i(TAG, "Guest display BufferQueue active run=$runId")
            }
            withContext(Dispatchers.Main.immediate) {
                // After queueing, only the platform can access the plane.
                if (path == AppOsFramePath.BITMAP) image.copyPixelsFromBuffer(checkNotNull(pixels))
                input?.onFrame(image, black, if (path == AppOsFramePath.BITMAP) null else attachment)
                onDisplay(runId, image, path)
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
        watcher?.cancel()
        watcherJob.cancel()
        surface.close()
        // Includes idle intervals. These numbers measure delivery, not compositor FPS.
        val interval = if (frames > 1) (last - first) / (frames - 1) else 0L
        Log.i(TAG, "Guest display stopped run=$runId frames=$frames spanMs=${last - first} " +
            "queued=$queued bitmap=${frames - queued} dropped=$dropped meanIntervalMs=$interval maxIntervalMs=$longest " +
            "peakDeliveredPerSec=${peak.completedPeak(SystemClock.elapsedRealtime())}")
    }
}
