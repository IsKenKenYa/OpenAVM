package org.openavm.userspace

import android.content.Context
import android.content.pm.ApplicationInfo
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class BootStage(val order: Int) {
    PREPARING(0),
    APEX(1),
    ZYGOTE(2),
    SYSTEM_SERVICES(3),
    FIRST_FRAME(4),
    LOCK_SCREEN(5),
    DESKTOP_READY(6),
    APP_INSTALLED(7),
    APP_OPENED(8),
}

internal enum class EndReason {
    USER, THERMAL, RECLAIMED, DISCONNECTED, NO_DISPLAY, FALLBACK_LIMIT,
    CANCELLED, TIMEOUT, SIGNAL_TERM, SIGNAL_KILL, CRASH, PROCESS_EXIT,
}

internal data class InstallEvidence(val installed: Boolean = false, val opened: Boolean = false)

internal data class BootReport(
    val runId: String,
    val stage: BootStage,
    val end: EndReason,
    val exitCode: Int?,
    val timedOut: Boolean,
    val pipeIncomplete: Boolean,
    val evidence: String? = null,
    val stageUnknownReason: String? = null,
)

private val bootCompletedAction = Regex(
    """(?:\[\s*[0-9]+\.[0-9]{6}]\s*|<6>)?init: processing action \(sys\.boot_completed=1\) """ +
        """from \(/system/etc/init/hw/init\.rc:[0-9]+\)""",
)
private val bootAnimationStopped = Regex(
    """(?:\[\s*[0-9]+\.[0-9]{6}]\s*|<6>)?init: Service 'bootanim' \(pid [1-9][0-9]*\) """ +
        """exited with status 0(?: waiting took [0-9.]+ seconds| oneshot service took [0-9.]+ seconds in background)?""",
)
private const val STREAM_FIRST_FRAME = "appos-kernel: stream first frame"
private val previewFrameLine = Regex(
    """appos-kernel: preview [0-9a-f]{32} width=[0-9]{1,4} height=[0-9]{1,4} format=[12] """ +
        """color=[0-9]{1,10} bytes=[0-9]{1,9} sha256=[a-f0-9]{64}""",
)
private const val TOUCH_REPORT_QUEUED = "appos-kernel: touch report queued"
private const val NAVIGATION_KEY_QUEUED = "appos-kernel: Guest navigation key queued"
private val kernelApex = Regex("""<6>apexd: Activated (44|39) packages\. duration=[0-9]+ms""")
private val kernelZygoteStart = Regex("""<6>init: \.\.\. started service 'zygote' has pid [1-9][0-9]*""")
private val kernelServerCaller = Regex(
    """<6>servicemanager: Caller\(pid=[1-9][0-9]*,uid=1000,sid=u:r:system_server:s0\) """,
)

private fun String.withoutKernelLevel(): String = if (startsWith("<6>")) substring(3) else this

private fun String.isFrameLine(): Boolean =
    withoutKernelLevel() == STREAM_FIRST_FRAME || previewFrameLine.matches(withoutKernelLevel())

internal fun bootFrameEvidence(log: String): Boolean = log.lineSequence().any { it.isFrameLine() }

internal fun safeFailureReason(stderr: String): String? = when {
    stderr.lineSequence().any { it.startsWith("appos-kernel: first stage:") } -> "FIRST_STAGE"
    stderr.lineSequence().any { it.startsWith("appos-unpack:") } -> "UNPACK"
    else -> null
}

// TIMEOUT is reserved for callers with a finite timeout; the current init call
// passes Long.MAX_VALUE, so production init ends through session End reasons.
internal fun endReason(end: AppOsSession.End?, timedOut: Boolean, exitCode: Int?): EndReason = when (end) {
    AppOsSession.End.USER -> EndReason.USER
    AppOsSession.End.THERMAL -> EndReason.THERMAL
    AppOsSession.End.RECLAIMED -> EndReason.RECLAIMED
    AppOsSession.End.DISCONNECTED -> EndReason.DISCONNECTED
    AppOsSession.End.NO_DISPLAY -> EndReason.NO_DISPLAY
    AppOsSession.End.FALLBACK_LIMIT -> EndReason.FALLBACK_LIMIT
    null -> when {
        timedOut -> EndReason.TIMEOUT
        exitCode == null -> EndReason.PROCESS_EXIT
        exitCode == 143 -> EndReason.SIGNAL_TERM
        exitCode == 137 -> EndReason.SIGNAL_KILL
        exitCode == 0 -> EndReason.PROCESS_EXIT
        else -> EndReason.CRASH
    }
}

/**
 * Only the run-scoped verdict tokens written by GuestInstall.kt are accepted:
 * install=VERIFIED (installed), install=OPEN_REQUESTED (installed and confirmed
 * foreground-open by the E receipt), install=OPEN_FAILED (installed, open not
 * confirmed). Package names and raw Guest output are never retained.
 */
internal fun installEvidence(log: String, runId: String): InstallEvidence {
    var installed = false
    var opened = false
    val prefix = "run=$runId "
    for (line in log.lineSequence()) {
        if (!line.startsWith(prefix)) continue
        val tokens = line.substring(prefix.length).split(' ', '\t').filter { it.isNotEmpty() }.toSet()
        when {
            "install=OPEN_REQUESTED" in tokens -> {
                installed = true
                opened = true
            }
            "install=VERIFIED" in tokens || "install=OPEN_FAILED" in tokens -> installed = true
        }
    }
    return InstallEvidence(installed, opened)
}

/**
 * Advances only on ordered receipts. A session-wide frame count can prove that
 * some frame was delivered (FIRST_FRAME), but it cannot prove a post-boot frame:
 * lock screen and desktop stages require frame and input lines ordered after both
 * boot_completed and bootanim exit. Unknown ordering stays at the lower stage.
 */
internal fun resolveBootStage(
    log: String,
    base: BootStage,
    frameSeen: Boolean,
    install: InstallEvidence = InstallEvidence(),
): BootStage {
    var stage = base
    fun advance(next: BootStage) {
        if (next.order > stage.order) stage = next
    }
    val lines = log.lines()
    val frameIndexes = lines.withIndex().filter { it.value.isFrameLine() }.map { it.index }
    if (frameSeen || frameIndexes.isNotEmpty()) advance(BootStage.FIRST_FRAME)
    val bootIndex = lines.indexOfFirst { bootCompletedAction.matches(it) }
    val animationIndex = lines.indexOfFirst { bootAnimationStopped.matches(it) }
    if (bootIndex >= 0 && animationIndex >= 0) {
        val readyAt = maxOf(bootIndex, animationIndex)
        val postReadyFrame = frameIndexes.any { it > readyAt }
        if (postReadyFrame) {
            advance(BootStage.LOCK_SCREEN)
            val inputAfterReady = lines.withIndex().any { (index, line) ->
                index > readyAt && (line.withoutKernelLevel() == TOUCH_REPORT_QUEUED ||
                    line.withoutKernelLevel() == NAVIGATION_KEY_QUEUED)
            }
            if (inputAfterReady) advance(BootStage.DESKTOP_READY)
        }
    }
    if (install.installed) advance(BootStage.APP_INSTALLED)
    if (install.opened) advance(BootStage.APP_OPENED)
    return stage
}

internal data class StageSnapshot(val stage: BootStage, val unknownReason: String? = null)

