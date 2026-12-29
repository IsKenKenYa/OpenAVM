package org.openavm.avf

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.system.virtualmachine.VirtualMachine
import android.system.virtualmachine.VirtualMachineCallback
import android.system.virtualmachine.VirtualMachineConfig
import android.system.virtualmachine.VirtualMachineCustomImageConfig
import android.system.virtualmachine.VirtualMachineException
import android.system.virtualmachine.VirtualMachineManager
import android.util.Log
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.SocketTimeoutException
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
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
    // 仅在宿主信息页的 IO 协程中读取。系统配置不能证明驱动已加载或 Guest 能渲染。
    internal fun hostEglDriver(): String = readProp("ro.hardware.egl")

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

internal class PfdControlStream(private val pfd: ParcelFileDescriptor) : ControlStream {
    // 只操作 AVF 返回的句柄。首次使用时设置非阻塞模式，失败也由会话的 use 关闭。
    private val descriptor by lazy {
        val fd = pfd.fileDescriptor
        val mode = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
        Os.fcntlInt(fd, OsConstants.F_SETFL, mode or OsConstants.O_NONBLOCK)
        fd
    }

    private fun awaitEvent(event: Int, timeoutMs: Int) {
        val poll = StructPollfd().apply {
            fd = descriptor
            events = event.toShort()
        }
        if (Os.poll(arrayOf(poll), timeoutMs) == 0) throw SocketTimeoutException("Vsock 收发超时")
        if ((poll.revents.toInt() and event) == 0) throw IOException("Vsock 连接已断开")
    }

    override fun read(buffer: ByteArray, offset: Int, timeoutMs: Int): Int {
        awaitEvent(OsConstants.POLLIN, timeoutMs)
        return Os.read(descriptor, buffer, offset, buffer.size - offset)
    }

    override fun write(buffer: ByteArray, offset: Int, timeoutMs: Int): Int {
        awaitEvent(OsConstants.POLLOUT, timeoutMs)
        return Os.write(descriptor, buffer, offset, buffer.size - offset)
    }

    override fun close() = pfd.close()
}

/**
 * 后端 A AVF 控制器：
 * - 严格使用 AOSP 运行时真实符号 `Disk.RWDisk` / `Disk.RODisk` 与 `@SystemApi` CPU 拓扑枚举；
 * - 通过 `stateLock` 与代际号 `generation` 串行化 `start` 与 `stop`，防止停止过程中残留后台拉起；
 * - 自定义镜像在 run 成功后独立探测 Guest 代理，收到心跳回包才允许写入控制指令。
 */
class AvfVmController(
    private val context: Context,
    private val serviceScope: CoroutineScope,
    private val callbackExecutor: Executor = Dispatchers.IO.limitedParallelism(1).asExecutor(),
) {
    private val stateLock = Any()
    private val generation = AtomicLong(0L)
    private val frameSeq = AtomicInteger(1)

    @Volatile
    private var activeVm: VirtualMachine? = null

    @Volatile
    private var controlSession: ControlSession? = null
    private var controlJob: Job? = null

    fun isControlChannelConnected(): Boolean = controlSession?.isConnected == true

    fun startFromLaunchSpecJson(
        launchSpecJson: String,
        onEvent: (String) -> Unit,
        onRequireSingleCpuRetry: () -> Unit,
    ): Result<Unit> = runCatching {
        val myGen = generation.incrementAndGet()
        synchronized(stateLock) {
            serviceScope.ensureActive()
            check(generation.get() == myGen) { "启动已取消" }
            closeControlChannelLocked()
        }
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

        val payloadStarted = AtomicBoolean(false)
        vm.setCallback(
            callbackExecutor,
            object : VirtualMachineCallback {
                override fun onPayloadStarted(vm: VirtualMachine) {
                    if (generation.get() != myGen) return
                    payloadStarted.set(true)
                    onEvent("Guest 内核与负载已启动")
                }

                override fun onPayloadReady(vm: VirtualMachine) {
                    if (generation.get() != myGen) return
                    Log.d("OpenAVM", "AVF 负载就绪，控制通道状态由独立心跳确认")
                }

                override fun onPayloadFinished(vm: VirtualMachine, exitCode: Int) {
                    if (!endControlSession(myGen)) return
                    onEvent("Guest 正常退出 (code=$exitCode)")
                }

                override fun onError(vm: VirtualMachine, errorCode: Int, message: String) {
                    if (!endControlSession(myGen)) return
                    onEvent("AVF 异常 (code=$errorCode): $message")
                }

                override fun onStopped(vm: VirtualMachine, reason: Int) {
                    if (!endControlSession(myGen)) return
                    if (AvfRebootRecoveryPolicy.shouldRetrySingleCpu(reason, payloadStarted.get(), topologyStr)) {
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
                if (activeVm === vm) activeVm = null
                error("启动请求在运行前已被取消")
            }
            vm.run()
            startControlSession(vm, controlPort, myGen, payloadStarted, onEvent)
        }
    }

    private fun startControlSession(
        vm: VirtualMachine,
        controlPort: Long,
        expectedGen: Long,
        payloadStarted: AtomicBoolean,
        onEvent: (String) -> Unit,
    ) {
        val session = ControlSession(
            connect = { PfdControlStream(vm.connectVsock(controlPort)) },
            newHeartbeat = {
                OpenAvmNativeBridge.nativeEncodeVsockFrame(1, 4, nextFrameSeq(), ByteArray(0))
                    ?: error("编码控制心跳失败")
            },
        )
        controlSession = session
        fun report(message: String) {
            if (generation.get() == expectedGen && controlSession === session) {
                onEvent(message)
            }
        }
        controlJob = serviceScope.launch(Dispatchers.IO) {
            session.run(
                onReady = {
                    // 自定义镜像即使没有负载回调，代理已响应后也不属于多核早期启动失败。
                    payloadStarted.set(true)
                    report("控制通道 Vsock:$controlPort 心跳已确认")
                },
                onFailure = { err, retry ->
                    Log.w("OpenAVM", "Vsock:$controlPort 控制通道异常", err)
                    val state = if (retry) "等待重连" else "已停止重试"
                    report("控制通道 Vsock:$controlPort $state：${err.message}")
                },
            )
        }
    }

    fun sendControlFrame(encodedFrame: ByteArray): Result<Unit> =
        controlSession?.send(encodedFrame)
            ?: Result.failure(VirtualMachineException("控制通道尚未建立"))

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

    private fun endControlSession(expectedGen: Long): Boolean = synchronized(stateLock) {
        if (generation.get() != expectedGen) return@synchronized false
        closeControlChannelLocked()
        true
    }

    private fun closeControlChannelLocked() {
        controlSession = null
        controlJob?.cancel()
        controlJob = null
    }
}
