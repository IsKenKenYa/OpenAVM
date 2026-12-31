// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.os.FileObserver
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.util.Log
import androidx.core.graphics.createBitmap
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openavm.BuildConfig

private const val TAG = "OpenAvmPreview"
private const val HEADER = 16
private val runId = Regex("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}|[a-f0-9]{32}")

internal fun appOsPreviewToken(id: String): String? =
    id.takeIf(runId::matches)?.replace("-", "")

internal data class AppOsPreviewFormat(val width: Int, val height: Int, val format: Int, val color: Int) {
    val bytes get() = width * height * 4
}

// DP11 screencap writes four little-endian words followed by tightly packed rows.
internal fun appOsPreviewHeader(header: ByteArray, length: Long): AppOsPreviewFormat? {
    if (header.size != HEADER) return null
    val data = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
    val frame = AppOsPreviewFormat(data.int, data.int, data.int, data.int)
    if (frame.width !in 1..4096 || frame.height !in 1..4096 ||
        frame.width * frame.height > 4 * 1024 * 1024 ||
        frame.format !in 1..2 || frame.color !in 0..2 || length != HEADER.toLong() + frame.bytes
    ) return null
    return frame
}

private val privateMode get() = OsConstants.S_IRUSR or OsConstants.S_IWUSR
private val safeOpen get() = OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC or OsConstants.O_NONBLOCK

private fun StructStat.privateFile() = st_uid == Process.myUid() && st_nlink == 1L &&
    st_mode == (OsConstants.S_IFREG or privateMode)

private fun File.statOrNull(): StructStat? = try {
    Os.lstat(path)
} catch (e: ErrnoException) {
    if (e.errno != OsConstants.ENOENT) throw e
    null
}

/** DISPLAY relies on VirtualDisplay and socket backpressure, without a second timer. */
internal enum class AppOsFrameCap(val fps: Int, val code: Char?) {
    DISPLAY(0, 'M'),
    LOW(10, '1'), DEFAULT(20, null), HIGH(30, '3'),
    FPS60(60, '6'), FPS90(90, '9'), FPS120(120, 'A'), FPS144(144, 'B'), FPS165(165, 'C');

    fun windowRate(peak: Float): Float = when {
        !peak.isFinite() || peak <= 0f -> 0f
        this == DISPLAY -> peak
        fps <= 30 -> 0f
        else -> minOf(fps.toFloat(), peak)
    }

    fun retryRate(peak: Float, sameResolution: List<Float>): Float {
        if (this != DISPLAY || !peak.isFinite()) return 0f
        return sameResolution.filter {
            it.isFinite() && kotlin.math.round(it) >= 120f && kotlin.math.round(it) < kotlin.math.round(peak)
        }.maxOrNull() ?: 0f
    }

    fun label(peak: Float): String = when {
        this != DISPLAY -> "$fps FPS"
        peak > 0 -> "跟随屏幕 · ${kotlin.math.round(peak).toInt()} Hz"
        else -> "跟随屏幕"
    }
}

// These are producer counters from the existing graphics status poll, not presented frames.
internal data class DesktopPosts(val atMs: Long, val swaps: Long, val posts: Long)

/** Some hosts ignore a peak request above their current policy ceiling. */
internal class PeakRateTrial(private val startedMs: Long) {
    private var previous: DesktopPosts? = null
    private var busyMs = 0L

    fun ready(sample: DesktopPosts, appHz: Int): Boolean {
        val last = previous
        previous = sample
        if (last == null) return false
        val elapsed = sample.atMs - last.atMs
        // A static screen, paused polling, or a counter reset breaks the streak.
        val busy = elapsed in 1..500 && appHz in 1..119 && last.swaps >= 0 && last.posts >= 0 &&
            minOf(sample.swaps - last.swaps, sample.posts - last.posts) >= 120 * elapsed / 1000.0
        busyMs = if (busy) busyMs + elapsed else 0L
        return sample.atMs - startedMs >= 6_000 && busyMs >= 3_000
    }
}

internal fun previewRequestBytes(
    token: String, trimCached: Boolean, screen: AppOsScreen = AppOsScreen.LEGACY,
    frameCap: AppOsFrameCap = AppOsFrameCap.DEFAULT,
): ByteArray {
    require(appOsPreviewToken(token) == token)
    // Keep the original marker at 20 FPS. A custom cap always carries both
    // mode and layout, even for the legacy screen, so no flag is ambiguous.
    val marker = buildString(35) {
        append(token)
        if (screen != AppOsScreen.LEGACY || frameCap.code != null) {
            append(if (trimCached) 'T' else 'N')
            append(screen.code)
            frameCap.code?.let { append(it) }
        } else if (trimCached) append('T')
    }
    return marker.toByteArray(Charsets.US_ASCII)
}