/** Bounded tail reader: keeps at most [limit] bytes and drops a partially cut first line. */
internal fun readKernelTail(input: InputStream, limit: Int = 256 * 1024): String {
    require(limit > 0)
    var tail = ByteArray(0)
    var truncated = false
    val chunk = ByteArray(8192)
    while (true) {
        val read = input.read(chunk)
        if (read < 0) break
        if (read == 0) continue
        if (tail.size + read <= limit) {
            val next = ByteArray(tail.size + read)
            System.arraycopy(tail, 0, next, 0, tail.size)
            System.arraycopy(chunk, 0, next, tail.size, read)
            tail = next
        } else {
            truncated = true
            val fromChunk = minOf(read, limit)
            val fromTail = limit - fromChunk
            val next = ByteArray(limit)
            if (fromTail > 0) System.arraycopy(tail, tail.size - fromTail, next, 0, fromTail)
            System.arraycopy(chunk, read - fromChunk, next, fromTail, fromChunk)
            tail = next
        }
    }
    var text = String(tail, Charsets.UTF_8)
    if (truncated) {
        val newline = text.indexOf('\n')
        text = if (newline >= 0) text.substring(newline + 1) else ""
    }
    return text
}

/** A missing kernel log is an explicit unknown snapshot, never a silent PREPARING result. */
internal fun kernelStageSnapshot(kernel: String?, apexCount: Int, base: BootStage): StageSnapshot =
    if (kernel == null) {
        StageSnapshot(base, if (base == BootStage.PREPARING) "KMSG_UNAVAILABLE" else null)
    } else {
        StageSnapshot(kernelBootStage(kernel, apexCount, base), null)
    }

/** A per-run state machine. Terminal evidence is frozen and foreign run IDs are ignored. */
internal class BootTracker(val runId: String) {
    var stage: BootStage = BootStage.PREPARING
        private set
    var install: InstallEvidence = InstallEvidence()
        private set
    var evidence: String? = null
        private set
    private var terminal: BootReport? = null
    val report: BootReport? get() = terminal

    @Synchronized
    fun advance(runId: String, next: BootStage): Boolean {
        if (runId != this.runId || terminal != null) return false
        if (next.order > stage.order) stage = next
        return true
    }

    @Synchronized
    fun observeFrame(runId: String): Boolean = advance(runId, BootStage.FIRST_FRAME)

    @Synchronized
    fun observeEvidence(runId: String, evidence: String?) {
        if (runId != this.runId || terminal != null) return
        this.evidence = evidence
    }

    @Synchronized
    fun observeInstall(runId: String, evidence: InstallEvidence): Boolean {
        if (runId != this.runId || terminal != null) return false
        val installed = install.installed || evidence.installed || evidence.opened
        val opened = install.opened || evidence.opened
        install = InstallEvidence(installed, opened)
        if (opened) advance(runId, BootStage.APP_OPENED)
        else if (installed) advance(runId, BootStage.APP_INSTALLED)
        return true
    }

    @Synchronized
    fun observeLog(runId: String, log: String, frameSeen: Boolean): BootStage? {
        if (runId != this.runId || terminal != null) return null
        val next = resolveBootStage(log, stage, frameSeen, install)
        if (next.order > stage.order) stage = next
        return stage
    }

    @Synchronized
    fun finish(
        runId: String, end: AppOsSession.End?, timedOut: Boolean, exitCode: Int?,
        pipeIncomplete: Boolean = false, evidence: String? = null,
    ): BootReport? {
        if (runId != this.runId) return null
        terminal?.let { return it }
        val report = BootReport(
            this.runId, stage, endReason(end, timedOut, exitCode), exitCode,
            timedOut, pipeIncomplete, evidence ?: this.evidence,
        )
        terminal = report
        return report
    }

    @Synchronized
    fun cancel(runId: String, unknownReason: String? = null): BootReport? {
        if (runId != this.runId) return null
        terminal?.let { return it }
        val report = BootReport(
            this.runId, stage, EndReason.CANCELLED, null, false, false,
            stageUnknownReason = unknownReason,
        )
        terminal = report
        return report
    }
}

/** Kernel log fallback used only when init's stderr was lost during cancellation. */
internal fun kernelBootStage(
    log: String,
    apexCount: Int,
    base: BootStage = BootStage.PREPARING,
    frameSeen: Boolean = false,
    install: InstallEvidence = InstallEvidence(),
): BootStage {
    var stage = base
    fun advance(next: BootStage) {
        if (next.order > stage.order) stage = next
    }
    val lines = log.lines()
    if (lines.any { kernelApex.matchEntire(it)?.groupValues?.get(1) == apexCount.toString() }) {
        advance(BootStage.APEX)
    }
    if (stage >= BootStage.APEX && lines.any(kernelZygoteStart::matches)) advance(BootStage.ZYGOTE)
    if (stage >= BootStage.ZYGOTE && lines.any { kernelServerCaller.containsMatchIn(it) }) {
        advance(BootStage.SYSTEM_SERVICES)
    }
    return resolveBootStage(log, stage, frameSeen, install)
}

private val managerStart = Regex("""(?m)^<6>init: \.\.\. started service 'servicemanager' has pid ([1-9]\d{0,8})$""")
private val managerBinder = Regex("""OPENAVM_BINDER pid=([1-9]\d{0,8}) handle=([1-9]\d{0,18}) event=(manager_ext|manager|looper|poll_add)""")

/** 重启时只核实最后一次启动的子进程。不能用前一次的注册记录证明新进程启动。 */
internal fun lastManagerExit(kernelLog: String): String? {
    val started = managerStart.findAll(kernelLog).lastOrNull() ?: return null
    val pid = started.groupValues[1]
    return pid.takeIf {
        kernelLog.substring(started.range.last + 1).lineSequence().any { line ->
            line.startsWith("<6>init: Service 'servicemanager' (pid $pid) exited")
        }
    }
}

/** 仅确认这一进程已获添加权限且在同一个 Binder 句柄上注册并加入轮询。 */
internal fun managerPollPid(task: GuestTask, trace: String, kernelLog: String): String? {
    val execs = execRecord.findAll(trace).filter { it.groupValues[2] == "servicemanager" }
    val exec = when (task) {
        GuestTask.START_INIT -> {
            val pid = managerStart.findAll(kernelLog).lastOrNull()?.groupValues?.get(1) ?: return null
            if (lastManagerExit(kernelLog) != null) return null
            execs.singleOrNull { it.groupValues[1] == pid }
        }
        GuestTask.SERVICE_MANAGER -> execs.singleOrNull()
        else -> null
    } ?: return null
    val pid = exec.groupValues[1]
    val lines = trace.lineSequence()
    if (task == GuestTask.SERVICE_MANAGER && lines.none {
        it == "OPENAVM_POLICY pid=$pid version=${GuestPolicy.VERSION} generation=1"
    }) return null
    val access = "OPENAVM_ACCESS pid=$pid class=service_manager target=manager add=allow"
    val markers = lines.filter {
        it.startsWith("OPENAVM_EXEC pid=$pid ") ||
            it.startsWith("OPENAVM_ACCESS pid=$pid ") || it.startsWith("OPENAVM_BINDER pid=$pid ")
    }.take(5).toList()
    if (markers.size != 5 || markers[0] != exec.value || markers[1] != access) return null
    val manager = managerBinder.matchEntire(markers[2]) ?: return null
    val (owner, handle, event) = manager.destructured
    if (owner != pid || handle.toLongOrNull() == null || event != "manager_ext") return null
    val binder = "OPENAVM_BINDER pid=$pid handle=$handle event="
    return pid.takeIf { markers[3] == binder + "looper" && markers[4] == binder + "poll_add" }
}

