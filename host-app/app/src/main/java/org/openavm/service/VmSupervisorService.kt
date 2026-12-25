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
import org.openavm.avf.AvfVmController
import org.openavm.nativebridge.OpenAvmNativeBridge

/**
 * 运行于独立进程 `:vm_supervisor` 的前台监控服务：
 * 1. 将 VM 实例生命周期与宿主 Activity 重建、旋转与画中画彻底解耦；
 * 2. 绕开 Android 14+ 后台失效的 onTrimMemory 回调，周期采样 `/proc/meminfo` 并交由
 *    Rust `openavm-core` 计算可用内存一阶导数斜率，触发主动内存治理。
 */
class VmSupervisorService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var avfController: AvfVmController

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
                        avfController.startFromLaunchSpecJson(
                            launchSpecJson = launchSpecJson,
                            onEvent = { msg -> updateNotification(msg) },
                            onRequireSingleCpuRetry = {
                                updateNotification("触发 Tensor 多核保护，请以单核拓扑重拉起实例")
                            },
                        ).onFailure { err ->
                            updateNotification("启动失败: ${err.message ?: "未知错误"}")
                        }
                    }
                }
            }

            ACTION_STOP_AVF -> {
                avfController.stop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_STICKY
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
                    runCatching {
                        val decision = OpenAvmNativeBridge.nativeEvaluateMemorySlopeJson(
                            prevText,
                            prevTs,
                            currText,
                            now,
                        )
                        if (decision.contains("critical") || decision.contains("emergency")) {
                            updateNotification("内存压力升高，已触发主动回收策略")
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
        const val EXTRA_LAUNCH_SPEC_JSON = "launch_spec_json"
    }
}
