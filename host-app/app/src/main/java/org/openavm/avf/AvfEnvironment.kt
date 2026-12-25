package org.openavm.avf

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.system.virtualmachine.VirtualMachine
import android.system.virtualmachine.VirtualMachineCallback
import android.system.virtualmachine.VirtualMachineConfig
import android.system.virtualmachine.VirtualMachineCustomImageConfig
import android.system.virtualmachine.VirtualMachineException
import android.system.virtualmachine.VirtualMachineManager
import java.io.BufferedReader
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject
import org.openavm.nativebridge.OpenAvmNativeBridge

const val PERM_MANAGE_VM = "android.permission.MANAGE_VIRTUAL_MACHINE"
const val PERM_USE_CUSTOM_VM = "android.permission.USE_CUSTOM_VIRTUAL_MACHINE"
const val FEATURE_AVF = "android.software.virtualization_framework"

object AvfGrantCommands {
    fun buildOneTimeAdbGrantCommand(packageName: String): String {
        return "adb shell pm grant $packageName $PERM_MANAGE_VM && " +
            "adb shell pm grant $packageName $PERM_USE_CUSTOM_VM"
    }

    fun buildShizukuShellCommands(packageName: String): List<String> = listOf(
        "pm grant $packageName $PERM_MANAGE_VM",
        "pm grant $packageName $PERM_USE_CUSTOM_VM",
    )
}

object AvfEnvironmentProbe {
    fun collectCapabilitiesJson(context: Context): String {
        val pm = context.packageManager
        val am = context.getSystemService(ActivityManager::class.java)
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)

        val hasAvfFeature = pm.hasSystemFeature(FEATURE_AVF)
        val hasManage = context.checkSelfPermission(PERM_MANAGE_VM) == PackageManager.PERMISSION_GRANTED
        val hasCustom = context.checkSelfPermission(PERM_USE_CUSTOM_VM) == PackageManager.PERMISSION_GRANTED

        var supportsNonProtected = readProp("ro.boot.hypervisor.vm.supported")
            .let { it == "1" || it.equals("true", ignoreCase = true) }
        var supportsProtected = readProp("ro.boot.hypervisor.protected_vm.supported")
            .let { it == "1" || it.equals("true", ignoreCase = true) }

        if (hasAvfFeature) {
            try {
                val vmm = context.getSystemService(VirtualMachineManager::class.java)
                if (vmm != null) {
                    val caps = vmm.capabilities
                    supportsNonProtected = (caps and VirtualMachineManager.CAPABILITY_NON_PROTECTED_VM) != 0
                    supportsProtected = (caps and VirtualMachineManager.CAPABILITY_PROTECTED_VM) != 0
                }
            } catch (err: Throwable) {
                Log.w("OpenAVM", "读取 VirtualMachineManager 能力失败，回退系统属性判断", err)
            }
        }

        val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE).toInt() }.getOrDefault(4096)
        val hypervisorProp = readProp("ro.boot.hypervisor.version")
        val miOsVersion = readProp("ro.mi.os.version.name")
        val isHyperOsA17 = Build.VERSION.SDK_INT >= 37 && miOsVersion.isNotBlank()

        return JSONObject().apply {
            put("api_level", Build.VERSION.SDK_INT)
            put("soc_model", Build.SOC_MODEL.orEmpty())
            put("device_model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            put("host_page_size_bytes", pageSize)
            put("host_cpu_cores", Runtime.getRuntime().availableProcessors())
            put("total_ram_mib", (memInfo.totalMem / (1024L * 1024L)).coerceAtLeast(1024L))
            put("has_avf_feature", hasAvfFeature)
            put("supports_non_protected_vm", supportsNonProtected)
            put("supports_protected_vm", supportsProtected)
            put("has_manage_vm_permission", hasManage)
            put("has_use_custom_vm_permission", hasCustom)
            put("hypervisor_version_prop", hypervisorProp)
            put("is_hyperos_android17", isHyperOsA17)
        }.toString()
    }

    private fun readProp(name: String): String = runCatching {
        val proc = ProcessBuilder("/system/bin/getprop", name).redirectErrorStream(true).start()
        val line = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readLine().orEmpty() }
        proc.waitFor()
        line.trim()
    }.getOrDefault("")
}

/**
 * Tensor G3/G4 等设备多核启动早期触发 STOP_REASON_REBOOT (5) 时，决定是否自动降级单核重试一次。
 */