private val keystoreStart = Regex("""(?m)^<6>init: \.\.\. started service 'keystore2' has pid ([1-9]\d{0,8})$""")

internal fun processedGuestManifests(kernel: String): Boolean = listOf("Device", "Framework").all { kind ->
    kernel.lineSequence().any {
        it == "<6>servicemanager: get${kind}HalManifest: Successfully processed VINTF information"
    }
}

/** 对应子进程的执行、映射与实例查询。服务注册、HAL 可用性和模块上报需要各自的证据。 */
internal fun keystoreEvidence(trace: String, kernel: String): String? {
    val pid = keystoreStart.findAll(kernel).singleOrNull()?.groupValues?.get(1) ?: return null
    val records = trace.lineSequence().filter {
        it.startsWith("OPENAVM_EXEC pid=$pid ") || it.startsWith("OPENAVM_IPC pid=$pid ")
    }.toList()
    if (records.firstOrNull() != "OPENAVM_EXEC pid=$pid context=u:r:keystore:s0 secure=1") return null
    val manager = managerPollPid(GuestTask.START_INIT, trace, kernel)
    val mapped = manager != null && manager != pid &&
        trace.lineSequence().count { it == "OPENAVM_IPC pid=$manager role=1 step=connected result=$pid" } == 1 &&
        records.getOrNull(1) == "OPENAVM_IPC pid=$pid role=3 step=connect result=0" &&
        records.getOrNull(2) == "OPENAVM_IPC pid=$pid role=3 step=map result=0"
    val exited = kernel.lineSequence().any { it.startsWith("<6>init: Service 'keystore2' (pid $pid) exited") }
    val ipc = "OPENAVM_IPC pid=$pid role=3 step="
    // A live process, a policy allow, and a liblog line alone are all insufficient.
    // Correlate the two public addService calls with their own manager and client.
    fun registered(name: String): Boolean {
        if (!mapped || TRUNCATED_EVIDENCE in trace) return false
        val sequence = trace.lineSequence().filter {
            it == ipc + "map result=0" || " step=allow_${name}_add " in it ||
                " step=${name}_add_reply " in it
        }.toList()
        return sequence == listOf(
            ipc + "map result=0",
            "OPENAVM_IPC pid=$manager role=1 step=allow_${name}_add result=0",
            ipc + "${name}_add_reply method=5 result=0",
        )
    }
    val replies = trace.lineSequence().filter { it.startsWith("OPENAVM_IPC ") && " step=keymint_instances_" in it }.toList()
    val empty = mapped && TRUNCATED_EVIDENCE !in trace && replies == listOf(
        ipc + "keymint_instances_reply method=10 result=0",
        ipc + "keymint_instances_empty result=0",
    ) && processedGuestManifests(kernel)
    return buildString {
        append("keystore2 已执行")
        if (mapped) append("，已连接 Guest Binder 并映射接收区")
        if (empty) append("，查询到的 KeyMint 实例列表为空")
        if (registered("keystore")) {
            append("，Keystore 主服务注册收到正常回复")
            if (registered("maintenance")) append("，维护服务注册收到正常回复")
            if (exited) append("，随后退出")
        } else {
            if (exited) append("，随后退出")
            append("，未确认服务注册")
        }
    }
}

private val bootProperties = linkedMapOf(
    "init.svc.servicemanager" to "服务管理器",
    "servicemanager.ready" to "就绪标记",
    "ro.casefolding.adjusted" to "大小写调整",
    "init.svc.apexd-bootstrap" to "APEX 引导",
    "init.svc.apexd" to "APEX 服务",
    "apexd.status" to "APEX",
    "init.svc.openavm-keymint" to "软件 KeyMint 服务",
    "init.svc.keystore2" to "Keystore 服务",
    "init.svc.system_suspend" to "Guest 休眠服务（SystemSuspend）",
    "init.svc.surfaceflinger" to "图形合成进程（SurfaceFlinger）",
    "service.sf.prime_shader_cache" to "SurfaceFlinger 着色器缓存预热",
    "keystore.module_hash.sent" to "Keystore 模块摘要",
    "init.svc.derive_sdk" to "SDK 派生服务",
    "init.svc.derive_classpath" to "类路径服务",
    "init.svc.art_boot" to "ART 启动服务",
    "init.svc.odsign" to "odsign 服务",
    "odsign.key.done" to "odsign 密钥阶段",
    "keystore.boot_level" to "Keystore 启动级别",
    "init.svc.apexd-snapshotde" to "APEX 设备加密数据快照服务",
    "odsign.verification.done" to "odsign 验证完成标记",
    "odsign.verification.success" to "odsign 验证成功标记",
    "ro.zygote" to "Zygote 配置",
    "sys.use_memfd" to "Guest memfd 开关",
    "dalvik.vm.heapstartsize" to "初始堆",
    "dalvik.vm.heapgrowthlimit" to "常规堆上限",
    "dalvik.vm.heapsize" to "最大堆",
    "dalvik.vm.heaptargetutilization" to "堆利用率目标",
    "dalvik.vm.heapminfree" to "最小空闲堆",
    "dalvik.vm.heapmaxfree" to "最大空闲堆",
    "init.svc.zygote" to "Zygote",
    "sys.system_server.start_count" to "system_server 启动次数",
    "sys.system_server.start_elapsed" to "启动时距开机（毫秒，含休眠）",
    "sys.system_server.start_uptime" to "启动时距开机（毫秒，不含休眠）",
    "sys.boot_completed" to "开机标记",
)

internal fun bootPropertyArguments(root: File, key: String): List<String> {
    require(key in bootProperties)
    val args = guestArguments(root, GuestTask.READ_FINGERPRINT)
    check(args.takeLast(2) == listOf("/system/bin/getprop", "ro.build.fingerprint"))
    return args.dropLast(1) + key
}

private val propertyLine = Regex("""[A-Za-z0-9_.-]{1,64}\n""")

/** getprop 对不存在的属性和空值都打印一个换行。空输出则缺少完整回执。 */
internal fun bootPropertyReading(result: GuestOutput): String = when {
    result.timedOut -> "读取超时"
    result.exitCode != 0 -> "读取失败"
    result.output == "\n" -> "未设置或为空"
    !propertyLine.matches(result.output) -> "返回格式异常"
    else -> result.output.dropLast(1)
}

private val snapshotStart = Regex("""<6>init: \.\.\. started service 'apexd-snapshotde' has pid ([1-9]\d{0,8})""")
private val snapshotExit = Regex(
    """<6>init: Service 'apexd-snapshotde' \(pid ([1-9]\d{0,8})\) exited with status (0|[1-9]\d{0,2}) waiting took \d+(?:\.\d+)? seconds""",
)

