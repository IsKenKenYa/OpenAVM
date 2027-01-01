// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import java.util.concurrent.atomic.AtomicBoolean

/** The UI owns a single foreground boot. Only a complete live frame lifts the diagnostic limit. */
internal class AppOsSession(
    val screen: AppOsScreen = AppOsScreen.LEGACY,
    val desktop: AppOsGpuDisplay? = null,
) {
    internal enum class End(val message: String) {
        USER("已按请求停止虚拟机"),
        THERMAL("设备温度过高，已停止虚拟机"),
        DISCONNECTED("显示或触控连接中断，已停止虚拟机"),
        NO_DISPLAY("未收到虚拟机画面，已停止启动"),
        FALLBACK_LIMIT("已到低帧率回退的诊断上限"),
    }

    private val stop = AtomicBoolean()
    @Volatile private var live = false
    @Volatile private var fallback = false
    @Volatile private var disconnected = false
    @Volatile private var leftForeground = false

    fun requestStop() = stop.set(true)
    fun leavingForeground() { leftForeground = true }
    fun streamFrame() { live = true }
    fun fallbackFrame() { fallback = true }
    fun disconnect() { disconnected = true }

    // A zero exit code or a generic coroutine cancellation alone says nothing about the display.
    fun canRememberGpu(posted: Boolean, end: End?, cancelled: Boolean = false): Boolean =
        posted && !disconnected && (if (cancelled) leftForeground && end == null else end == End.USER)

    // A static display can stay idle indefinitely. A broken control channel cannot.
    internal fun check(elapsedMs: Long, tooHot: Boolean): End? = when {
        stop.get() -> End.USER
        tooHot -> End.THERMAL
        disconnected -> End.DISCONNECTED
        fallback && elapsedMs >= 120_000L -> End.FALLBACK_LIMIT
        !live && !fallback && elapsedMs >= 60_000L -> End.NO_DISPLAY
        else -> null
    }
}
