// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import android.content.Context
import androidx.annotation.StringRes
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.openavm.R

/**
 * The UI owns a single boot. A brief background transition keeps the same run and token;
 * only an explicit stop, system reclamation or a real transport failure ends it.
 * Only a complete live frame lifts the diagnostic limit.
 */
internal class AppOsSession(
    val screen: AppOsScreen = AppOsScreen.LEGACY,
    val desktop: AppOsGpuDisplay? = null,
    val token: String = UUID.randomUUID().toString(),
) {
    init {
        require(token.isNotBlank())
    }

    internal enum class End(val message: String, @StringRes val messageRes: Int? = null) {
        USER("已按请求停止虚拟机"),
        THERMAL("设备温度过高，已停止虚拟机"),
        RECLAIMED("", R.string.flow_vm_ended),
        DISCONNECTED("显示或触控连接中断，已停止虚拟机"),
        NO_DISPLAY("未收到虚拟机画面，已停止启动"),
        FALLBACK_LIMIT("已到低帧率回退的诊断上限");

        /** Existing plain entries keep their original text; resource-backed entries follow the UI locale. */
        fun localizedMessage(resource: (Int) -> String): String =
            messageRes?.let(resource) ?: message

        fun localizedMessage(context: Context): String =
            localizedMessage(context::getString)
    }

    private val stop = AtomicBoolean()
    @Volatile private var live = false
    @Volatile private var fallback = false
    @Volatile private var disconnected = false
    @Volatile private var reclaimed = false
    @Volatile private var leftForeground = false
    @Volatile private var background = false

    fun requestStop() = stop.set(true)

    /** A notification stop may only stop the run whose token it was posted for. */
    fun stopFrom(token: String): Boolean {
        if (token != this.token) return false
        requestStop()
        return true
    }

    fun leavingForeground() {
        leftForeground = true
        background = true
    }

    fun returningToForeground() {
        background = false
        leftForeground = false
    }
    val inBackground: Boolean get() = background
    fun streamFrame() { live = true }
    fun fallbackFrame() { fallback = true }
    fun disconnect() { disconnected = true }
    fun reclaim() { reclaimed = true }

    // A zero exit code or a generic coroutine cancellation alone says nothing about the display.
    fun canRememberGpu(posted: Boolean, end: End?, cancelled: Boolean = false): Boolean =
        posted && !disconnected && !reclaimed &&
            (if (cancelled) leftForeground && end == null else end == End.USER)

    // A static display can stay idle indefinitely. A broken control channel cannot.
    internal fun check(elapsedMs: Long, tooHot: Boolean): End? = when {
        stop.get() -> End.USER
        tooHot -> End.THERMAL
        reclaimed -> End.RECLAIMED
        disconnected -> End.DISCONNECTED
        fallback && elapsedMs >= 120_000L -> End.FALLBACK_LIMIT
        !live && !fallback && elapsedMs >= 60_000L -> End.NO_DISPLAY
        else -> null
    }
}
