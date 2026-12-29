// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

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

// The renderer is process-wide. Never count its previous session's sticky 'posted' flag.
internal fun JSONObject.newDesktopPost(before: JSONObject): Boolean =
    optLong("sessions") > before.optLong("sessions") && optBoolean("posted") &&
        (!before.optBoolean("posted") || optLong("compose_posts") > before.optLong("compose_posts"))

private val counters = listOf("sessions", "pipes", "bytes_in", "bytes_out", "dma", "dma_miss",
    "composes", "compose_posts", "compose_post_fails", "scan_broken", "inputs", "input_drops",
    "buffer_reads", "display_reads")

internal fun JSONObject.gfxReport(initial: JSONObject, hz: Int): String {
    // Do not log the raw renderer string, paths, listener name or driver diagnostics.
    val driver = Regex("""Adreno(?: \(TM\))? [0-9]{3,4}|Mali-[A-Za-z0-9]+|SwiftShader|llvmpipe""")
        .find(optString("driver"))?.value?.replace(" (TM)", "")?.replace(' ', '-') ?: "unknown"
    return "gpu hz=$hz sync=${optInt("sync_hz")} gl=${optBoolean("has_gl")} driver=$driver " +
        "posted=${newDesktopPost(initial)} " + counters.joinToString(" ") { key ->
            val value = if (has(key) && initial.has(key)) optLong(key) - initial.optLong(key) else "unknown"
            "$key=$value"
        }
}

/** Bind input and window geometry. No bitmap or pixel data crosses the control interface. */
internal suspend fun <T> withAppOsGfx(
    context: Context, builder: ProcessBuilder, id: String, screen: AppOsScreen, desktop: AppOsGpuDisplay,
    session: AppOsSession, bind: (AppOsInput?) -> Unit,
    summary: (String, Boolean) -> Unit, boot: suspend () -> T,
): T = coroutineScope {
    val input = AppOsInput(id, screen, direct = true)
    val unavailable = context.getString(org.openavm.R.string.start_gpu_unavailable)
    val connection = RendererConnection(session)
    val intent = Intent().setClassName(context, "org.openavm.userspace.AppOsGraphicsService")
    val bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
    try {
        check(bound) { unavailable }
        val renderer = withTimeoutOrNull(5_000L) { connection.ready.await() } ?: error(unavailable)
        fun status() = JSONObject(renderer.status())
        withContext(Dispatchers.Main.immediate) { bind(input) }
        suspend fun awaitWindow(): AppOsInput.Attachment {
            while (true) input.displaySurface?.let { return it } ?: delay(16)
        }
        var window = withTimeoutOrNull(5_000L) { awaitWindow() } ?: error(unavailable)
        val host = try {
            renderer.start(window.surface, desktop.width, desktop.height, desktop.hz, desktop.density)
        } catch (failure: IllegalStateException) {
            throw IllegalStateException(unavailable, failure)
        }
        builder.environment()["APPOS_GFX_HOST"] = host
        val initial = status()
        val control = launch {
            while (isActive) {
                delay(250)
                val next = input.displaySurface
                if (next != null && next !== window && next.surface.isValid) {
                    renderer.rebind(next.surface)
                    window = next
                }
                if (status().newDesktopPost(initial)) session.streamFrame()
            }
        }
        val sender = launch {
            while (status().optLong("sessions") <= initial.optLong("sessions")) delay(100)
            while (isActive) renderer.send(appOsGfxQuads(input.nextBatch() ?: break))
        }
        try {
            boot()
        } finally {
            withContext(NonCancellable) {
                sender.cancelAndJoin()
                control.cancelAndJoin()
                val final = status()
                summary(final.gfxReport(initial, desktop.hz), final.newDesktopPost(initial))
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