object AvfRebootRecoveryPolicy {
    fun shouldRetrySingleCpu(
        stopReason: Int,
        payloadEverStarted: Boolean,
        currentTopology: String,
    ): Boolean {
        if (payloadEverStarted) return false
        if (currentTopology == "one_cpu") return false
        return stopReason == VirtualMachineCallback.STOP_REASON_REBOOT ||
            stopReason == VirtualMachineCallback.STOP_REASON_SHUTDOWN
    }
}

/**
 * 后端 A AVF 控制器：
 * - 严格使用 AOSP 运行时真实符号 `Disk.RWDisk` / `Disk.RODisk` 与 `@SystemApi` CPU 拓扑枚举；
 * - 通过 `stateLock` 与代际号 `generation` 串行化 `start` 与 `stop`，防止停止过程中残留后台拉起；
 * - 在 `onPayloadReady` 阶段主动调用 `connectVsock(controlPort)` 建立控制通道并完成心跳握手，
 *   支持直接向 Guest 发送 LMK 裁剪指令与动态分辨率重配置帧。
 */
class AvfVmController(
    private val context: Context,
    private val callbackExecutor: Executor = Executors.newSingleThreadExecutor(),
) {
    private val stateLock = Any()
    private val generation = AtomicLong(0L)
    private val frameSeq = AtomicInteger(1)

    @Volatile
    private var activeVm: VirtualMachine? = null

    @Volatile
    private var controlChannelPfd: ParcelFileDescriptor? = null

    fun isControlChannelConnected(): Boolean = controlChannelPfd != null

    fun startFromLaunchSpecJson(
        launchSpecJson: String,
        onEvent: (String) -> Unit,
        onRequireSingleCpuRetry: () -> Unit,
    ): Result<Unit> = runCatching {
        val myGen = generation.incrementAndGet()
        closeControlChannelLocked()

        val vmm = context.getSystemService(VirtualMachineManager::class.java)
            ?: error("当前设备未提供 VirtualMachineManager 服务")

        val spec = JSONObject(launchSpecJson)
        val vmName = spec.getString("vm_name")
        val memoryBytes = spec.getLong("memory_mib") * 1024L * 1024L
        val topologyStr = spec.getString("cpu_topology")
        val controlPort = spec.getJSONObject("vsock_ports").getLong("control_port")
        val topology = if (topologyStr == "one_cpu") {
            VirtualMachineConfig.CPU_TOPOLOGY_ONE_CPU
        } else {
            VirtualMachineConfig.CPU_TOPOLOGY_MATCH_HOST
        }

        val customBuilder = VirtualMachineCustomImageConfig.Builder()
            .setName(vmName)
            .setKernelPath(spec.getString("kernel_path"))
            .setInitrdPath(spec.getString("initrd_path"))

        val disks: JSONArray = spec.getJSONArray("disks")
        for (i in 0 until disks.length()) {
            val d = disks.getJSONObject(i)
            val path = d.getString("path")
            val writable = d.getBoolean("writable")
            val disk = if (writable) {
                VirtualMachineCustomImageConfig.Disk.RWDisk(path)
            } else {
                VirtualMachineCustomImageConfig.Disk.RODisk(path)
            }
            customBuilder.addDisk(disk)
        }

        spec.getString("kernel_cmdline")
            .split(' ')
            .filter { it.isNotBlank() }
            .forEach { param -> customBuilder.addParam(param) }

        val config = VirtualMachineConfig.Builder(context)
            .setProtectedVm(false)
            .setMemoryBytes(memoryBytes)
            .setCpuTopology(topology)
            .setDebugLevel(VirtualMachineConfig.DEBUG_LEVEL_FULL)
            .setCustomImageConfig(customBuilder.build())
            .build()

        val vm = synchronized(stateLock) {
            if (generation.get() != myGen) {
                error("启动请求在创建前已被取消")
            }
            activeVm?.let { prev ->
                try {
                    prev.stop()
                } catch (err: Throwable) {
                    Log.w("OpenAVM", "停止旧 AVF 实例返回异常", err)
                }
            }
            try {
                vmm.delete(vmName)
            } catch (err: Throwable) {
                Log.d("OpenAVM", "删除旧 AVF 配置（若不存在可忽略）: ${err.message}")
            }
            val created = vmm.create(vmName, config)
            if (generation.get() != myGen) {
                try {
                    created.stop()
                } catch (err: Throwable) {
                    Log.w("OpenAVM", "中止已取消的新建 AVF 实例失败", err)
                }
                error("启动请求在创建后已被取消")
            }
            activeVm = created
            created
        }

        var payloadStarted = false
        vm.setCallback(
            callbackExecutor,
            object : VirtualMachineCallback {
                override fun onPayloadStarted(vm: VirtualMachine) {
                    if (generation.get() != myGen) return
                    payloadStarted = true
                    onEvent("Guest 内核与负载已启动")
                }

                override fun onPayloadReady(vm: VirtualMachine) {
                    if (generation.get() != myGen) return
                    val handshake = establishControlChannel(vm, controlPort, myGen)
                    handshake.onSuccess {
                        onEvent("控制通道 Vsock:$controlPort 握手成功，实例就绪")
                    }.onFailure { err ->
                        onEvent("Guest 已启动但控制通道 Vsock:$controlPort 未连接：${err.message}")
                    }
                }

                override fun onPayloadFinished(vm: VirtualMachine, exitCode: Int) {
                    if (generation.get() != myGen) return
                    closeControlChannelLocked()
                    onEvent("Guest 正常退出 (code=$exitCode)")
                }

                override fun onError(vm: VirtualMachine, errorCode: Int, message: String) {
                    if (generation.get() != myGen) return
                    onEvent("AVF 异常 (code=$errorCode): $message")
                }

                override fun onStopped(vm: VirtualMachine, reason: Int) {
                    if (generation.get() != myGen) return
                    closeControlChannelLocked()
                    if (AvfRebootRecoveryPolicy.shouldRetrySingleCpu(reason, payloadStarted, topologyStr)) {
                        onEvent("检测到多核早期重启 (reason=$reason)，自动切换单核重试")
                        onRequireSingleCpuRetry()
                    } else {
                        onEvent("VM 已停止 (reason=$reason)")
                    }
                }
            },
        )

        synchronized(stateLock) {
            if (generation.get() != myGen) {
                try {
                    vm.clearCallback()
                } catch (err: Throwable) {
                    Log.w("OpenAVM", "清理已取消 VM 回调失败", err)
                }
                activeVm = null
                error("启动请求在运行前已被取消")
            }
            vm.run()
        }
    }

    private fun establishControlChannel(
        vm: VirtualMachine,
        controlPort: Long,
        expectedGen: Long,
    ): Result<Unit> = runCatching {
        val pfd = vm.connectVsock(controlPort)
        synchronized(stateLock) {
            if (generation.get() != expectedGen) {
                try {
                    pfd.close()
                } catch (err: Throwable) {
                    Log.w("OpenAVM", "关闭已取消的 Vsock 句柄失败", err)
                }
                error("实例已停止，取消控制通道挂接")
            }
            controlChannelPfd?.let { old ->
                try {
                    old.close()
                } catch (err: Throwable) {
                    Log.w("OpenAVM", "关闭旧控制通道句柄失败", err)
                }
            }
            controlChannelPfd = pfd
        }
        // 发送 OAVM Control 心跳握手帧（ChannelId=1, FrameFlags::HEARTBEAT=4）验证通道可写
        val seq = frameSeq.getAndIncrement()
        val hb = OpenAvmNativeBridge.nativeEncodeVsockFrame(1, 4, seq, ByteArray(0))
            ?: error("编码控制握手帧失败")
        sendControlFrame(hb).getOrThrow()
    }

    fun sendControlFrame(encodedFrame: ByteArray): Result<Unit> = runCatching {
        synchronized(stateLock) {
            val pfd = controlChannelPfd ?: throw VirtualMachineException("控制通道尚未建立")
            val out = FileOutputStream(pfd.fileDescriptor)
            out.write(encodedFrame)
            out.flush()
        }
    }

    fun nextFrameSeq(): Int = frameSeq.getAndIncrement()

    fun connectVsock(port: Long): Result<ParcelFileDescriptor> = runCatching {
        val vm = synchronized(stateLock) { activeVm }
            ?: throw VirtualMachineException("当前无运行中的 AVF 实例")
        vm.connectVsock(port)
    }

    fun stop(): Result<Unit> = runCatching {
        // 先递增代际使在途启动失效，再在锁内回收 VM 与 Vsock 句柄
        generation.incrementAndGet()
        synchronized(stateLock) {
            closeControlChannelLocked()
            activeVm?.let { vm ->
                try {
                    vm.clearCallback()
                } catch (err: Throwable) {
                    Log.w("OpenAVM", "停止时清理回调失败", err)
                }
                try {
                    vm.stop()
                } catch (err: Throwable) {
                    Log.w("OpenAVM", "停止 AVF 实例返回异常", err)
                }
            }
            activeVm = null
        }
    }

    private fun closeControlChannelLocked() {
        controlChannelPfd?.let { old ->
            try {
                old.close()
            } catch (err: Throwable) {
                Log.w("OpenAVM", "关闭控制通道句柄失败", err)
            }
        }
        controlChannelPfd = null
    }
}
