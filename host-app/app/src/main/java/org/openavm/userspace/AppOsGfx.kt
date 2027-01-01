// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import android.os.Trace
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

// MT6989 alone also matches devices on which this transport was never measured.
internal fun isV2417A(model: String, device: String, soc: String): Boolean =
    model.trim().equals("V2417A", ignoreCase = true) &&
        device.trim().equals("PD2417", ignoreCase = true) &&
        soc.trim().equals("MT6989", ignoreCase = true)

// A request only. The runtime checks the page size, both peers and the Guest driver at boot.
internal fun requestAsg(mode: String, model: String, device: String, soc: String): Boolean =
    mode == "true" || (mode == "auto" && isV2417A(model, device, soc))

// AppOS permits 64 characters for this private socket. Keep the full nonce.
internal fun desktopHost(
    hz: Int, vulkan: Boolean, nonce: UUID, asg: Boolean = false, immediate: Boolean = false,
): String {
    require(hz in 10..240)
    val mode = when {
        !vulkan -> ""
        asg -> "vk.asg."
        else -> "vk."
    }
    val submit = if (vulkan && immediate) "imm." else ""
    return "openavm.desktop.$hz.$mode$submit" + nonce.toString().replace("-", "")
}

// The renderer owns this nonce. Pass it to the installer without creating a bitmap preview.
internal fun desktopNonce(host: String): String {
    require(host.startsWith("openavm.desktop."))
    val nonce = host.substringAfterLast('.')
    require(nonce.length == 32 && appOsPreviewToken(nonce) == nonce)
    return nonce
}

/** AppOsInputMotion REC_INPUT records to gfx_jni.c (device, type, code, value) tuples. */
internal fun appOsGfxQuads(batch: ByteArray): IntArray {
    // AppOsTouchReports can join two reports, each up to 10 contacts x 4 axes + SYN.
    require(batch.size in 32..(2 * 41 * 32) && batch.size % 32 == 0)
    val records = ByteBuffer.wrap(batch).order(ByteOrder.LITTLE_ENDIAN)
    val quads = IntArray(batch.size / 32 * 4)
    for (offset in quads.indices step 4) {
        require(records.long == 19L) // REC_INPUT and reserved zero
        val event = records.long
        val device = (event ushr 32).toInt()
        val value = records.long
        require(device in 0..1 && value == value.toInt().toLong() && records.long == 0L)
        quads[offset] = device
        quads[offset + 1] = (event ushr 16).toInt() and 0xffff
        quads[offset + 2] = event.toInt() and 0xffff
        quads[offset + 3] = value.toInt()
    }
    return quads
}

private class RendererConnection(private val session: AppOsSession) : ServiceConnection {
    val ready = CompletableDeferred<IAppOsGraphics>()

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        ready.complete(IAppOsGraphics.Stub.asInterface(service))
    }

    override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
    override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
    override fun onServiceDisconnected(name: ComponentName) {
        ready.completeExceptionally(IllegalStateException("Renderer disconnected"))
        session.disconnect()
    }
}

private fun JSONObject.delta(before: JSONObject, key: String): Long? {
    val start = before.optLong(key, -1)
    val end = optLong(key, -1)
    return if (start >= 0 && end >= start) end - start else null
}

// gfxstream's process-wide posted flag can survive a window change. A successful
// platform swap is still not proof of presentation by SurfaceFlinger. The
// older translator-level egl_swaps counter could also include failed swaps.
internal fun JSONObject.newDesktopPost(before: JSONObject): Boolean =
    (delta(before, "sessions") ?: 0) > 0 && optBoolean("posted") &&
        (delta(before, "native_swaps") ?: 0) > 0 &&
        (!before.optBoolean("posted") || (delta(before, "compose_posts") ?: 0) > 0)

private val counters = listOf("sessions", "pipes", "bytes_in", "bytes_out", "pipe_reads", "reply_direct_bytes",
    "asg_created", "asg_notifications", "asg_errors",
    "dma", "dma_miss",
    "composes", "compose_posts", "compose_post_fails", "scan_broken", "inputs", "input_drops",
    "buffer_reads", "display_reads", "read_pixels",
    "gl_read_bytes", "gl_read_565", "gl_read_repacks", "gl_read_us",
    "ahb_read_bytes", "ahb_read_us", "ahb_read_fails",
    "native_swaps", "native_swap_fails",
    "native_swap_us", "egl_lock_us", "ahb_import", "ahb_fallback",
    "vk_shared", "vk_unshared", "vk_to_gl_bytes", "gl_to_vk_bytes",
    "vk_blocks", "vk_maps", "vk_map_errors", "vk_linear_in", "vk_linear_out",
    "vk_native_releases", "vk_staged_releases", "vk_staged_bytes",
    "vk_submits", "vk_cb_imports", "vk_cb_releases", "vk_cb_wait_us",
    "vk_queue_idle", "vk_queue_idle_us",
    "surface_fences", "triggers", "incs", "unanswered")

