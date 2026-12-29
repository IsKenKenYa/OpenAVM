package org.openavm.avf

import android.content.Context
import android.content.pm.PackageManager
import android.system.virtualmachine.VirtualMachine
import android.system.virtualmachine.VirtualMachineCallback
import android.system.virtualmachine.VirtualMachineConfig
import android.system.virtualmachine.VirtualMachineManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.openavm.nativebridge.OpenAvmNativeBridge

/** 仅用于随 APK 分发的受保护 Microdroid 负载，和自定义 GSI 实例的磁盘及生命周期隔离。 */
internal object MicrodroidCheck {
    private const val NAME = "openavm_microdroid_check"
    private const val PAYLOAD = "libopenavm_microdroid_payload.so"
    private const val PORT = 5500L
    private const val TAG = "OpenAVM"
    private val lock = Mutex()

    suspend fun run(context: Context, stop: Deferred<Unit>, onProgress: (String) -> Unit): MicrodroidResult =
        withContext(Dispatchers.IO) {
            check(lock.tryLock()) { "已有 Microdroid 自检在运行" }
            try {
                check(context.checkSelfPermission(PERM_MANAGE_VM) == PackageManager.PERMISSION_GRANTED) {
                    "缺少 MANAGE_VIRTUAL_MACHINE 权限"
                }
                val manager = checkNotNull(context.getSystemService(VirtualMachineManager::class.java)) {
                    "设备未提供 VirtualMachineManager"
                }
                check(manager.capabilities and VirtualMachineManager.CAPABILITY_PROTECTED_VM != 0) {
                    "系统未开放受保护虚拟机"
                }
                val config = VirtualMachineConfig.Builder(context)
                    .setProtectedVm(true)
                    .setPayloadBinaryName(PAYLOAD)
                    .setCpuTopology(VirtualMachineConfig.CPU_TOPOLOGY_ONE_CPU)
                    .setMemoryBytes(256L * 1024 * 1024)
                    .build()
                // 上次进程异常退出或 APK 更新后，只清理本自检的已停止实例。
                manager.get(NAME)?.let { previous ->
                    check(previous.status == VirtualMachine.STATUS_STOPPED) { "上次自检实例尚未停止" }
                    manager.delete(NAME)
                }
                currentCoroutineContext().ensureActive()
                val vm = manager.create(NAME, config)
                val callback = CheckCallback()
                try {
                    withContext(Dispatchers.Main.immediate) { onProgress("已创建受保护虚拟机，正在启动 Microdroid…") }
                    vm.setCallback(Dispatchers.IO.limitedParallelism(1).asExecutor(), callback)
                    currentCoroutineContext().ensureActive()
                    vm.run()
                    exchange(vm, callback, stop, onProgress)
                } finally {
                    // 在同一个 IO 协程中做同步回收，页面销毁或超时也不留下运行中的实例。
                    try {
                        vm.clearCallback()
                    } finally {
                        try {
                            if (vm.status == VirtualMachine.STATUS_RUNNING) vm.stop()
                        } finally {
                            manager.delete(NAME)
                        }
                    }
                }
            } finally {
                lock.unlock()
            }
        }

    private suspend fun exchange(
        vm: VirtualMachine,
        callback: CheckCallback,
        stop: Deferred<Unit>,
        onProgress: (String) -> Unit,
    ): MicrodroidResult {
        val started = withTimeoutOrNull(60_000L) { callback.started.await() }
            ?: error("Microdroid 启动超时。${callback.failure.orEmpty()}")
        var replies = 0
        var linkError: String? = null
        if (started) {
            try {
                runMicrodroidLink(
                    connect = { PfdControlStream(vm.connectVsock(PORT)) },
                    newHeartbeat = { seq ->
                        OpenAvmNativeBridge.nativeEncodeVsockFrame(1, 4, seq, ByteArray(0))
                            ?: error("心跳编码失败")
                    },
                    stop = stop,
                    onReply = { count ->
                        replies = count
                        withContext(Dispatchers.Main.immediate) {
                            onProgress("运行中 · Vsock 已确认 $count 次往返")
                        }
                    },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                Log.e(TAG, "Microdroid Vsock 通信失败", err)
                linkError = "Vsock ${err.javaClass.simpleName} ${err.message.orEmpty()}"
            }
        }
        withContext(Dispatchers.Main.immediate) { onProgress("等待虚拟机关闭…") }
        val reason = withTimeoutOrNull(20_000L) { callback.stopped.await() }
            ?: error("等待 Microdroid 关机超时。${callback.failure ?: linkError.orEmpty()}")
        return MicrodroidResult(started, callback.exitCode, callback.failure ?: linkError, reason, replies)
    }

    // 同一 VM 的回调串行执行，onStopped 是最终回调。仅收到 Started 不算自检通过。
    private class CheckCallback : VirtualMachineCallback {
        val started = CompletableDeferred<Boolean>()
        val stopped = CompletableDeferred<Int>()
        var exitCode: Int? = null
            private set
        @Volatile var failure: String? = null
            private set

        override fun onPayloadStarted(vm: VirtualMachine) {
            started.complete(true)
            Log.i(TAG, "Microdroid payload started")
        }

        override fun onPayloadReady(vm: VirtualMachine) {
            Log.i(TAG, "Microdroid payload ready")
        }

        override fun onPayloadFinished(vm: VirtualMachine, exitCode: Int) {
            this.exitCode = exitCode
            Log.i(TAG, "Microdroid payload finished: $exitCode")
        }

        override fun onError(vm: VirtualMachine, errorCode: Int, message: String) {
            failure = "AVF 错误 $errorCode · $message"
            Log.e(TAG, "Microdroid $failure")
        }

        override fun onStopped(vm: VirtualMachine, reason: Int) {
            started.complete(false)
            stopped.complete(reason)
        }
    }
}
