package org.openavm.avf

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.virtualmachine.VirtualMachine
import android.system.virtualmachine.VirtualMachineCallback
import android.system.virtualmachine.VirtualMachineConfig
import android.system.virtualmachine.VirtualMachineCustomImageConfig
import android.system.virtualmachine.VirtualMachineException
import android.system.virtualmachine.VirtualMachineManager
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

const val PERM_MANAGE_VM = "android.permission.MANAGE_VIRTUAL_MACHINE"
const val PERM_USE_CUSTOM_VM = "android.permission.USE_CUSTOM_VIRTUAL_MACHINE"
const val FEATURE_AVF = "android.software.virtualization_framework"

/**
 * 一次性授权命令构造器：
 * - 授权写入 PackageManager 后跨重启持久化，禁止常驻 Shizuku 守护进程；
 * - Android 17+ 可选附加 hidden_api_blacklist_exemptions（主路径仍严格只用 @SystemApi 拓扑枚举）。
 */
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

/**
 * 宿主能力探测（纯只读探测，不触发隐藏反射副作用），序列化为 JSON 交由 Rust Quirk 引擎决策。
 */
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
            runCatching {
                val vmm = context.getSystemService(VirtualMachineManager::class.java)
                if (vmm != null) {
                    val caps = vmm.capabilities
                    supportsNonProtected = (caps and VirtualMachineManager.CAPABILITY_NON_PROTECTED_VM) != 0
                    supportsProtected = (caps and VirtualMachineManager.CAPABILITY_PROTECTED_VM) != 0
                }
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
 * Tensor G3/G4 等设备多核启动触发 STOP_REASON_REBOOT 时决定是否自动降级单核重试。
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
 * - 严格只调用 @SystemApi 公开的 `VirtualMachineConfig.Builder.setCpuTopology(ONE_CPU / MATCH_HOST)`；
 * - 彻底不调用被 `vmlauncher_app` 锁定的 `IVirtualizationServiceInternal` 与 `vmnic`；
 * - 所有显示、音频、输入、网络、存储均通过 `connectVsock(port)` 主动出站建立多路复用通道。
 */
class AvfVmController(
    private val context: Context,
    private val callbackExecutor: Executor = Executors.newSingleThreadExecutor(),
) {
    private var activeVm: VirtualMachine? = null

    fun startFromLaunchSpecJson(
        launchSpecJson: String,
        onEvent: (String) -> Unit,
        onRequireSingleCpuRetry: () -> Unit,
    ): Result<Unit> = runCatching {
        val vmm = context.getSystemService(VirtualMachineManager::class.java)
            ?: error("当前设备未提供 VirtualMachineManager 服务")

        val spec = JSONObject(launchSpecJson)
        val vmName = spec.getString("vm_name")
        val memoryBytes = spec.getLong("memory_mib") * 1024L * 1024L
        val topologyStr = spec.getString("cpu_topology")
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
                VirtualMachineCustomImageConfig.Disk.RwDisk(path)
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

        runCatching { vmm.delete(vmName) }
        val vm = vmm.create(vmName, config)
        activeVm = vm

        var payloadStarted = false
        vm.setCallback(
            callbackExecutor,
            object : VirtualMachineCallback {
                override fun onPayloadStarted(vm: VirtualMachine) {
                    payloadStarted = true
                    onEvent("Guest 内核与负载已启动")
                }

                override fun onPayloadReady(vm: VirtualMachine) {
                    onEvent("Guest 服务就绪，可建立 Vsock 通道")
                }

                override fun onPayloadFinished(vm: VirtualMachine, exitCode: Int) {
                    onEvent("Guest 正常退出 (code=$exitCode)")
                }

                override fun onError(vm: VirtualMachine, errorCode: Int, message: String) {
                    onEvent("AVF 异常 (code=$errorCode): $message")
                }

                override fun onStopped(vm: VirtualMachine, reason: Int) {
                    if (AvfRebootRecoveryPolicy.shouldRetrySingleCpu(reason, payloadStarted, topologyStr)) {
                        onEvent("检测到多核早期重启 (reason=$reason)，自动切换单核重试")
                        onRequireSingleCpuRetry()
                    } else {
                        onEvent("VM 已停止 (reason=$reason)")
                    }
                }
            },
        )
        vm.run()
    }

    fun connectVsock(port: Long): Result<ParcelFileDescriptor> = runCatching {
        val vm = activeVm ?: throw VirtualMachineException("当前无运行中的 AVF 实例")
        vm.connectVsock(port)
    }

    fun stop(): Result<Unit> = runCatching {
        activeVm?.stop()
        activeVm?.clearCallback()
        activeVm = null
    }
}
