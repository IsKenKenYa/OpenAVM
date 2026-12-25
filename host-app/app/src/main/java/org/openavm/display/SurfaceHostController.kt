package org.openavm.display

import android.view.Choreographer
import android.view.SurfaceControl
import android.view.SurfaceHolder
import android.view.SurfaceView

/**
 * 纯状态机（无 Android Framework 依赖，可在 JVM 单元测试中直接验证）：
 * 追踪离屏虚拟显示层在宿主 Activity 销毁/重建、旋转、折叠屏展开与画中画切换时的热重绑状态，
 * 确保任意 UI 形态变更均不会重置或重启运行中的 VM 会话。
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
        // 仅解除窗口挂接，保持 sessionId 与离屏合成层存活，绝不停止 VM
        isAttachedToWindow = false
    }

    /**
     * 80 ms 防抖（参考 Podroid 软键盘动画防抖实践），避免窗口动画期间连续触发 20+ 次 HWC 重配置。
     */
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
 * 基于 `SurfaceControl.Transaction().reparent()` 的无黑屏离屏热重绑控制器，
 * 配合 `Choreographer.VsyncCallback` 向后端推送 VRR 刷新节拍。
 */
class SurfaceHostController(
    private val onVsyncFrame: (frameTimeNanos: Long, deadlineNanos: Long) -> Unit,
    private val onLiveResize: (width: Int, height: Int) -> Unit,
) {
    val state = SurfaceRebindStateMachine()
    private var offscreenLayer: SurfaceControl? = null
    private var vsyncActive = false

    private val vsyncCallback: Choreographer.VsyncCallback = Choreographer.VsyncCallback { data ->
        if (!vsyncActive) return@VsyncCallback
        val preferred = data.preferredFrameTimeline
        onVsyncFrame(data.frameTimeNanos, preferred.deadlineNanos)
        Choreographer.getInstance().postVsyncCallback(this.vsyncCallback)
    }

    fun ensureOffscreenLayer(sessionId: Long): SurfaceControl {
        state.startSession(sessionId)
        offscreenLayer?.let { return it }
        return SurfaceControl.Builder()
            .setName("OpenAVM-Offscreen-$sessionId")
            .build()
            .also { offscreenLayer = it }
    }

    fun attachToSurfaceView(surfaceView: SurfaceView) {
        val layer = offscreenLayer ?: ensureOffscreenLayer(System.nanoTime())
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
                    // 挂回离屏（parent = null）并隐藏，保留 VM 渲染上下文不中断
                    SurfaceControl.Transaction()
                        .reparent(layer, null)
                        .setVisibility(layer, false)
                        .apply()
                    state.onHostSurfaceDetached()
                }
            },
        )
    }

    fun releaseSession() {
        stopVsync()
        offscreenLayer?.release()
        offscreenLayer = null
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
