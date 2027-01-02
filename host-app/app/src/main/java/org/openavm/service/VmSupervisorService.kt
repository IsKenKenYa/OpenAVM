package org.openavm.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.openavm.R
import org.openavm.avf.AvfVmController
import org.openavm.nativebridge.NativeEnvelopeParser
import org.openavm.nativebridge.OpenAvmNativeBridge

/**
 * 运行于独立进程 `:vm_supervisor` 的前台监控服务：
 * - 通过 `lifecycleMutex` 串行化启动、单核降级重试与停止，控制会话单独串行化写入；
 * - 周期采样 `/proc/meminfo` 并通过 Rust 计算可用内存一阶导数斜率。心跳只确认连接，
 *   发送裁剪帧后不推断 Guest 已实际回收内存。
 */
class VmSupervisorService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nativeReady = serviceScope.async { OpenAvmNativeBridge.ensureLoaded() }
    private val lifecycleMutex = Mutex()
    private lateinit var avfController: AvfVmController

    // 在主线程收到启停请求时更新，避免较早的异步加载或单核重试覆盖后来的操作。
    @Volatile
    private var latestLifecycleId = 0
    @Volatile
    private var nativeSessionActive = false
    @Volatile
    private var nativeSessionToken: String? = null
    @Volatile
    private var avfRequested = false

    override fun onCreate() {
        super.onCreate()
        avfController = AvfVmController(applicationContext, serviceScope)
        ensureNotificationChannel()
        startForeground(NOTIFICATION_ID, buildStatusNotification("虚拟机监控进程运行中"))
        serviceScope.launch {
            nativeReady.await().onFailure { err ->
                Log.e("OpenAVM", "无法加载原生控制协议", err)
                if (!nativeSessionActive) {
                    updateNotification("无法加载原生控制协议：${err.message}")
                    stopSelf()
                }
                return@launch
            }
            startMemPressureMonitorLoop()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_AVF -> {
                val launchSpecJson = intent.getStringExtra(EXTRA_LAUNCH_SPEC_JSON)
                if (!launchSpecJson.isNullOrBlank()) {
                    avfRequested = true
                    latestLifecycleId = startId
                    serviceScope.launch {
                        if (nativeReady.await().isFailure) return@launch
                        lifecycleMutex.withLock {
                            if (latestLifecycleId == startId) launchAvfLocked(launchSpecJson, startId)
                        }
                    }
                }
            }

            ACTION_RESIZE_DISPLAY -> {
                val width = intent.getIntExtra(EXTRA_DISPLAY_WIDTH, 0)
                val height = intent.getIntExtra(EXTRA_DISPLAY_HEIGHT, 0)
                if (width > 0 && height > 0) {
                    serviceScope.launch {
                        sendDisplayResizeControlFrame(width, height)
                    }
                }
            }

            ACTION_STOP_AVF -> {
                avfRequested = false
                latestLifecycleId = startId
                serviceScope.launch {
                    lifecycleMutex.withLock {
                        if (latestLifecycleId != startId) return@launch
                        avfController.stop()
                    }
                    withContext(Dispatchers.Main.immediate) {
                        if (latestLifecycleId == startId) {
                            if (nativeSessionActive) updateNativeNotification()
                            else {
                                stopForeground(STOP_FOREGROUND_REMOVE)
                                stopSelf()
                            }
                        }
                    }
                }
            }

            ACTION_KEEP_NATIVE_ALIVE -> {
                nativeSessionActive = true
                nativeSessionToken = intent.getStringExtra(EXTRA_SESSION_TOKEN)
                updateNativeNotification()
            }

            ACTION_STOP_NATIVE_ALIVE -> {
                nativeSessionActive = false
                nativeSessionToken = null
                if (avfRequested) updateNotification("虚拟机监控进程运行中")
                else {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }

            ACTION_STOP_NATIVE_SESSION -> {
                val token = intent.getStringExtra(EXTRA_SESSION_TOKEN) ?: return START_STICKY
                sendBroadcast(Intent(ACTION_STOP_NATIVE_SESSION).setPackage(packageName)
                    .putExtra(EXTRA_SESSION_TOKEN, token))
                nativeSessionActive = false
                nativeSessionToken = null
                if (avfRequested) updateNotification("虚拟机监控进程运行中")
                else {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_STICKY
    }

    private fun launchAvfLocked(specJson: String, startId: Int, singleCpuRetried: Boolean = false) {
        avfController.startFromLaunchSpecJson(
            launchSpecJson = specJson,
            onEvent = { msg -> if (latestLifecycleId == startId) updateNotification(msg) },
            onRequireSingleCpuRetry = {
                serviceScope.launch {
                    lifecycleMutex.withLock {
                        if (latestLifecycleId != startId) return@withLock
                        if (singleCpuRetried) {
                            updateNotification("单核重试后仍异常退出，已停止自动重试")
                            return@withLock
                        }
                        val downgraded = JSONObject(specJson).apply {
                            put("cpu_topology", "one_cpu")
                        }.toString()
                        updateNotification("正在以单核拓扑自动重试启动 AVF 实例...")
                        launchAvfLocked(downgraded, startId, singleCpuRetried = true)
                    }
                }
            },
        ).onFailure { err ->
            if (latestLifecycleId == startId) updateNotification("启动失败: ${err.message ?: "未知错误"}")
        }
    }

    private fun sendDisplayResizeControlFrame(width: Int, height: Int) {
        if (!avfController.isControlChannelConnected()) return
        val payload = """{"op":"display_resize","width":$width,"height":$height}""".toByteArray()
        val encoded = OpenAvmNativeBridge.nativeEncodeVsockFrame(
            2, // ChannelId::Display
            0,
            avfController.nextFrameSeq(),
            payload,
        ) ?: return updateNotification("显示调整指令编码失败")
        avfController.sendControlFrame(encoded).onFailure { err ->
            updateNotification("显示调整指令发送失败：${err.message}")
        }
    }

    override fun onDestroy() {
        latestLifecycleId = 0
        nativeSessionActive = false
        nativeSessionToken = null
        avfRequested = false
        serviceScope.cancel()
        // AVF 的 stop 可能等待进行中的 connectVsock，避免阻塞服务主线程。
        Dispatchers.IO.asExecutor().execute { avfController.stop() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startMemPressureMonitorLoop() {
        serviceScope.launch {
            var prevText: String? = null
            var prevTs = 0L
            while (isActive) {
                val now = System.currentTimeMillis()
                val currText = runCatching { File("/proc/meminfo").readText() }.getOrNull()
                if (currText != null && prevText != null) {
                    val envelope = runCatching {
                        OpenAvmNativeBridge.nativeEvaluateMemorySlopeJson(
                            prevText,
                            prevTs,
                            currText,
                            now,
                        )
                    }.getOrNull()

                    val decision = envelope?.let { NativeEnvelopeParser.parseMemoryDecision(it).getOrNull() }
                    val targetAdj = decision?.targetMinOomAdj
                    if (decision != null && targetAdj != null &&
                        (decision.level == "critical" || decision.level == "emergency")
                    ) {
                        if (avfController.isControlChannelConnected()) {
                            val trimFrame = OpenAvmNativeBridge.nativeEncodeLmkTrimFrame(
                                avfController.nextFrameSeq(),
                                targetAdj,
                            )
                            if (trimFrame == null) {
                                updateNotification("内存裁剪指令编码失败")
                            } else {
                                avfController.sendControlFrame(trimFrame).onSuccess {
                                    updateNotification("内存压力 ${decision.level}，已发送裁剪请求，Guest 未确认执行")
                                }.onFailure { err ->
                                    updateNotification("内存压力 ${decision.level}，裁剪指令发送失败：${err.message}")
                                }
                            }
                        }
                    }
                }
                prevText = currText
                prevTs = now
                delay(1500L)
            }
        }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "OpenAVM 虚拟机运行状态",
            NotificationManager.IMPORTANCE_LOW,
        )
        nm.createNotificationChannel(channel)
    }

    private fun buildStatusNotification(text: String, stopToken: String? = null): Notification {
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("OpenAVM")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
        if (stopToken != null) {
            val stop = PendingIntent.getService(
                this,
                0,
                Intent(this, VmSupervisorService::class.java)
                    .setAction(ACTION_STOP_NATIVE_SESSION)
                    .putExtra(EXTRA_SESSION_TOKEN, stopToken),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, getString(R.string.notification_stop), stop)
        }
        return builder.build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildStatusNotification(text))
    }

    private fun updateNativeNotification() {
        val token = nativeSessionToken ?: return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(
            NOTIFICATION_ID,
            buildStatusNotification(getString(R.string.notification_native_running), token),
        )
    }

    companion object {
        const val CHANNEL_ID = "openavm_supervisor"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START_AVF = "org.openavm.action.START_AVF"
        const val ACTION_STOP_AVF = "org.openavm.action.STOP_AVF"
        const val ACTION_RESIZE_DISPLAY = "org.openavm.action.RESIZE_DISPLAY"
        const val ACTION_KEEP_NATIVE_ALIVE = "org.openavm.action.KEEP_NATIVE_ALIVE"
        const val ACTION_STOP_NATIVE_ALIVE = "org.openavm.action.STOP_NATIVE_ALIVE"
        const val ACTION_STOP_NATIVE_SESSION = "org.openavm.action.STOP_NATIVE_SESSION"
        const val EXTRA_LAUNCH_SPEC_JSON = "launch_spec_json"
        const val EXTRA_DISPLAY_WIDTH = "display_width"
        const val EXTRA_DISPLAY_HEIGHT = "display_height"
        const val EXTRA_SESSION_TOKEN = "session_token"
    }
}
