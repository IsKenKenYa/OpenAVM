package org.openavm.userspace

import android.content.Context
import android.content.pm.ApplicationInfo
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val VULKAN_ASSET = "openavm-vulkan-probe"

internal enum class VulkanReadback(val description: String) {
    OK("4×4 离屏清屏回读匹配 16 个像素，未验证屏幕显示"),
    UNSUPPORTED("不支持所需的线性图像或内存类型"),
    RESOURCE("离屏资源准备失败"),
    RECORD("命令录制失败"),
    SUBMIT("队列提交失败"),
    WAIT("等待命令完成失败"),
    MAP("图像布局或映射失败"),
    MISMATCH("离屏像素与预期不符"),
}

internal data class VulkanQueue(
    val cpu: Boolean, val createDevice: Int?, val acquired: Boolean, val readback: VulkanReadback? = null,
)

// Android's fallback HAL can return VK_SUCCESS with no physical devices.
internal data class VulkanReport(val create: Int, val enumerate: Int?, val devices: Int, val queue: VulkanQueue? = null) {
    fun description() = when {
        create != 0 -> "Guest Vulkan 实例创建失败（$create）"
        enumerate != 0 -> "Guest Vulkan 设备枚举失败（$enumerate）"
        devices == 0 -> "Guest Vulkan 独立检查 · 枚举成功，但没有可用设备"
        else -> buildString {
            append("Guest Vulkan 独立检查 · 枚举到 $devices 个设备")
            if (queue != null) {
                if (queue.cpu) append("，首个为 CPU 软件设备")
                append(when {
                    queue.createDevice == null -> "，无图形队列族"
                    queue.createDevice != 0 -> "，逻辑设备创建失败（${queue.createDevice}）"
                    queue.acquired -> "，已取得图形队列"
                    else -> "，图形队列句柄为空"
                })
            }
            append("，").append(queue?.readback?.description ?: "未验证渲染")
        }
    }
}

private val receipt = Regex(
    """OPENAVM_VULKAN_V1 create=(0|-?[1-9]\d{0,9}) enumerate=(skipped|0|-?[1-9]\d{0,9}) devices=(0|[1-9]\d?)""" +
        """(?: cpu=([01]) graphics=([01]) createDevice=(skipped|0|-?[1-9]\d{0,9}) queue=([01])(?: readback=([a-z]{2,11}))?)?""",
)

internal fun guestVulkanReport(result: GuestOutput): VulkanReport? {
    if (result.timedOut || result.exitCode != 0) return null
    val values = receipt.matchEntire(result.output.removeSuffix("\n"))?.groupValues ?: return null
    val create = values[1].toIntOrNull() ?: return null
    val enumerate = if (values[2] == "skipped") null else values[2].toIntOrNull() ?: return null
    val devices = values[3].toInt()
    if ((create == 0) != (enumerate != null) || devices > 64 || (devices != 0 && enumerate != 0)) return null
    if (values[4].isEmpty()) return VulkanReport(create, enumerate, devices)
    if (devices == 0) return null
    val device = if (values[6] == "skipped") null else values[6].toIntOrNull() ?: return null
    val acquired = values[7] == "1"
    if ((values[5] == "1") != (device != null) || (acquired && device != 0)) return null
    val readback = if (values[8].isEmpty()) null else {
        if (!acquired) return null
        VulkanReadback.entries.singleOrNull { it.name.lowercase() == values[8] } ?: return null
    }
    return VulkanReport(create, enumerate, devices, VulkanQueue(values[4] == "1", device, acquired, readback))
}

/** Run after init cleanup in the same verified image, without host drivers or device nodes. */
internal suspend fun checkGuestVulkan(
    context: Context, root: File, runId: String, apex: GuestActivatedApex,
): VulkanReport? = withContext(Dispatchers.IO) {
    check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
    val directory = validateGuestRoot(context.noBackupFilesDir, root)
    check(directory.name == "openavm-b-$runId")
    val log = File(context.cacheDir, "guest-VULKAN.log")
    if (!copyProbe(context, directory, VULKAN_ASSET)) {
        log.writeText("run=$runId missing debug asset\n")
        return@withContext null
    }
    val runner = context.applicationInfo.runnerPrefix() + "libopenavm_runner.so"
    val command = ProcessBuilder(listOf("/system/bin/linker64", runner) + apex.vulkanArguments(directory))
        .directory(directory)
    command.environment().clear()
    command.environment()["TMPDIR"] = directory.path
    val result = collectGuestOutput(command.start(), 25_000L)
    val report = guestVulkanReport(result)
    log.writeText(buildString {
        appendLine("run=$runId valid=${report != null} exit=${result.exitCode} timeout=${result.timedOut}")
        if (report != null) appendLine(result.output.trimEnd())
    })
    report
}
