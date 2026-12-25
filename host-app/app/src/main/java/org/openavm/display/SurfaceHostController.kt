package org.openavm.display

import android.view.Choreographer
import android.view.SurfaceControl
import android.view.SurfaceHolder
import android.view.SurfaceView

/**
 * 纯状态机（可在 JVM 单元测试中直接验证）：
 * 追踪离屏虚拟显示层在宿主 Activity 销毁/重建、旋转、折叠屏展开与画中画切换时的热重绑状态。
 */
class SurfaceRebindStateMachine {
    var sessionId: Long = 0L
        private set
    var rebindCount: Int = 0
        private set
    var isAttachedToWindow: Boolean = false
        private set
    var width: Int = 0
        private set
    var height: Int = 0
        private set
    var lastResizeScheduledAtMs: Long = 0L
        private set

    fun startSession(id: Long) {
        if (sessionId == id && id != 0L) return
        sessionId = id
        rebindCount = 0
    }

    fun onHostSurfaceAttached(w: Int, h: Int): Boolean {
        isAttachedToWindow = true
        width = w
        height = h
        rebindCount += 1
        return sessionId != 0L
    }

    fun onHostSurfaceDetached() {
        isAttachedToWindow = false
    }

    fun shouldEmitResize(newWidth: Int, newHeight: Int, nowMs: Long, debounceMs: Long = 80L): Boolean {
        if (newWidth <= 0 || newHeight <= 0) return false
        if (newWidth == width && newHeight == height) return false
        if (nowMs - lastResizeScheduledAtMs < debounceMs) return false
        width = newWidth
        height = newHeight
        lastResizeScheduledAtMs = nowMs
        return true
    }
}

/**
 * 进程内共享的 VM 显示会话注册表：
 * 使 `VmDisplayActivity` 在旋转、折叠屏形态变化或重建后始终重绑同一个离屏 `SurfaceControl`，
 * 不得每次 onCreate 重新生成孤立空白图层。
 */
object VmDisplaySessionRegistry {
    @Volatile
    private var activeSessionId: Long = 0L

    @Volatile
    private var sharedLayer: SurfaceControl? = null

    val state = SurfaceRebindStateMachine()

    @Synchronized
    fun acquireOrCreateSessionLayer(requestedSessionId: Long): SurfaceControl {
        val targetId = if (requestedSessionId != 0L) requestedSessionId else {
            if (activeSessionId == 0L) System.nanoTime() else activeSessionId
        }
        val existing = sharedLayer
        if (existing != null && activeSessionId == targetId) {
            return existing
        }
        existing?.release()
        activeSessionId = targetId
        state.startSession(targetId)
        return SurfaceControl.Builder()
            .setName("OpenAVM-Session-$targetId")
            .build()
            .also { sharedLayer = it }
    }

    @Synchronized
    fun releaseActiveSession() {
        sharedLayer?.release()
        sharedLayer = null
        activeSessionId = 0L
    }

    fun currentSessionId(): Long = activeSessionId
}

/**
 * 基于 `SurfaceControl.Transaction().reparent()` 的无黑屏离屏热重绑控制器，
 * 配合 `Choreographer.VsyncCallback` 推送 VRR 刷新节拍，并将热切分辨率转发给运行中的 VM 服务。
 */
class SurfaceHostController(
    private val sessionId: Long,
    private val onVsyncFrame: (frameTimeNanos: Long, deadlineNanos: Long) -> Unit,
    private val onLiveResize: (width: Int, height: Int) -> Unit,
) {
    val state: SurfaceRebindStateMachine
        get() = VmDisplaySessionRegistry.state

    private var vsyncActive = false

    private val vsyncCallback: Choreographer.VsyncCallback = Choreographer.VsyncCallback { data ->
        if (!vsyncActive) return@VsyncCallback
        val preferred = data.preferredFrameTimeline
        onVsyncFrame(data.frameTimeNanos, preferred.deadlineNanos)
        Choreographer.getInstance().postVsyncCallback(this.vsyncCallback)
    }

    fun attachToSurfaceView(surfaceView: SurfaceView) {
        val layer = VmDisplaySessionRegistry.acquireOrCreateSessionLayer(sessionId)
        surfaceView.holder.addCallback(
            object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    val parentSc = surfaceView.surfaceControl ?: return
                    SurfaceControl.Transaction()
                        .reparent(layer, parentSc)
                        .setVisibility(layer, true)
                        .apply()
                    state.onHostSurfaceAttached(surfaceView.width, surfaceView.height)
                    startVsync()
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    val nowMs = System.currentTimeMillis()
                    if (state.shouldEmitResize(width, height, nowMs)) {
                        onLiveResize(width, height)
                    }
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    stopVsync()
                    SurfaceControl.Transaction()
                        .reparent(layer, null)
                        .setVisibility(layer, false)
                        .apply()
                    state.onHostSurfaceDetached()
                }
            },
        )
    }

    fun detachFromActivity() {
        stopVsync()
    }

    private fun startVsync() {
        if (vsyncActive) return
        vsyncActive = true
        Choreographer.getInstance().postVsyncCallback(vsyncCallback)
    }

    private fun stopVsync() {
        vsyncActive = false
    }
}
