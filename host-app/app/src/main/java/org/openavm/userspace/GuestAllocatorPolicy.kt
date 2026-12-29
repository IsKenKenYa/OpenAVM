package org.openavm.userspace

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.PowerManager
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Neither graphics policy replaces the platform cache. Only graphics init may use one. */
internal suspend fun verifyAllocatorPolicy(
    context: Context, root: File, runId: String, compile: Boolean, composer: Boolean = false,
): Boolean = withContext(Dispatchers.IO) {
    check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
    val directory = validateGuestRoot(context.noBackupFilesDir, root)
    check(directory.name == "openavm-b-$runId")
    val source = "probes/${GuestPolicy.ALLOCATOR_CIL}"
    val cil = context.assets.open(source).use { GuestPolicy.allocatorSource(it) }
    val composerCil = if (composer) context.assets.open("probes/${GuestPolicy.COMPOSER_CIL}").use {
        GuestPolicy.composerSource(it)
    } else null
    val output = directory.resolve(GuestPolicy.FILE).toPath()
    val cached = GuestPolicy.restoreVerified(context.cacheDir, directory, allocator = true, composer = composer)
    if (!cached && !compile) return@withContext false
    try {
        if (!cached) {
            val file = Files.write(directory.toPath().resolve(GuestPolicy.ALLOCATOR_CIL), cil, CREATE_NEW)
            val extra = composerCil?.let {
                Files.write(directory.toPath().resolve(GuestPolicy.COMPOSER_CIL), it, CREATE_NEW)
            }
            val result = coroutineScope {
                val monitor = launch {
                    val power = requireNotNull(context.getSystemService(PowerManager::class.java))
                    while (true) {
                        check(power.currentThermalStatus < PowerManager.THERMAL_STATUS_SEVERE) {
                            "设备温度过高，已停止图形服务策略编译"
                        }
                        delay(5000)
                    }
                }
                try {
                    GuestProcess.run(context, directory, GuestTask.COMPILE_POLICY,
                        allocatorPolicy = true, composerPolicy = composer)
                } finally {
                    monitor.cancel()
                }
            }
            Files.delete(file)
            extra?.let { Files.delete(it) }
            check(!result.timedOut && result.exitCode == 0 && GuestPolicy.readSize(directory) != null) {
                "分配服务策略编译失败，未启用该服务"
            }
        }
        check(checkDecisions(context, directory, runId, sample = false, allocator = true, composer = composer)) {
            "分配服务策略判定不匹配，未启用该服务"
        }
        check(cached || GuestPolicy.saveVerified(directory, context.cacheDir, allocator = true, composer = composer)) {
            "分配服务策略摘要不匹配，未写入缓存"
        }
        true
    } finally {
        Files.deleteIfExists(output)
    }
}

internal fun allocatorStage(trace: String): String {
    if (TRUNCATED_EVIDENCE in trace) return "回执被截断，未确认注册"
    val executions = execRecord.findAll(trace).toList()
    fun pidOf(domain: String): String? {
        val pid = executions.singleOrNull { it.groupValues[2] == domain }?.groupValues?.get(1) ?: return null
        return pid.takeIf { executions.count { record -> record.groupValues[1] == pid } == 1 }
    }
    val pid = pidOf("hal_graphics_allocator_default") ?: return "未确认原版程序执行"
    val lines = trace.lines()
    val prefix = "OPENAVM_IPC pid=$pid role=10 step="
    val start = lines.indexOf("OPENAVM_EXEC pid=$pid context=u:r:hal_graphics_allocator_default:s0 secure=1")
    val session = lines.drop(start + 1).takeWhile { !it.startsWith("OPENAVM_ALLOCATOR pid=$pid exit_group=") }
    val connected = session.indexOf("${prefix}connect result=0")
    val manager = pidOf("servicemanager")
    val peer = "OPENAVM_IPC pid=$manager role=1 step="
    val allowed = session.indexOf("${peer}allow_allocator_add result=0")
    val published = session.indexOf("${prefix}allocator_add_reply method=5 result=0")
    if (connected < 0) return "PID $pid 已执行，未确认连接 Guest Binder"
    if (manager == null || session.indexOf("${prefix}map result=0") !in (connected + 1) until allowed ||
        session.indexOf("${peer}connected result=$pid") !in 0 until allowed || published <= allowed ||
        session.count { it.startsWith("${prefix}allocator_add_") } != 1) {
        return "PID $pid 已连接 Guest Binder，未确认注册成功"
    }
    val flinger = pidOf("surfaceflinger")
    val registered = "PID $pid 收到注册成功回执"
    if (flinger == null) return "$registered，尚未验证系统缓冲区分配"
    val client = "OPENAVM_IPC pid=$flinger role=9 step=allocator_"
    val replies = session.takeWhile {
        !it.startsWith("OPENAVM_FLINGER pid=$flinger exit_group=") &&
            !it.startsWith("${peer}allocator_disconnect ") && !it.startsWith("${peer}flinger_disconnect ")
    }.drop(published + 1)
    val found = replies.indexOf("${client}find_reply method=2 result=0")
    val handle = replies.indexOf("${client}handle result=0")
    val suffix = replies.indexOf("${client}query_reply method=4 result=0")
    val queried = found >= 0 && handle > found && suffix > handle &&
        replies.subList(handle + 1, suffix).contains("${client}query_reply method=16777215 result=0")
    return buildString {
        append(registered)
        if (queried) append("，SurfaceFlinger 已取得句柄，版本与 Mapper 后缀查询返回成功")
        val init = apexInitPid(lines)
        val mapped = lines.clientMap(manager, flinger, 9, "surfaceflinger")
        val managerExec = lines.indexOf("OPENAVM_EXEC pid=$manager context=u:r:servicemanager:s0 secure=1")
        if (!queried || init == null || init in setOf(pid, manager, flinger) ||
            managerExec !in (lines.indexOfFirst { it.startsWith("OPENAVM_POLICY ") } + 1) until start ||
            mapped !in (managerExec + 1) until lines.indexOf("${client}find_reply method=2 result=0") ||
            lines.clientMap(manager, pid, 10, "hal_graphics_allocator_default") < 0
        ) {
            append("，尚未验证系统缓冲区分配")
            return@buildString
        }
        appendAllocationResults(replies.drop(suffix + 1), manager, client)
    }
}

/** Only count an uninterrupted broker pair followed by the matching allocate2 completion.
 * Request and shape diagnostics are sampled, so they cannot be used to count transfers. */
private fun StringBuilder.appendAllocationResults(lines: List<String>, manager: String, client: String) {
    val expected = brokerPair(manager, "buffer")
    val success = "${client}query_reply method=2 result=0"
    val failed = Regex("""${client}query_(?:reply|failed) method=2 result=-[1-9]\d{0,9}""")
    var next = 0
    var delivered = 0
    var failures = 0
    for (line in lines) {
        when {
            line.startsWith("OPENAVM_IPC ") && " step=buffer_" in line ->
                next = if (expected.getOrNull(next) == line) next + 1 else -1
            " step=allocator_query_reply method=2 " in line || " step=allocator_query_failed method=2 " in line -> {
                if (line == success && next == expected.size) delivered++
                if (failed.matches(line)) failures++
                next = 0
            }
        }
    }
    if (delivered > 0) append("，已向 SurfaceFlinger 交付像素和元数据 $delivered 次")
    else append("，未确认系统缓冲区交付")
    if (failures > 0) append("，分配失败 $failures 次")
}