private fun requestPreview(
    request: File, token: String, trimCached: Boolean, screen: AppOsScreen, frameCap: AppOsFrameCap,
): StructStat {
    // Match the kernel's 120 s expiry if the app died before init could claim it.
    val stale = request.statOrNull()
    if (stale != null && stale.privateFile() && stale.st_size in 32L..35L &&
        System.currentTimeMillis() / 1000 - stale.st_mtime > 120L
    ) Files.deleteIfExists(request.toPath())
    val fd = Os.open(request.path, safeOpen or OsConstants.O_WRONLY or OsConstants.O_CREAT or
        OsConstants.O_EXCL, privateMode)
    try {
        val bytes = previewRequestBytes(token, trimCached, screen, frameCap)
        check(Os.write(fd, bytes, 0, bytes.size) == bytes.size)
        return Os.fstat(fd).also { check(it.privateFile() && it.st_size == bytes.size.toLong()) }
    } catch (e: Exception) {
        Files.deleteIfExists(request.toPath())
        throw e
    } finally {
        Os.close(fd)
    }
}

private fun FileDescriptor.fill(target: ByteBuffer) {
    while (target.hasRemaining()) {
        if (Os.read(this, target) <= 0) throw IOException("Truncated Guest frame")
    }
    target.flip()
}

private class PreviewReader {
    private var layout: AppOsPreviewFormat? = null
    private lateinit var pixels: ByteBuffer
    private lateinit var bitmap: Bitmap

    suspend fun display(file: File, id: String, onFrame: (String, Bitmap?) -> Unit) {
        val first = layout == null
        val fd = Os.open(file.path, safeOpen or OsConstants.O_RDONLY, 0)
        try {
            val stat = Os.fstat(fd)
            if (!stat.privateFile()) throw IOException("Untrusted Guest preview file")
            val header = ByteBuffer.allocate(HEADER)
            fd.fill(header)
            val frame = appOsPreviewHeader(header.array(), stat.st_size)
                ?: throw IOException("Invalid Guest preview layout")
            if (layout == null) {
                val color = if (frame.color == 2) ColorSpace.Named.DISPLAY_P3 else ColorSpace.Named.SRGB
                pixels = ByteBuffer.allocateDirect(frame.bytes)
                bitmap = createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888,
                    frame.format == 1, ColorSpace.get(color))
                if (bitmap.byteCount != frame.bytes) throw IOException("Unexpected bitmap stride")
                layout = frame
            } else if (layout != frame) {
                throw IOException("Guest preview layout changed during boot")
            }
            pixels.clear()
            fd.fill(pixels)
            if (Os.fstat(fd).st_size != stat.st_size) throw IOException("Guest frame changed during read")
        } finally {
            Os.close(fd)
        }
        // Never mutate a displayed bitmap from the IO coroutine. Reuse both buffers.
        withContext(Dispatchers.Main.immediate) {
            bitmap.copyPixelsFromBuffer(pixels)
            onFrame(id, bitmap)
        }
        if (first) Log.i(TAG, "Guest preview delivered run=$id layout=$layout")
    }
}

/** Only wrap the live init call. The kernel consumes the private marker before publishing a frame. */
internal suspend fun <T> withAppOsPreview(
    context: Context,
    id: String,
    onFrame: ((String, Bitmap?) -> Unit)?,
    trimCached: Boolean = false,
    screen: AppOsScreen = AppOsScreen.LEGACY,
    frameCap: AppOsFrameCap = AppOsFrameCap.DEFAULT,
    block: suspend () -> T,
): T {
    if (onFrame == null) return block()
    check(BuildConfig.APPOS_RUNTIME && BuildConfig.DEBUG)
    val token = requireNotNull(appOsPreviewToken(id))
    return withContext(Dispatchers.IO) {
        val cache = context.cacheDir.canonicalFile
        check(cache == context.dataDir.canonicalFile.resolve("cache"))
        val request = cache.resolve("openavm-preview.request")
        val output = cache.resolve("openavm-preview-$token.raw")
        check(Files.notExists(output.toPath(), NOFOLLOW_LINKS)) { "Guest 预览文件已存在" }
        val updates = Channel<Unit>(Channel.CONFLATED)
        val observer = object : FileObserver(cache, FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                if (path == output.name) updates.trySend(Unit)
            }
        }
        val marker = requestPreview(request, token, trimCached, screen, frameCap)
        try {
            observer.startWatching()
            val worker = launch {
                val reader = PreviewReader()
                try {
                    for (event in updates) {
                        if (Files.notExists(request.toPath(), NOFOLLOW_LINKS)) reader.display(output, id, onFrame)
                    }
                } catch (e: IOException) {
                    Log.e(TAG, "Guest preview stopped", e)
                    withContext(Dispatchers.Main.immediate) { onFrame(id, null) }
                } catch (e: ErrnoException) {
                    Log.e(TAG, "Guest preview unavailable", e)
                    withContext(Dispatchers.Main.immediate) { onFrame(id, null) }
                }
            }
            try {
                block()
            } finally {
                observer.stopWatching()
                updates.close()
                withContext(NonCancellable) { worker.cancelAndJoin() }
            }
        } finally {
            try {
                val current = request.statOrNull()
                if (current != null && current.st_dev == marker.st_dev && current.st_ino == marker.st_ino) {
                    Files.deleteIfExists(request.toPath())
                }
                Files.deleteIfExists(output.toPath())
                Files.deleteIfExists(File(cache, output.name + ".part").toPath())
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) { onFrame(id, null) }
            }
        }
    }
}