/** 同一 apexd 域也用于引导和常驻服务。只采信本次 snapshotde 子进程的独立退出码。 */
internal fun snapshotDeExitCode(trace: String, kernel: String): Int? {
    val events = trace.lineSequence().filter { it.startsWith("OPENAVM_") }.toList()
    if (TRUNCATED_EVIDENCE in events) return null
    val init = apexInitPid(events) ?: return null
    val lines = kernel.lines()
    val start = lines.singleOrNull { it.startsWith("<6>init: ... started service 'apexd-snapshotde' ") } ?: return null
    val pid = snapshotStart.matchEntire(start)?.groupValues?.get(1) ?: return null
    if (pid == init || lines.count { it.startsWith("<6>init: ... started service '") && it.endsWith(" has pid $pid") } != 1) {
        return null
    }
    val exit = lines.singleOrNull { it.startsWith("<6>init: Service 'apexd-snapshotde' ") } ?: return null
    val (exited, status) = snapshotExit.matchEntire(exit)?.destructured ?: return null
    if (pid != exited || lines.indexOf(exit) <= lines.indexOf(start)) return null
    val check = events.singleOrNull { it.startsWith("OPENAVM_APEX pid=$pid ") } ?: return null
    val mode = Regex("""OPENAVM_APEX pid=$pid mode=snapshotde check=0 ns=[1-9]\d{0,19}""")
    val exec = events.singleOrNull { it.startsWith("OPENAVM_EXEC pid=$pid ") } ?: return null
    if (!mode.matches(check) || exec != "OPENAVM_EXEC pid=$pid context=u:r:apexd:s0 secure=1" ||
        events.indexOf(check) <= events.indexOfFirst { it.startsWith("OPENAVM_POLICY ") } ||
        events.indexOf(exec) <= events.indexOf(check)
    ) return null
    return status.toIntOrNull()?.takeIf { it in 0..255 }
}

internal fun zygoteStartReached(kernel: String): Boolean = kernel.lineSequence().any {
    it == "<6>init: processing action (zygote-start) from (/system/etc/init/hw/init.rc:1062)"
}

private val zygoteDescriptors = Regex("fd_entries=[1-9][0-9]{0,2} bound_sockets=2")
private const val PRELOAD_END = "java=preload_end class_id=00000000"

// The manager passes the socket before logging connected. The client can log
// connect first. Only these two adjacent, PID-bound events may trade places.
private fun List<String>.matchesConnectionSequence(expected: List<String>): Boolean {
    if (this == expected) return true
    val index = expected.indexOfFirst { " role=1 step=connected result=" in it }
    if (size != expected.size || index !in 0 until expected.lastIndex ||
        !expected[index + 1].endsWith(" step=connect result=0")
    ) return false
    return this == expected.toMutableList().apply { java.util.Collections.swap(this, index, index + 1) }
}

/** Correlate the two ends of the first addService. A reply covers this service only. */
private fun serverDumperRegistered(
    events: List<String>, manager: String, child: String, parent: String,
): Boolean {
    if (manager == child || manager == parent) return false
    val server = "OPENAVM_SERVER pid=$child parent=$parent event="
    val sm = "OPENAVM_IPC pid=$manager role=1 step="
    val client = "OPENAVM_IPC pid=$child role=7 step="
    val sequence = events.filter {
        it.startsWith(server) || it.startsWith(client) ||
            it.endsWith(" role=1 step=connected result=$child") ||
            " step=allow_server_dumper_add " in it || " step=server_dumper_add_reply " in it
    }
    val expected = listOf(
        server + "forked", server + "startup", server + "domain",
        sm + "connected result=$child", client + "connect result=0", client + "map result=0",
        server + "library", sm + "allow_server_dumper_add result=0",
        client + "server_dumper_add_reply method=5 result=0",
    )
    return sequence.take(expected.size).matchesConnectionSequence(expected) &&
        sequence.drop(expected.size).none {
            it in expected || "dumper_add" in it || it.endsWith("connected result=$child")
        }
}

private fun singleServicePid(kernel: List<String>, service: String, allowExit: Boolean = false): String? {
    val start = kernel.singleOrNull { it.startsWith("<6>init: ... started service '$service' ") } ?: return null
    val pid = Regex("""<6>init: \.\.\. started service '$service' has pid ([1-9]\d{0,8})""")
        .matchEntire(start)?.groupValues?.get(1) ?: return null
    return pid.takeIf {
        kernel.count { it.startsWith("<6>init: ... started service '") && it.endsWith(" has pid $pid") } == 1 &&
            (allowExit || kernel.none { it.startsWith("<6>init: Service '$service' (pid $pid) ") })
    }
}

/** A surviving compositor can keep rendering offscreen after the only
 * Zygote was reaped. Only use init's PID-bound records from this run. */
internal fun graphicsZygoteExhausted(kernel: String): Boolean {
    val lines = kernel.lines()
    val sf = singleServicePid(lines, "surfaceflinger") ?: return false
    val zygote = singleServicePid(lines, "zygote", allowExit = true) ?: return false
    val started = lines.indexOf("<6>init: ... started service 'zygote' has pid $zygote")
    val compositor = lines.indexOf("<6>init: ... started service 'surfaceflinger' has pid $sf")
    val boot = lines.indexOf("<3>init: Control message: Could not find 'bootanim' for ctl.start from pid: $sf (unknown process)")
    val died = lines.indexOf("<6>init: Service 'zygote' (pid $zygote) received SIGKILL")
    val rejected = lines.indexOf("<3>init: Could not restart process 'zygote': Failed to fork: Try again")
    return started in 0 until compositor && compositor < boot && boot < died && died < rejected &&
        lines.count { it.startsWith("<6>init: Service 'zygote' (pid ") } == 1
}

/** Both services terminated and init rejected both restarts in this one-shot mode. */
internal fun graphicsBudgetExhausted(kernel: String): Boolean {
    val lines = kernel.lines()
    val sf = singleServicePid(lines, "surfaceflinger", allowExit = true) ?: return false
    val zygote = singleServicePid(lines, "zygote", allowExit = true) ?: return false
    val start = lines.indexOf("<6>init: ... started service 'surfaceflinger' has pid $sf")
    val exit = lines.indexOf("<6>init: Service 'surfaceflinger' (pid $sf) exited with status 1")
    val killed = lines.indexOf("<6>init: Service 'zygote' (pid $zygote) received SIGKILL")
    val zygoteStart = lines.indexOf("<6>init: ... started service 'zygote' has pid $zygote")
    if (zygoteStart !in 0 until start) return false
    val refused = mutableListOf("surfaceflinger", "zygote")
    if (exit < 0) {
        // A failed graphics HAL can cause init to kill SF and then Zygote.
        // Require exactly one cause and a refused restart for each process.
        val stopped = lines.indexOf("<6>init: Service 'surfaceflinger' (pid $sf) received SIGKILL")
        if (stopped <= start || killed <= stopped) return false
        val cause = listOf("vendor.graphics.allocator", "vendor.hwcomposer-3").singleOrNull { service ->
            val pid = singleServicePid(lines, service, allowExit = true) ?: return@singleOrNull false
            if (pid == sf || pid == zygote) return@singleOrNull false
            val launched = lines.indexOf("<6>init: ... started service '$service' has pid $pid")
            val failed = lines.indexOf("<6>init: Service '$service' (pid $pid) exited with status 1")
            launched in (zygoteStart + 1) until start && failed in (start + 1) until stopped
        } ?: return false
        refused += cause
    } else if (exit <= start || killed <= exit) return false
    return refused.all {
        lines.lastIndexOf("<3>init: Could not restart process '$it': Failed to fork: Try again") > killed
    }
}

