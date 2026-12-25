package org.openavm.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.IBinder
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.openavm.avf.AvfVmController
import org.openavm.nativebridge.NativeEnvelopeParser
import org.openavm.nativebridge.OpenAvmNativeBridge

/**
 * 运行于独立进程 `:vm_supervisor` 的前台监控服务：
 * - 通过 `lifecycleMutex` 严格串行化启动、单核降级重试、热切分辨率与停止操作；
 * - 周期采样 `/proc/meminfo` 并通过 Rust 计算可用内存一阶导数斜率，仅在真实经 Vsock 控制通道
 *   发送 LMK 裁剪帧成功后才汇报已执行主动回收。
 */
class VmSupervisorService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()
    private lateinit var avfController: AvfVmController

    @Volatile
    private var currentLaunchSpecJson: String? = null

    @Volatile
    private var singleCpuRetried: Boolean = false

    override fun onCreate() {
        super.onCreate()
        OpenAvmNativeBridge.ensureLoaded()
        avfController = AvfVmController(applicationContext)
        ensureNotificationChannel()
        startForeground(NOTIFICATION_ID, buildStatusNotification("虚拟机监控进程运行中"))
        startMemPressureMonitorLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_AVF -> {
                val launchSpecJson = intent.getStringExtra(EXTRA_LAUNCH_SPEC_JSON)
                if (!launchSpecJson.isNullOrBlank()) {
                    serviceScope.launch {
                        lifecycleMutex.withLock {
                            singleCpuRetried = false
                            currentLaunchSpecJson = launchSpecJson
                            launchAvfLocked(launchSpecJson)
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
                serviceScope.launch {
                    lifecycleMutex.withLock {
                        currentLaunchSpecJson = null
                        avfController.stop()
                    }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_STICKY
    }

    private fun launchAvfLocked(specJson: String) {
        avfController.startFromLaunchSpecJson(
            launchSpecJson = specJson,
            onEvent = { msg -> updateNotification(msg) },
            onRequireSingleCpuRetry = {
                serviceScope.launch {
                    lifecycleMutex.withLock {
                        val baseSpec = currentLaunchSpecJson ?: return@withLock
                        if (singleCpuRetried) {
                            updateNotification("单核重试后仍异常退出，已停止自动重试")
                            return@withLock
                        }
                        singleCpuRetried = true
                        val downgraded = JSONObject(baseSpec).apply {
                            put("cpu_topology", "one_cpu")
                        }.toString()
                        currentLaunchSpecJson = downgraded
                        updateNotification("正在以单核拓扑自动重试启动 AVF 实例...")
                        launchAvfLocked(downgraded)
                    }
                }
            },
        ).onFailure { err ->
            updateNotification("启动失败: ${err.message ?: "未知错误"}")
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
        ) ?: return
        avfController.sendControlFrame(encoded)
    }

    override fun onDestroy() {
        avfController.stop()
        serviceScope.cancel()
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
                            if (trimFrame != null) {
                                avfController.sendControlFrame(trimFrame).onSuccess {
                                    updateNotification("内存压力 ${decision.level}，已下发 LMK 裁剪 (oom_adj>=$targetAdj)")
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

    private fun buildStatusNotification(text: String): Notification {
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("OpenAVM")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildStatusNotification(text))
    }

    companion object {
        const val CHANNEL_ID = "openavm_supervisor"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START_AVF = "org.openavm.action.START_AVF"
        const val ACTION_STOP_AVF = "org.openavm.action.STOP_AVF"
        const val ACTION_RESIZE_DISPLAY = "org.openavm.action.RESIZE_DISPLAY"
        const val EXTRA_LAUNCH_SPEC_JSON = "launch_spec_json"
        const val EXTRA_DISPLAY_WIDTH = "display_width"
        const val EXTRA_DISPLAY_HEIGHT = "display_height"
    }
}