// Reuse the control connection's 250 ms status poll. No per-frame Binder calls
// and no Guest pixels, process names, or resource identifiers enter the trace.
private fun JSONObject.traceDesktop(before: JSONObject) {
    if (!Trace.isEnabled()) return
    for (key in counters) {
        delta(before, key)?.let { Trace.setCounter("OpenAVM.$key", it) }
    }
}

internal fun JSONObject.gfxReport(initial: JSONObject, hz: Int, vulkan: Boolean = false): String {
    // Do not log the raw renderer string, paths, listener name or driver diagnostics.
    val driver = Regex("""Adreno(?: \(TM\))? [0-9]{3,4}|Mali-[A-Za-z0-9]+|SwiftShader|llvmpipe""")
        .find(optString("driver"))?.value?.replace(" (TM)", "")?.replace(' ', '-') ?: "unknown"
    return "gpu hz=$hz sync=${optInt("sync_hz")} gl=${optBoolean("has_gl")} driver=$driver " +
        "vk_requested=$vulkan host_vk=${optBoolean("has_vk")} " +
        "posted=${newDesktopPost(initial)} " + counters.joinToString(" ") { key ->
            val value = delta(initial, key) ?: "unknown"
            "$key=$value"
        }
}

// Binder calls cannot be cancelled halfway through. Serialize them and let StateFlow
// skip obsolete attachments while the renderer is busy replacing a window.
internal suspend fun <T : Any> StateFlow<T?>.followAppOsWindows(
    initial: T, valid: (T) -> Boolean, rebind: (T) -> Boolean,
) {
    var bound = initial
    collect { next ->
        if (next == null || next === bound || !valid(next)) return@collect
        if (rebind(next)) {
            bound = next
        } else {
            check(value !== next || !valid(next)) { "gfxSetWindow" }
        }
    }
}

/** Bind input and window geometry. No bitmap or pixel data crosses the control interface. */
internal suspend fun <T> withAppOsGfx(
    context: Context, builder: ProcessBuilder, id: String, screen: AppOsScreen, desktop: AppOsGpuDisplay,
    session: AppOsSession, immediate: Boolean, bind: (AppOsInput?) -> Unit,
    summary: (String, Boolean) -> Unit, boot: suspend (String) -> T,
): T = coroutineScope {
    val input = AppOsInput(id, screen, direct = true)
    val unavailable = context.getString(org.openavm.R.string.start_gpu_unavailable)
    val connection = RendererConnection(session)
    val intent = Intent().setClassName(context, "org.openavm.userspace.AppOsGraphicsService")
    // The visible Guest cannot make progress without this renderer. Let Android
    // match it to the client while bound, including when the client goes away.
    val bound = context.bindService(
        intent, connection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
    )
    try {
        check(bound) { unavailable }
        val renderer = withTimeoutOrNull(5_000L) { connection.ready.await() } ?: error(unavailable)
        fun status() = JSONObject(renderer.status())
        withContext(Dispatchers.Main.immediate) { bind(input) }
        val window = withTimeoutOrNull(5_000L) {
            input.displaySurfaces.filterNotNull().first { it.surface.isValid }
        } ?: error(unavailable)
        val host = try {
            // The kernel separately authenticates every file before publishing the HAL.
            val tryVulkan = desktop.vulkan && Files.isDirectory(
                context.cacheDir.resolve("openavm-goldfish-17096306-vulkan").toPath(), NOFOLLOW_LINKS,
            )
            renderer.start(
                window.surface, desktop.width, desktop.height, desktop.hz, desktop.density,
                tryVulkan, tryVulkan && immediate,
            )
        } catch (failure: IllegalStateException) {
            throw IllegalStateException(unavailable, failure)
        }
        builder.environment()["APPOS_GFX_HOST"] = host
        val initial = status()
        check(initial.optLong("native_swaps", -1) >= 0) { unavailable }
        val control = launch {
            launch {
                input.displaySurfaces.followAppOsWindows(window, { it.surface.isValid }) {
                    renderer.rebind(it.surface)
                }
            }
            while (isActive) {
                delay(250)
                val sample = status()
                sample.traceDesktop(initial)
                if (input.desktopPosts.subscriptionCount.value > 0) {
                    input.desktopPosts.value = DesktopPosts(
                        SystemClock.elapsedRealtime(), sample.optLong("native_swaps", -1),
                        sample.optLong("compose_posts", -1),
                    )
                }
                if (sample.newDesktopPost(initial)) session.streamFrame()
            }
        }
        val sender = launch {
            while (status().optLong("sessions") <= initial.optLong("sessions")) delay(100)
            while (isActive) renderer.send(appOsGfxQuads(input.nextBatch() ?: break))
        }
        try {
            boot(desktopNonce(host))
        } finally {
            withContext(NonCancellable) {
                sender.cancelAndJoin()
                control.cancelAndJoin()
                val final = status()
                final.traceDesktop(initial)
                summary(final.gfxReport(initial, desktop.hz, desktop.vulkan), final.newDesktopPost(initial))
            }
        }
    } catch (error: RemoteException) {
        throw IllegalStateException(unavailable, error)
    } finally {
        context.unbindService(connection)
        withContext(NonCancellable + Dispatchers.Main.immediate) {
            input.stop()
            bind(null)
        }
    }
}