/** A started PID, an exec, service registration and a first frame are separate milestones. */
internal fun surfaceFlingerEvidence(trace: String, kernel: String): String? {
    val events = trace.lineSequence().filter { it.startsWith("OPENAVM_") }.toList()
    if (TRUNCATED_EVIDENCE in events) return null
    val init = apexInitPid(events) ?: return null
    val lines = kernel.lines()
    val pid = singleServicePid(lines, "surfaceflinger", allowExit = true) ?: return null
    if (pid == init) return null
    val start = lines.indexOf("<6>init: ... started service 'surfaceflinger' has pid $pid")
    val initPrefix = "<6>init: Service 'surfaceflinger' (pid $pid) "
    val terminal = lines.drop(start + 1).filter { it.startsWith(initPrefix) }
        .map { it.removePrefix(initPrefix) }
        .singleOrNull { it.startsWith("received ") || it.startsWith("exited with status ") }
    val exec = "OPENAVM_EXEC pid=$pid context=u:r:surfaceflinger:s0 secure=1"
    val index = events.indexOf(exec)
    val executed = index > events.indexOfFirst { it.startsWith("OPENAVM_POLICY ") } &&
        events.count { it.startsWith("OPENAVM_EXEC pid=$pid ") } == 1
    return buildString {
        append("init 已派生 SurfaceFlinger（PID $pid）")
        if (executed) {
            append("，已执行原版程序")
            appendFlingerServices(events, trace, kernel, lines, pid, init)
            val prefix = "OPENAVM_FLINGER pid=$pid "
            val running = events.drop(index + 1).takeWhile { !it.startsWith(prefix + "exit_group=") }
            if (listOf("libEGL_angle.so", "libGLESv1_CM_angle.so", "libGLESv2_angle.so")
                    .all { library -> running.count { it == prefix + "opened=" + library } == 1 }
            ) append("，已打开三项 ANGLE 图形库")
            if (prefix + "opened=libvulkan.so" in running) append("，已打开 Vulkan 加载器")
            if (running.count { it == prefix + "opened=vulkan.pastel.so" } == 1) {
                append("，已打开 SwiftShader 驱动文件")
            }
            if (running.count { it == prefix + "opened=mapper.minigbm.so" } == 1) {
                append("，已打开 Mapper 5 驱动文件")
            }
            val error = Regex("""${prefix}priority=[567] event=([a-z_]+)""")
            val errors = running.mapNotNull { error.matchEntire(it)?.groupValues?.get(1) }.toSet()
            val messages = listOfNotNull(
                "获取硬件合成服务失败".takeIf { "composer_unavailable" in errors },
                "EGL 初始化失败".takeIf { "egl_init_failed" in errors },
                "找不到合适的 EGLConfig".takeIf { "egl_config_missing" in errors },
                "找不到 OpenGL ES 实现".takeIf { "gles_unavailable" in errors },
                "ANGLE 加载失败".takeIf { "angle_load_failed" in errors },
                "Mapper 加载失败".takeIf { "mapper_load_failed" in errors },
                "缺少 Gralloc Mapper".takeIf { "mapper_missing" in errors },
                "Gralloc Mapper 需要进程内加载".takeIf { "mapper_not_passthrough" in errors },
                "Allocator 加载失败".takeIf { "allocator_load_failed" in errors },
                "输出缓冲区缺少 GPU 写入标志".takeIf { "output_buffer_not_gpu_writable" in errors },
            )
            if (messages.isNotEmpty()) append("，日志报告 " + messages.joinToString("、"))
            if (prefix + "signal=6 code=-1" in running) {
                append("，捕获 SIGABRT")
            }
        } else {
            append("，未确认执行")
        }
        val status = terminal?.substringAfter("exited with status ", "")?.substringBefore(' ')
            ?.toIntOrNull()?.takeIf { it in 0..255 }
        val signal = terminal?.substringAfter("received ", "")?.takeIf {
            it in setOf("SIGKILL", "SIGABRT", "SIGTERM", "SIGSEGV", "SIGILL", "SIGBUS", "SIGSYS")
        }
        if (status != null) append("，进程已退出（退出码 $status）")
        if (signal != null) append("，进程已结束（$signal）")
        append("，未验证首帧")
    }
}

private fun StringBuilder.appendFlingerServices(
    events: List<String>, trace: String, kernel: String, lines: List<String>, pid: String, init: String,
) {
    val manager = managerPollPid(GuestTask.START_INIT, trace, kernel) ?: return
    if (manager == init || manager != singleServicePid(lines, "servicemanager")) return
    val client = "OPENAVM_IPC pid=$pid role=9 step="
    val sm = "OPENAVM_IPC pid=$manager role=1 step="
    val mapped = events.clientMap(manager, pid, 9, "surfaceflinger")
    if (mapped < 0 || events.count { it.endsWith(" step=connected result=$pid") } != 1) return
    val stopped = events.indexOfFirst {
        " step=flinger_disconnect " in it || it.startsWith("OPENAVM_FLINGER pid=$pid exit_group=")
    }.let { if (it == -1) events.size else it }
    if (stopped <= mapped) return
    append("，已连接 Guest Binder 并映射接收区")
    val allowed = sm + "allow_flinger_add result=0"
    for ((step, name) in listOf("flinger_add" to "SurfaceFlingerAIDL", "flinger_legacy_add" to "SurfaceFlinger")) {
        val reply = events.singleOrNull { " step=${step}_reply " in it } ?: continue
        if (reply != client + "${step}_reply method=5 result=0") continue
        val at = events.indexOf(reply)
        if (at in (mapped + 1) until stopped && allowed in events.subList(mapped + 1, at)) {
            append("，$name 注册成功")
            if (step == "flinger_add") {
                appendDisplayEvents(events.subList(0, stopped), lines, init, manager, at)
            }
        }
    }
}

/** Use the same checked Zygote child as the boot summary. A successful
 * addService or createDisplayEventConnection is not a working event channel. */
private fun StringBuilder.appendDisplayEvents(
    events: List<String>, kernel: List<String>, init: String, manager: String, published: Int,
) {
    val parent = singleServicePid(kernel, "zygote", allowExit = true) ?: return
    val exec = events.singleOrNull { it.startsWith("OPENAVM_EXEC pid=$parent ") } ?: return
    if (parent == init || exec != "OPENAVM_EXEC pid=$parent context=u:r:zygote:s0 secure=1" ||
        events.indexOf(exec) <= events.indexOfFirst { it.startsWith("OPENAVM_POLICY ") }
    ) return
    val server = verifiedServerStages(events, kernel, init, parent, exec) ?: return
    val child = server.first().groupValues[1]
    if (!serverDumperRegistered(events, manager, child, parent)) return
    val client = "OPENAVM_IPC pid=$child role=7 step="
    val power = client + "power_add_reply method=5 result=0"
    val live = events.takeWhile {
        " step=system_server_disconnect " !in it && !it.startsWith("OPENAVM_ZYGOTE pid=$parent exit_group=") &&
            it != "OPENAVM_SERVER pid=$child parent=$parent event=exit"
    }
    val powerAt = live.indexOf(power)
    if (powerAt <= live.indexOf(client + "server_dumper_add_reply method=5 result=0") ||
        live.count { it == power } != 1
    ) return
    val replies = live.drop(maxOf(published, powerAt) + 1).filter {
        it.startsWith("OPENAVM_IPC ") && (" step=display_" in it || " step=physical_display" in it ||
            " step=desired_mode_specs_" in it || " step=mode_token_returned " in it ||
            " step=flinger_find_" in it || " step=flinger_handle " in it)
    }
    val lookup = listOf(
        client + "flinger_find_reply method=2 result=0",
        client + "flinger_handle result=0",
    )
    if (replies.take(lookup.size) != lookup) return
    // DisplayManager publishes from the main thread, while its display
    // thread creates the listener. Either reply may arrive first.
    val registration = client + "display_add_reply method=5 result=0"
    val remaining = replies.drop(lookup.size)
    if (remaining.count { it == registration } != 1) return
    append("，system_server 已注册 display")
    val connection = listOf(
        client + "display_connection_reply method=2 result=0",
        client + "display_connection_handle result=0",
    )
    val afterDisplay = remaining.filterNot { it == registration }
    if (afterDisplay.take(connection.size) != connection) {
        if (afterDisplay.firstOrNull() == client + "display_connection_failed method=2 result=-5") {
            append("，显示事件连接事务失败")
        }
        return
    }
    append("，已取得显示事件连接句柄")
    val channel = brokerPair(manager, "display_fd") + listOf(
        client + "display_channel_reply method=1 result=0",
        client + "display_channel_pair result=0",
    )
    val afterConnection = afterDisplay.drop(connection.size)
    if (afterConnection.take(channel.size) == channel) {
        append("，已接收显示事件通道的两个描述符，未验证 VSync")
        val query = afterConnection.drop(channel.size)
        if (query.firstOrNull() == client + "physical_displays_reply method=6 result=0") {
            when (query.getOrNull(1)) {
                client + "physical_display_count result=0" -> append("，Guest 未枚举到显示器")
                client + "physical_display_count result=1" -> {
                    append("，Guest 枚举到一个显示器")
                    val info = listOf(
                        client + "display_token_reply method=7 result=0",
                        client + "display_token_handle result=0",
                        client + "display_static_info_reply method=12 result=0",
                        client + "display_dynamic_info_reply method=13 result=0",
                    )
                    if (query.drop(2).take(info.size) == info) {
                        append("，已取得显示令牌和静态、动态信息回执")
                        when (query.getOrNull(2 + info.size)) {
                            client + "desired_mode_specs_failed method=50 result=-5" ->
                                append("，显示模式查询事务失败")
                            client + "desired_mode_specs_reply method=50 result=0" -> {
                                if (query.getOrNull(3 + info.size) == client + "mode_token_returned result=0") {
                                    append("，显示模式查询返回成功")
                                    val brightness = query.drop(4 + info.size)
                                    if (brightness.firstOrNull() == client + "display_brightness_support_reply method=54 result=0") {
                                        when (brightness.getOrNull(1)) {
                                            client + "display_brightness_supported result=0" ->
                                                append("，Guest 合成器报告不支持亮度控制")
                                            client + "display_brightness_supported result=1" ->
                                                append("，Guest 合成器报告支持亮度控制")
                                        }
                                    } else if (brightness.firstOrNull() == client + "display_brightness_support_failed method=54 result=-5") {
                                        append("，亮度能力查询事务失败")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    } else if (client + "display_channel_failed method=1 result=-5" in afterConnection) {
        append("，显示事件通道事务失败")
    }
}

/** Bind the remaining four replies and the array length to this child's
 * lookup of the real apexd daemon. The count does not verify its payload. */
private fun serverBootstrapReplies(
    events: List<String>, kernel: List<String>, init: String, manager: String, child: String, parent: String,
): Boolean {
    val daemon = singleServicePid(kernel, "apexd") ?: return false
    if (daemon in setOf(init, manager, child, parent) || apexChildLoops(events, daemon, "daemon") == null) return false

    val sm = "OPENAVM_IPC pid=$manager role=1 step="
    val apex = "OPENAVM_IPC pid=$daemon role=2 step="
    val client = "OPENAVM_IPC pid=$child role=7 step="
    val endpoint = events.filter {
        it.startsWith("OPENAVM_EXEC pid=$daemon ") || it.endsWith(" step=connected result=$daemon") ||
            it.startsWith(apex + "connect ") || it.startsWith(apex + "map ") ||
            " step=allow_apex_add " in it || it.startsWith(apex + "apex_reply method=5 ") ||
            it == "OPENAVM_SERVER pid=$child parent=$parent event=forked"
    }
    val registration = listOf(
        "OPENAVM_EXEC pid=$daemon context=u:r:apexd:s0 secure=1",
        sm + "connected result=$daemon", apex + "connect result=0", apex + "map result=0",
        sm + "allow_apex_add result=0", apex + "apex_reply method=5 result=0",
        "OPENAVM_SERVER pid=$child parent=$parent event=forked",
    )
    if (!endpoint.matchesConnectionSequence(registration)) return false

    val expected = listOf(
        client + "server_dumper_add_reply method=5 result=0",
        client + "protolog_add_reply method=5 result=0",
        client + "protolog_config_add_reply method=5 result=0",
        sm + "allow_server_find_apex result=0",
        client + "server_apex_find_reply method=2 result=0",
        client + "server_apex_handle result=0",
        apex + "server_apex_active_receive result=0",
        client + "server_apex_active_reply method=7 result=0",
        client + "server_apex_reported_count result=$FULL_APEX_COUNT",
        client + "compat_add_reply method=5 result=0",
        client + "native_compat_add_reply method=5 result=0",
    )
    val steps = expected.map { it.substringAfter(" step=").substringBefore(' ') }.toSet()
    val observed = events.filter {
        it.startsWith("OPENAVM_IPC ") && it.substringAfter(" step=").substringBefore(' ') in steps
    }
    if (observed != expected) return false
    // Teardown after the replies is normal. A broken channel cannot resume
    // this sequence even if the same PID is later re-used.
    return events.takeWhile { it != expected.last() }.none {
        " step=system_server_disconnect " in it || " step=apex_disconnect " in it ||
            it.startsWith(client + "server_failed_reply ") ||
            it == "OPENAVM_SERVER pid=$child parent=$parent event=exit" ||
            it.startsWith("OPENAVM_ZYGOTE pid=$parent exit_group=")
    }
}

/** These addService replies precede system readiness. Ignore later, unrelated
 * Binder traffic, but never stitch together a partial or replayed sequence. */
private fun amsRegistrationReplies(events: List<String>, child: String, parent: String): Boolean {
    val client = "OPENAVM_IPC pid=$child role=7 step="
    val server = "OPENAVM_SERVER pid=$child parent=$parent event="
    val anchor = client + "native_compat_add_reply method=5 result=0"
    val steps = listOf("batterystats_add_reply", "appops_add_reply", "dataloader_add_reply")
    val expected = listOf(server + "meminfo_open") + steps.map { client + it + " method=5 result=0" }
    val records = events.filter {
        it.startsWith("OPENAVM_SERVER ") && it.endsWith(" event=meminfo_open") ||
            it.startsWith("OPENAVM_IPC ") && it.substringAfter(" step=").substringBefore(' ') in steps
    }
    if (records != expected) return false
    val channel = events.asSequence().dropWhile { it != anchor }.drop(1).filter {
        it.startsWith(server) || it.startsWith("OPENAVM_IPC pid=$child ") ||
            it.startsWith("OPENAVM_ZYGOTE pid=$parent exit_group=") || " step=system_server_disconnect " in it
    }
    return channel.take(expected.size).toList() == expected
}

private enum class PowerEvidence { LOCKS_THEN_FAILURE, REGISTERED }

/** The pinned Guest acquires three locks before publishing power. A later
 * generic Binder failure cannot be attributed to addService without a reply. */
private fun powerRegistration(
    events: List<String>, kernel: List<String>, init: String, manager: String, child: String, parent: String,
): PowerEvidence? {
    val pid = singleServicePid(kernel, "system_suspend") ?: return null
    if (pid in setOf(init, manager, child, parent)) return null
    val provider = "OPENAVM_IPC pid=$pid role=8 step="
    val client = "OPENAVM_IPC pid=$child role=7 step="
    val anchor = client + "dataloader_add_reply method=5 result=0"
    val power = client + "power_add_reply method=5 result=0"
    val replies = events.filter { " step=power_add_reply " in it }
    val failure = client + "server_failed_reply result=-5"
    val result = when {
        replies.singleOrNull() == power -> PowerEvidence.REGISTERED
        replies.isEmpty() && events.count { it == failure } == 1 -> PowerEvidence.LOCKS_THEN_FAILURE
        else -> return null
    }
    val expected = buildList {
        add("OPENAVM_EXEC pid=$pid context=u:r:system_suspend:s0 secure=1")
        add("OPENAVM_IPC pid=$manager role=1 step=connected result=$pid")
        add(provider + "connect result=0")
        add(provider + "map result=0")
        for (service in listOf("suspend_ctl", "suspend_internal", "suspend")) {
            add(provider + service + "_add_reply method=5 result=0")
        }
        add("OPENAVM_SERVER pid=$child parent=$parent event=forked")
        add(anchor)
        add(client + "suspend_find_reply method=2 result=0")
        add(client + "suspend_handle result=0")
        repeat(3) {
            add(provider + "wakelock_acquire_receive result=0")
            add(client + "wakelock_acquire_reply method=1 result=0")
            add(client + "wakelock_handle result=0")
        }
    }
    if (events.indexOf(expected.first()) <= events.indexOfFirst { it.startsWith("OPENAVM_POLICY ") }) return null
    val from = events.indexOf(anchor)
    val until = events.indexOf(if (result == PowerEvidence.REGISTERED) power else failure)
    val observed = events.subList(0, until).filterIndexed { index, event ->
        event.startsWith("OPENAVM_EXEC pid=$pid ") || event.endsWith(" step=connected result=$pid") ||
            event.startsWith("OPENAVM_IPC pid=$pid ") || " role=8 step=" in event ||
            event.startsWith("OPENAVM_SERVER pid=$child parent=$parent event=forked") ||
            " step=suspend_disconnect " in event || " step=system_server_disconnect " in event ||
            event.startsWith("OPENAVM_ZYGOTE pid=$parent exit_group=") ||
            event == "OPENAVM_SERVER pid=$child parent=$parent event=exit" ||
            index >= from && event.startsWith("OPENAVM_IPC pid=$child ")
    }
    return result.takeIf { observed.matchesConnectionSequence(expected) }
}

// The Guest log groups messages by producer, so only compare order within
// each producer. init attributes the request to servicemanager, not its client.
private fun missingSurfaceFlinger(kernel: List<String>, manager: String, child: String, parent: String): Boolean {
    val caller = "<6>servicemanager: Caller(pid=$child,uid=1000,sid=u:r:system_server:s0) "
    val missing = caller + "Since 'SurfaceFlingerAIDL' could not be found trying to start it as a lazy AIDL service."
    val failed = caller + "Tried to start aidl service SurfaceFlingerAIDL as a lazy service, but was unable to."
    val attempts = kernel.filter { it.startsWith(caller) && "SurfaceFlingerAIDL" in it }
    if (attempts.isEmpty() || attempts.size % 2 != 0 || attempts.chunked(2).any {
            !it[0].startsWith(missing) || !it[1].startsWith(failed)
        }
    ) return false
    val rejection = "<3>init: Control message: Could not find 'aidl/SurfaceFlingerAIDL' " +
        "for ctl.interface_start from pid: $manager (unknown process)"
    val started = kernel.indexOf("<6>init: ... started service 'zygote' has pid $parent")
    return kernel.drop(started + 1).count { it == rejection } == attempts.size / 2
}

private fun StringBuilder.appendServerServices(
    trace: List<String>, kernel: List<String>, init: String, manager: String?, child: String, parent: String,
) {
    // A service inventory query may interleave with the startup sequence.
    // Ignore only its successful, object-free reply from this child.
    val events = trace.filterNot {
        it == "OPENAVM_IPC pid=$child role=7 step=server_debug_info_reply method=16 result=0"
    }
    if (manager == null || manager == init || !serverDumperRegistered(events, manager, child, parent)) return
    append("，已收到 system_server_dumper 注册成功回执")
    if (!serverBootstrapReplies(events, kernel, init, manager, child, parent)) return
    append("，首批 5 项服务注册成功，APEX 查询返回 ${FULL_APEX_COUNT} 项")
    if (!amsRegistrationReplies(events, child, parent)) return
    append("，AMS 已发布电池统计和应用操作服务，数据加载服务已注册")
    when (powerRegistration(events, kernel, init, manager, child, parent)) {
        null -> return
        PowerEvidence.LOCKS_THEN_FAILURE -> {
            append("，Guest 已获取唤醒锁，随后 Binder 调用失败，未确认电源服务注册")
            return
        }
        PowerEvidence.REGISTERED -> append("，Guest 已获取唤醒锁，电源服务已注册")
    }
    if (missingSurfaceFlinger(kernel, manager, child, parent)) append("，缺少 SurfaceFlingerAIDL，按需启动失败")
}

/** Only the child of this Zygote may advance the trace. A library open does not prove readiness. */
private fun verifiedServerStages(
    events: List<String>, kernel: List<String>, init: String, zygote: String, exec: String,
): List<MatchResult>? {
    val records = events.mapNotNull { serverRecord.matchEntire(it) }
    val fork = records.singleOrNull { it.groupValues[3] == "forked" } ?: return null
    val (child, parent) = fork.destructured
    if (parent != zygote || child == init || child == parent ||
        events.any { it.startsWith("OPENAVM_EXEC pid=$child ") } ||
        kernel.any { it.startsWith("<6>init: ... started service '") && it.endsWith(" has pid $child") }
    ) return null

    val prefix = "OPENAVM_ZYGOTE pid=$parent "
    val before = events.takeWhile { it != fork.value }.dropWhile { it != exec }
        .filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
    if (before.any { it.startsWith("exit_group=") || it.startsWith("java=zygote_fatal") }) return null
    val preload = before.indexOf(PRELOAD_END)
    val leader = before.indexOf("proc=leader_stat result=0")
    val directory = before.indexOf("proc=fd result=0")
    if (preload < 0 || leader <= preload || directory <= leader ||
        before.drop(directory + 1).none { zygoteDescriptors.matches(it) }
    ) return null

    return records.filter { it.groupValues[1] == child && it.groupValues[2] == parent }
        .takeIf { it.first().groupValues[3] == "forked" }
}

private fun systemServerEvidence(
    events: List<String>, kernel: List<String>, init: String, zygote: String, exec: String,
    manager: String?,
): String? {
    val records = verifiedServerStages(events, kernel, init, zygote, exec) ?: return null
    val (child, parent) = records.first().destructured
    val stages = records.map { it.groupValues[3] }
    return buildString {
        append("Zygote 已派生 system_server 子进程（PID $child）")
        if (stages.getOrNull(1) == "startup") {
            append("，已进入 system_server_startup 域")
            if (stages.getOrNull(2) == "domain") {
                append("，已切换至 system_server 域")
                if (stages.getOrNull(3) == "library") {
                    append("，已打开系统服务原生库")
                    appendServerServices(events, kernel, init, manager, child, parent)
                }
            }
        }
        if ("exit" in stages) append("，子进程已退出")
        append("，未确认服务就绪")
    }
}

/** A forked child, a successful exec and a resident runtime are distinct. */
internal fun zygoteExecution(trace: String, kernel: String): String? {
    if (!zygoteStartReached(kernel)) return null
    val events = trace.lineSequence().filter { it.startsWith("OPENAVM_") }.toList()
    if (TRUNCATED_EVIDENCE in events) return null
    val init = apexInitPid(events) ?: return null
    val lines = kernel.lines()
    val start = lines.singleOrNull { it.startsWith("<6>init: ... started service 'zygote' ") } ?: return null
    val pid = Regex("""<6>init: \.\.\. started service 'zygote' has pid ([1-9]\d{0,8})""")
        .matchEntire(start)?.groupValues?.get(1) ?: return null
    if (pid == init || lines.count { it.startsWith("<6>init: ... started service '") && it.endsWith(" has pid $pid") } != 1 ||
        !zygoteStartReached(kernel.substringBefore(start))
    ) return null
    val exec = events.singleOrNull { it.startsWith("OPENAVM_EXEC pid=$pid ") } ?: return null
    if (exec != "OPENAVM_EXEC pid=$pid context=u:r:zygote:s0 secure=1" ||
        events.indexOf(exec) <= events.indexOfFirst { it.startsWith("OPENAVM_POLICY ") }
    ) return null
    // A signal in the ART trace can be handled. Only init's own terminal
    // record for this PID establishes that a signal ended the process.
    val prefix = "<6>init: Service 'zygote' (pid $pid) "
    val terminal = lines.drop(lines.indexOf(start) + 1).filter { it.startsWith(prefix) }
        .map { it.removePrefix(prefix) }
        .singleOrNull { it.startsWith("received ") || it.startsWith("exited with status ") }
    val status = terminal?.substringAfter("exited with status ", "")?.substringBefore(' ')
        ?.toIntOrNull()?.takeIf { it in 0..255 }
    val signal = terminal?.substringAfter("received ", "")?.takeIf {
        it in setOf("SIGKILL", "SIGABRT", "SIGTERM", "SIGSEGV", "SIGILL", "SIGBUS", "SIGSYS")
    }
    val result = "已执行 Zygote 入口（PID $pid），" + when {
        signal != null -> "收到 $signal，进程已结束"
        status == 0 -> "退出码 0，进程已结束"
        status != null -> "退出码 $status"
        else -> "尚未确认运行时就绪"
    }
    val own = events.drop(events.indexOf(exec) + 1)
        .filter { it.startsWith("OPENAVM_ZYGOTE pid=$pid ") }
        .map { it.substringAfter("pid=$pid ") }
        .takeWhile { !it.startsWith("exit_group=") }
    val stages = buildList {
        val list = own.indexOf("opened=preloaded-classes")
        if (list >= 0) {
            add("已打开预加载类清单")
            val eventsAfterOpen = own.drop(list + 1)
            if ("java=preload_classes class_id=00000000" in eventsAfterOpen) {
                val classes = eventsAfterOpen.dropWhile { it != "java=preload_classes class_id=00000000" }
                when {
                    classes.any { it.matches(Regex("java=preload_error_link class_id=[0-9a-f]{8}")) } ->
                        add("类预加载时原生库链接失败")
                    classes.any { it.startsWith("java=preload_error") } -> add("类预加载出现异常")
                    "java=preload_classes_done class_id=00000000" in classes ->
                        add("Zygote 已报告类预加载结束")
                }
            }
        }
        if (own.any { it.startsWith("java=zygote_fatal") }) add("Zygote 报告 Java 致命异常")
        if (PRELOAD_END in own) add("Zygote 已报告预加载结束")
        if ("opened=framework-res.apk" in own) add("已打开框架资源")
        if (listOf("libEGL_angle.so", "libGLESv1_CM_angle.so", "libGLESv2_angle.so")
                .all { name -> "opened=$name" in own }
        ) add("已打开三项 ANGLE 图形库，未验证显示")
        val leader = own.indexOf("proc=leader_stat result=0")
        if (leader >= 0) add("已打开派生前的主线程状态文件")
        val directory = own.indexOf("proc=fd result=0")
        if (leader >= 0 && directory > leader && own.drop(directory + 1).any { zygoteDescriptors.matches(it) }
        ) add("已枚举 Guest 描述符和两个启动套接字")
        if (leader >= 0 && own.lastIndexOf("fork=blocked thread=main") > leader) {
            add("诊断限制已拦截 Zygote 派生请求")
        }
        val manager = if (events.any { " step=server_dumper_add_reply " in it }) {
            managerPollPid(GuestTask.START_INIT, trace, kernel)
        } else null
        systemServerEvidence(events, lines, init, pid, exec, manager)?.let { add(it) }
    }
    return (listOf(result) + stages).joinToString("\n")
}

internal data class BootSnapshot(val values: Map<String, String>) {
    private val done get() = values["odsign.verification.done"] in setOf("1", "true")
    private val success get() = values["odsign.verification.success"]
    val signingFailure: String? get() = if (success == "0" || success == "false") {
        "odsign 校验失败（odsign.verification.success=$success）"
    } else null

    fun summary(kernel: String): List<String> = buildList {
        if (done && signingFailure == null) {
            add(if (success == "1" || success == "true") "odsign 报告校验通过" else "odsign 校验已结束，结果未确认")
        }
        val ready = values["apexd.status"] == "ready"
        val action = zygoteStartReached(kernel)
        if (ready) add("APEX 服务报告就绪（apexd.status=ready）")
        if (action) add("init 已处理 zygote-start 动作")
        if (action || ready) {
            add(if (values["init.svc.zygote"] == "running") {
                "Zygote 属性为 running，尚未核实进程"
            } else "尚未确认 Zygote 运行")
        }
        add("Guest 属性快照 · " + bootProperties.entries.joinToString(" · ") { (key, label) ->
            "$label ${values[key] ?: "读取失败"}"
        })
    }
}

/** 仅记录 init 留下的属性快照。必须早于单独启动的 servicemanager，不能据此判断服务仍存活。 */
internal suspend fun readBootProperties(context: Context, root: File, runId: String): BootSnapshot =
    withContext(Dispatchers.IO) {
        check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val directory = validateGuestRoot(context.noBackupFilesDir, root)
        require(directory.name == "openavm-b-$runId")
        val runner = context.applicationInfo.runnerPrefix() + "libopenavm_runner.so"
        val trace = StringBuilder("run=$runId phase=after_init_before_service_manager\n")
        val readings = bootProperties.keys.associateWith { key ->
            val command = ProcessBuilder(listOf("/system/bin/linker64", runner) + bootPropertyArguments(directory, key))
                .directory(directory)
            command.environment().clear()
            command.environment()["TMPDIR"] = directory.path
            currentCoroutineContext().ensureActive()
            val process = try {
                command.start()
            } catch (error: IOException) {
                trace.appendLine("$key start_failed=${error.javaClass.simpleName} ${error.message?.take(256)}")
                return@associateWith "读取失败"
            }
            val result = collectGuestOutput(process, 3_000L)
            val reading = bootPropertyReading(result)
            trace.appendLine("$key=$reading exit=${result.exitCode} timeout=${result.timedOut}")
            if (result.stderr.isNotBlank()) {
                trace.appendLine("  stderr=${result.stderr.takeLast(512).replace('\n', ' ')}")
            }
            reading
        }
        File(context.cacheDir, "guest-BOOT_PROPERTIES.log").writeText(trace.toString())
        BootSnapshot(readings)
    }
