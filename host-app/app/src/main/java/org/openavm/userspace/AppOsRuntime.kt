// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.os.PowerManager
import android.os.StatFs
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.openavm.BuildConfig
import org.openavm.R
import org.openavm.storage.currentPreparedRom

/** Only the experimental debug build extracts signed, package-managed executables. */
internal fun ApplicationInfo.runnerPrefix(): String =
    if (BuildConfig.APPOS_RUNTIME) "$nativeLibraryDir/" else "$sourceDir!/lib/arm64-v8a/"

/** Slots never share a writable layer, even for identical system bytes. */
internal sealed class AppOsSource(val guest: String, val image: String) {
    data object Gsi : AppOsSource("no_backup/appos-guest", "files/images/system-gsi.img")
    data class Ota(val id: String, val framework: Boolean = false) : AppOsSource(
        guestRoot(framework), "${imageRoot(framework)}/system.img",
    ) {
        companion object {
            fun guestRoot(framework: Boolean) =
                if (framework) "no_backup/appos-framework" else "no_backup/appos-ota"
            fun imageRoot(framework: Boolean) =
                if (framework) "no_backup/ota-framework/ready" else "no_backup/ota-images/ready"
        }
    }

    val isFramework get() = this is Ota && framework
    val build get() = if (isFramework) "CP2A.260605.016" else "DP11.261030.003"
    val apexCount get() = if (isFramework) 39 else 44
}

internal object AppOsRuntime {
    // The preview request, input channel and diagnostic log are process-wide.
    private val active = Mutex()

    internal inline fun <T> exclusiveSession(block: () -> T): T {
        check(active.tryLock()) { "已有虚拟机正在运行或停止中" }
        return try {
            block()
        } finally {
            active.unlock()
        }
    }
    private const val BOOTSTRAP = "/system/bin/bootstrap/linker64"

    private fun BootStage.labelRes(): Int = when (this) {
        BootStage.PREPARING -> R.string.boot_stage_preparing
        BootStage.APEX -> R.string.boot_stage_apex
        BootStage.ZYGOTE -> R.string.boot_stage_zygote
        BootStage.SYSTEM_SERVICES -> R.string.boot_stage_system_services
        BootStage.FIRST_FRAME -> R.string.boot_stage_first_frame
        BootStage.BOOT_COMPLETED -> R.string.boot_stage_boot_completed
        BootStage.POST_BOOT_FRAME -> R.string.boot_stage_post_boot_frame
        BootStage.APP_INSTALLED -> R.string.boot_stage_app_installed
        BootStage.APP_OPENED -> R.string.boot_stage_app_opened
    }

    private fun EndReason.labelRes(): Int = when (this) {
        EndReason.USER -> R.string.boot_end_user
        EndReason.THERMAL -> R.string.boot_end_thermal
        EndReason.RECLAIMED -> R.string.boot_end_reclaimed
        EndReason.DISCONNECTED -> R.string.boot_end_disconnected
        EndReason.NO_DISPLAY -> R.string.boot_end_no_display
        EndReason.FALLBACK_LIMIT -> R.string.boot_end_fallback_limit
        EndReason.CANCELLED -> R.string.boot_end_cancelled
        EndReason.TIMEOUT -> R.string.boot_end_timeout
        EndReason.SIGNAL_TERM -> R.string.boot_end_signal_term
        EndReason.SIGNAL_KILL -> R.string.boot_end_signal_kill
        EndReason.CRASH -> R.string.boot_end_crash
        EndReason.PROCESS_EXIT -> R.string.boot_end_process_exit
    }

    private fun GuestOutput.clean() = !timedOut && !pipeIncomplete && exitCode == 0

    fun checkedLoader(output: GuestOutput): Boolean {
        if (!output.clean()) return false
        val lines = output.output.trimEnd().lines()
        if (lines.size != 2) return false
        return try {
            fun checkLine(i: Int, id: String, name: String): JSONObject {
                val record = JSONObject(lines[i])
                require(record.getString("check") == id && record.getString("case") == name &&
                    record.getString("result") == "pass")
                return record.getJSONObject("detail")
            }
            val boot = checkLine(0, "M1-01", "boot")
            val probe = checkLine(1, "M5-12", "selfcheck")
            listOf("argv0_ok", "entry_ok", "phdr_ok", "argc").all { boot.optInt(it) == 1 } &&
                boot.optInt("at_pagesz") == 4096 && probe.optInt("at_pagesz") == 4096 &&
                probe.optInt("trapped") == 1 && probe.optInt("errno") == 38 &&
                probe.optInt("stub") == 1 && probe.optLong("image") == 0x5a00000000L
        } catch (_: org.json.JSONException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    fun checkedStore(output: GuestOutput, source: AppOsSource = AppOsSource.Gsi): Boolean {
        val prefix = "OPENAVM_APPOS_STORE_V1 build=${source.build} apex=${source.apexCount} created="
        return output.clean() && output.output.trimEnd() in setOf(prefix + "0", prefix + "1")
    }

    fun checkedLinker(output: GuestOutput): Boolean = output.clean() &&
        output.output.lineSequence().firstOrNull() == "Usage: $BOOTSTRAP [--list] PROGRAM [ARGS-FOR-PROGRAM...]" &&
        "PT_INTERP" in output.output

    // Each bootstrap linker reports a vdso and its complete DT_NEEDED closure.
    // Check the paths it selected without retaining its addresses.
    private val initLibraries = setOf(
        "base", "bootloader_message", "cutils", "ext4_utils", "fs_mgr", "gsi", "log", "logwrap", "lp",
        "processgroup", "processgroup_setup", "selinux", "unwindstack", "utils", "vendorsupport", "c++",
        "c", "m", "dl", "z", "ext2_uuid", "crypto", "crypto_utils", "sparse", "jsoncpp", "lzma",
    ).map { "lib$it.so" }.toSet()

    private val frameworkInitLibraries = initLibraries - "libbootloader_message.so" + setOf(
        "libPlatformProperties.so", "lib_cust_mount_helper.so", "lib_opcust_mount_helper.so",
        "libssl.so", "soc_flags_lib_cc.so", "libfec.so", "libfec_rs.so", "libpcre2.so",
        "libpackagelistparser.so", "libvndksupport.so", "libaconfig_storage_read_api_cc.so", "libdl_android.so",
    )

    fun checkedInitLibraries(output: GuestOutput, source: AppOsSource = AppOsSource.Gsi): Boolean {
        if (!output.clean()) return false
        val expected = if (source.isFramework) frameworkInitLibraries else initLibraries
        val lines = output.output.trim().lines()
        if (lines.size != 1 + expected.size || !lines.first().startsWith("linux-vdso.so.1 => [vdso] ")) return false
        val matched = mutableSetOf<String>()
        for (line in lines.drop(1)) {
            val name = line.trim().substringBefore(" => ")
            val path = line.substringAfter(" => ").substringBefore(" (")
            val dir = if (name in setOf("libc.so", "libm.so", "libdl.so", "libdl_android.so"))
                "/system/lib64/bootstrap" else "/system/lib64"
            if (name !in expected || !matched.add(name) || path != "$dir/$name") return false
        }
        return true
    }

    internal enum class BootStep(val message: String) {
        NO_REPORT("未确认 init 加载策略"),
        REJECTED("Guest 策略加载失败"),
        POLICY("原生内核已验证 Guest 策略，尚未确认 init 第二阶段"),
        SECOND_STAGE("已验证 Guest 策略并进入 init 第二阶段"),
        BOOTSTRAP("已加载 Guest 策略并激活 4 个引导 APEX"),
        POST_DATA("已加载 Guest 策略、激活 4 个引导 APEX，进入 post-fs-data"),
        APEX_ACTIVATED("apexd 已激活全部 APEX"),
        APEX_CONFIGURED("已激活 APEX，perform_apex_config 成功"),
        ART_BOOT("已激活 APEX，art_boot 正常退出"),
        BPF_FAILED("已激活 APEX，art_boot 正常退出。bpfloader 启动失败"),
        BPF_JIT_FAILED("已激活 APEX，art_boot 正常退出。bpfloader 报告 eBPF JIT 失败"),
        BPF_HANDOFF_FAILED("已激活 APEX，art_boot 正常退出。网络 BPF 加载完成，后续加载失败"),
        BPF_EXITED("已激活 APEX，art_boot 和 bpfloader 均正常退出"),
        NETD_ABORTED("已激活 APEX，bpfloader 正常退出。网络初始化进程 netd1shot 异常中止"),
        NETD_RESTARTS("已激活 APEX。网络服务 netd 反复退出（状态 4），Zygote 随后被终止"),
        ZYGOTE_ABORTED("已激活 APEX。Zygote 异常中止（SIGABRT）"),
        ALLOCATOR_FAILED("已激活 APEX。图形缓冲区分配服务退出（状态 1）"),
        SERVER_WAITING_FOR_GRAPHICS("已激活 APEX。system_server 已运行并等待 SurfaceFlinger，图形缓冲区分配服务退出（状态 1）"),
        SURFACEFLINGER_ABORTED("已激活 APEX。SurfaceFlinger 异常中止（SIGABRT）"),
        SERVER_HAL_QUERY("已激活 APEX，system_server 已查询硬件服务"),
        SERVER_RESTARTS("已激活 APEX。开机动画进程已启动。多轮 system_server 查询硬件服务后，Zygote 均被终止"),
        ZYGOTE_AND_ALLOCATOR_FAILED("已激活 APEX。Zygote 异常中止（SIGABRT），图形缓冲区分配服务退出（状态 1）"),
        ZYGOTE_STARTED("已激活 APEX，init 已启动 Zygote 进程，尚未确认就绪"),
    }

    private const val RECEIPT = "appos-kernel: selinux: verified v33 MLS bytes=889797 allow=1 deny=1"
    private const val FRAMEWORK_RECEIPT = "appos-kernel: selinux: verified v33 MLS bytes=1173233 allow=1 deny=1"
    private const val STAMP = """\[[ ]*[0-9]{1,7}\.[0-9]{6}] """
    private val loading = Regex(STAMP + "init: Loading SELinux policy")
    private val second = Regex(STAMP + "init: init second stage started!")
    private val bootstrap = Regex(STAMP + """apexd-bootstrap: Activated 4 packages\. duration=[0-9]+ms""")
    private val exited = Regex(STAMP +
        """init: Service 'apexd-bootstrap' \(pid [0-9]+\) exited with status 0 waiting took [0-9.]+ seconds""")
    private val postData = Regex(STAMP + """init: processing action \(post-fs-data\) from \(/system/etc/init/hw/init\.rc:[0-9]+\)""")
    private val activated = Regex(STAMP + """apexd: Activated (44|39) packages\. duration=[0-9]+ms""")
    private val configured = Regex(STAMP + """init: Command 'perform_apex_config' action=post-fs-data """ +
        """\(/system/etc/init/hw/init\.rc:[0-9]+\) took [0-9]+ms and succeeded""")
    private const val DURATION = """ waiting took [0-9]+\.[0-9]+ seconds"""
    private val mainline = Regex(STAMP +
        """init: Service 'mainline_aconfigd_init' \(pid [1-9][0-9]*\) exited with status 0""" + DURATION)
    private val handoff = Regex(STAMP + """NetBpfLoad: done, transferring control to uprobestatsbpfload\.""")
    private val artExited = Regex(STAMP + """init: Service 'art_boot' \(pid [1-9][0-9]*\) exited with status 0""" + DURATION)
    private val bpfStart = Regex(STAMP + """init: \.\.\. started service 'bpfloader' has pid ([1-9][0-9]*)""")
    private val bpfExit = Regex(STAMP + """init: Service 'bpfloader' \(pid ([1-9][0-9]*)\) """ +
        """(exited with status [0-9]{1,3}|received SIG[A-Z]+)""" + DURATION)
    private val jitFailure = Regex(STAMP + """NetBpfLoad: Kernel eBPF JIT failure for /sys/fs/bpf/[a-zA-Z0-9_/.-]{1,128}""")
    private val netdStart = Regex(STAMP + """init: \.\.\. started service 'netd1shot' has pid ([1-9][0-9]*)""")
    private val netdAbort = Regex(STAMP + """init: Service 'netd1shot' \(pid ([1-9][0-9]*)\) received SIGABRT""" + DURATION)
    private val daemonStart = Regex(STAMP + """init: \.\.\. started service 'netd' has pid ([1-9][0-9]*)""")
    private val daemonFailed = Regex(STAMP + """init: Service 'netd' \(pid ([1-9][0-9]*)\) exited with status 4""")
    private val zygoteStart = Regex(STAMP + """init: \.\.\. started service 'zygote' has pid ([1-9][0-9]*)""")
    private val allocatorStart = Regex(STAMP + """init: \.\.\. started service 'vendor\.graphics\.allocator' has pid ([1-9][0-9]*)""")
    private const val SERVICE_EXIT = """ \(pid ([1-9][0-9]*)\) (exited with status [0-9]{1,3}|received SIG[A-Z]+)"""
    private val zygoteExit = Regex(STAMP + "init: Service 'zygote'" + SERVICE_EXIT)
    private val allocatorExit = Regex(STAMP + """init: Service 'vendor\.graphics\.allocator'""" + SERVICE_EXIT)
    private val surfaceStart = Regex(STAMP + """init: \.\.\. started service 'surfaceflinger' has pid ([1-9][0-9]*)""")
    private val surfaceExit = Regex(STAMP + "init: Service 'surfaceflinger'" + SERVICE_EXIT)
    private val animationStart = Regex(STAMP + """init: \.\.\. started service 'bootanim' has pid ([1-9][0-9]*)""")
    private const val SERVER_CALLER = STAMP + """servicemanager: Caller\(pid=([1-9][0-9]*),uid=1000,sid=u:r:system_server:s0\) """
    private const val HAL = """android\.hardware\.(?:sensors\.ISensors|health\.IHealth)/default"""
    private val serverQuery = Regex(SERVER_CALLER +
        """(?:Found $HAL in device VINTF manifest\.|Could not find $HAL in the VINTF manifest\. No alternative instances declared in VINTF\.)""")
    private val serverWaiting = Regex(SERVER_CALLER +
        """Since 'SurfaceFlingerAIDL' could not be found trying to start it as a lazy AIDL service\. """ +
        """\(if it's not configured to be a lazy service, it may be stuck starting or still starting\)\.""")
    private val completedAction = Regex(STAMP +
        """init: processing action \(sys\.boot_completed=1\) from \(/system/etc/init/hw/init\.rc:[0-9]+\)""")
    private val displayRecord = Regex(
        """appos-kernel: (?:touch channel attached|touch report queued|Guest DRM render handle released|""" +
            """Guest Goldfish 17096306 graphics verified(?: vulkan=(?:true(?: asg=(?:true|false))?|false(?: asg=false)?)""" +
            """(?: mesa=(?:true|false)(?: gralloc_pair=(?:true|false))?)?)?|""" +
            """desktop graphics attach failed|""" +
            """goldfish_sync Vulkan SIGNAL received|""" +
            """Goldfish Vulkan (?:cache absent|verification failed \([0-9]{1,4}\)), using GLES|""" +
            """Guest (?:power|wake|navigation) key queued|""" +
            """display import failed status=-?[0-9]{1,5}|""" +
            """stream (?:ready|cap=display|cap fps=(?:10|20|30|60|90|120|144|165)|opened|first frame|refused writer|(?:unavailable|failed) errno=[0-9]{1,4}|closed frames=[0-9]{1,6})|""" +
            """install (?:verified|command success=(?:true|false)|refused writer|unavailable errno=[0-9]{1,4})|""" +
            """preview (?:refused unexpected writer|unavailable errno=[0-9]{1,4}|""" +
            """([0-9a-f]{32}) (?:requested|expired(?: on open)?|failed lock|failed errno=[0-9]{1,4}|""" +
            """incomplete or unsupported frame|width=[0-9]{1,4} height=[0-9]{1,4} format=[12] color=[0-9]{1,10} """ +
            """bytes=[0-9]{1,9} sha256=[a-f0-9]{64})))"""
    )
    private val drmFailure = Regex(
        """appos-kernel: Guest DRM failure op=(?:create|import|export|map) errno=[1-9][0-9]{0,3} """ +
            """used=[0-9]{1,9} bytes=[0-9]{1,8}"""
    )
    private val serviceLabels = mapOf(
        "openavm-preview" to "preview", // standalone screencap when no stream is available
        "vendor.openavm-preview" to "preview",
        "vendor.openavm-fallback" to "fallback",
        "openavm-install" to "install",
        "openavm-trim" to "trim",
        "vendor.graphics.allocator" to "allocator",
        "vendor.hwcomposer-3" to "composer",
        "surfaceflinger" to "surfaceflinger",
        "bootanim" to "bootanim",
    )
    private val serviceName = serviceLabels.keys.joinToString("|", "(?:", ")") { Regex.escape(it) }
    private val serviceRecord = Regex(STAMP +
        """init: (?:\.\.\. started service '$serviceName' has pid [1-9][0-9]*|""" +
        """Service '$serviceName' \(pid [1-9][0-9]*\) (?:exited with status [0-9]{1,3}|received SIG[A-Z]+)""" +
        """(?: waiting took [0-9.]+ seconds| oneshot service took [0-9.]+ seconds in background)?)""")

    private val networkRecord = Regex(
        """appos-kernel: openavm-(?:dns: ndk-(?:answer|failure)|ethernet: (?:configured|config-error=[1-9][0-9]{0,2}|address-added|address-removed|source-selected|regional-overlay))""",
    )

    // Preserve one fixed reason per category even if DNS has used its own quota.
    private val outboundRecord = Regex(
        """appos-kernel: openavm-outbound: (?:ipv4-nonpublic|tcp-nonweb|udp-nondns|ipv6-native|""" +
            """permission|dial-refused|dial-timeout|dial-unreachable|dial-other)""",
    )

    internal fun displayEvents(log: String, id: String): List<String> {
        val nonce = id.replace("-", "")
        val events = log.lineSequence().mapNotNull { line ->
            if (completedAction.matches(line)) return@mapNotNull "init action sys.boot_completed=1"
            if (serviceRecord.matches(line)) {
                val name = line.substringAfter("'").substringBefore("'")
                val label = serviceLabels[name] ?: return@mapNotNull null
                return@mapNotNull "$label service " + line.substringAfter("'$name' ")
            }
            val match = displayRecord.matchEntire(line) ?: return@mapNotNull null
            val claimed = match.groupValues[1]
            if (claimed.isNotEmpty() && claimed != nonce) return@mapNotNull null
            line.removePrefix("appos-kernel: ").replace("preview $nonce ", "preview ")
        }.take(20).toList()
        // A long foreground session can exhaust the navigation receipts before a draw fails.
        val failures = log.lineSequence().filter(drmFailure::matches).take(12)
        val network = log.lineSequence().filter(networkRecord::matches).distinct().take(7)
        val outbound = log.lineSequence().filter(outboundRecord::matches).distinct()
        return events + (failures + network + outbound).map { it.removePrefix("appos-kernel: ") }
    }

    // Preserve only fixed milestones from discarded portions of a long Guest boot log.
    internal val bootRecord = Regex(
        listOf(loading, second, bootstrap, exited, postData, activated, configured, artExited,
            mainline, bpfStart, bpfExit, jitFailure, handoff, netdStart, netdAbort,
            daemonStart, daemonFailed, zygoteStart, zygoteExit, allocatorStart, allocatorExit, serverWaiting,
            surfaceStart, surfaceExit, animationStart, serverQuery, displayRecord, serviceRecord, completedAction,
            drmFailure, networkRecord, outboundRecord)
            .joinToString("|", "^(?:$RECEIPT|$FRAMEWORK_RECEIPT|", ")$") { it.pattern },
        RegexOption.MULTILINE,
    )

    internal fun bootStep(log: String, source: AppOsSource = AppOsSource.Gsi): BootStep {
        val lines = log.lines()
        if (TRUNCATED_EVIDENCE in lines) return BootStep.NO_REPORT
        if (lines.any { it.startsWith("appos-kernel: selinux: policy validation failed") ||
                it.startsWith("appos-kernel: selinux: untrusted policy ") ||
                it.contains("init: SELinux:  Could not load policy:") }) return BootStep.REJECTED
        val load = lines.indexOfFirst(loading::matches)
        val receipt = if (source.isFramework) FRAMEWORK_RECEIPT else RECEIPT
        val verified = lines.indexOf(receipt)
        if (load < 0 || verified <= load || lines.count { it == RECEIPT || it == FRAMEWORK_RECEIPT } != 1) {
            return BootStep.NO_REPORT
        }
        val stage = lines.indexOfFirst(second::matches)
        if (stage <= verified) return BootStep.POLICY
        val count = lines.indexOfFirst(bootstrap::matches)
        val exit = lines.indexOfFirst(exited::matches)
        if (count <= stage || exit <= count) return BootStep.SECOND_STAGE
        val post = lines.indexOfFirst(postData::matches)
        if (post <= exit) return BootStep.BOOTSTRAP
        val apex = lines.indexOfFirst(activated::matches)
        if (apex <= post || activated.matchEntire(lines[apex])?.groupValues?.get(1) != source.apexCount.toString()) {
            return BootStep.POST_DATA
        }
        val config = lines.indexOfFirst(configured::matches)
        // Fast init actions can omit the timing message. In that case use
        // the next service's own exit record without certifying the command.
        val checkpoint = if (config >= 0) config else lines.indexOfFirst(mainline::matches)
        if (checkpoint <= apex) return BootStep.APEX_ACTIVATED
        val art = lines.indexOfFirst(artExited::matches)
        if (art <= checkpoint) return if (config >= 0) BootStep.APEX_CONFIGURED else BootStep.APEX_ACTIVATED

        // Match the same one-shot loader. Neither a JIT warning alone nor
        // parsing init.zygote64.rc establishes the next service's outcome.
        val start = lines.indexOfFirst(bpfStart::matches)
        val end = lines.indexOfFirst(bpfExit::matches)
        if (start <= art || end <= start ||
            lines.indexOfLast(bpfStart::matches) != start || lines.indexOfLast(bpfExit::matches) != end
        ) return BootStep.ART_BOOT
        val pid = bpfStart.matchEntire(lines[start])?.groupValues?.get(1)
        val result = bpfExit.matchEntire(lines[end])?.groupValues ?: return BootStep.ART_BOOT
        if (result[1] != pid) return BootStep.ART_BOOT
        if (result[2] != "exited with status 0") {
            val during = lines.subList(start + 1, end)
            return when {
                during.any(jitFailure::matches) -> BootStep.BPF_JIT_FAILED
                during.any(handoff::matches) -> BootStep.BPF_HANDOFF_FAILED
                else -> BootStep.BPF_FAILED
            }
        }
        val netd = lines.indexOfFirst(netdStart::matches)
        val abort = lines.indexOfFirst(netdAbort::matches)
        if (netd > end && abort > netd && lines.indexOfLast(netdStart::matches) == netd &&
            lines.indexOfLast(netdAbort::matches) == abort &&
            netdStart.matchEntire(lines[netd])?.groupValues?.get(1) == netdAbort.matchEntire(lines[abort])?.groupValues?.get(1)
        ) return BootStep.NETD_ABORTED
        val services = lines.subList(end + 1, lines.size)
        val allocatorFailed = sawExit(services, allocatorStart, allocatorExit, "exited with status 1")
        if (lines.indexOfFirst(zygoteStart::matches) <= end) {
            return if (allocatorFailed) BootStep.ALLOCATOR_FAILED else BootStep.BPF_EXITED
        }
        val aborted = sawExit(services, zygoteStart, zygoteExit, "received SIGABRT")
        return when {
            aborted && allocatorFailed -> BootStep.ZYGOTE_AND_ALLOCATOR_FAILED
            aborted -> BootStep.ZYGOTE_ABORTED
            repeatedNetworkFailure(services) -> BootStep.NETD_RESTARTS
            allocatorFailed && sawServerWait(services) -> BootStep.SERVER_WAITING_FOR_GRAPHICS
            allocatorFailed -> BootStep.ALLOCATOR_FAILED
            sawExit(services, surfaceStart, surfaceExit, "received SIGABRT") -> BootStep.SURFACEFLINGER_ABORTED
            else -> serverProgress(services)
        }
    }

    // A boot-completed action is independent of screen contents. A frame count has no
    // timestamp, and queuing input does not show which window, if any, consumed it.
    internal fun bootStage(
        log: String,
        source: AppOsSource = AppOsSource.Gsi,
        base: BootStage = BootStage.PREPARING,
        frameSeen: Boolean = false,
        install: InstallEvidence = InstallEvidence(),
        runId: String? = null,
    ): BootStage {
        var stage = base
        fun advance(next: BootStage) {
            if (next.order > stage.order) stage = next
        }
        val expectedCount = source.apexCount.toString()
        val preview = runId?.let { "appos-kernel: preview ${it.replace("-", "")} width=" }
        var completed = false
        for (line in log.lineSequence()) {
            when {
                line.startsWith('[') -> when {
                    completedAction.matches(line) -> {
                        completed = true
                        advance(BootStage.BOOT_COMPLETED)
                    }
                    stage == BootStage.PREPARING &&
                        activated.matchEntire(line)?.groupValues?.get(1) == expectedCount -> advance(BootStage.APEX)
                    stage == BootStage.APEX && zygoteStart.matches(line) -> advance(BootStage.ZYGOTE)
                    stage == BootStage.ZYGOTE && (serverQuery.matches(line) || serverWaiting.matches(line)) ->
                        advance(BootStage.SYSTEM_SERVICES)
                }
                line == "appos-kernel: stream first frame" ||
                    (preview != null && line.startsWith(preview) && displayRecord.matches(line)) ->
                    advance(if (completed) BootStage.POST_BOOT_FRAME else BootStage.FIRST_FRAME)
            }
        }
        if (frameSeen) advance(BootStage.FIRST_FRAME)
        if (install.installed) advance(BootStage.APP_INSTALLED)
        if (install.opened) advance(BootStage.APP_OPENED)
        return stage
    }

    // bootanim is started once. Count a failed round only after a matching
    // Zygote kill, never from a missing HAL or two lookups by one caller.
    private fun serverProgress(lines: List<String>): BootStep {
        var animation: String? = null
        var zygote: String? = null
        var server: String? = null
        var previous: Pair<String, String>? = null
        var progress = BootStep.ZYGOTE_STARTED
        for (line in lines) {
            animationStart.matchEntire(line)?.let { animation = it.groupValues[1] }
            zygoteStart.matchEntire(line)?.let {
                zygote = it.groupValues[1]
                server = null
            }
            val parent = zygote ?: continue
            val caller = serverQuery.matchEntire(line)?.groupValues?.get(1)
            if (caller != null && caller != parent && animation != null && animation != caller && animation != parent) {
                server = caller
                progress = BootStep.SERVER_HAL_QUERY
            }
            val exit = zygoteExit.matchEntire(line)?.groupValues ?: continue
            zygote = null
            val child = server ?: continue
            if (exit[1] != parent || exit[2] != "received SIGKILL") continue
            if (previous != null && previous.first != parent && previous.second != child) return BootStep.SERVER_RESTARTS
            previous = parent to child
        }
        return progress
    }

    // Only a Binder caller in the Guest system_server domain counts. A Zygote
    // crash while preparing to fork can mention system_server before it exists.
    private fun sawServerWait(lines: List<String>): Boolean {
        var zygote: String? = null
        for (line in lines) {
            zygoteStart.matchEntire(line)?.let { zygote = it.groupValues[1] }
            if (zygoteExit.matches(line)) zygote = null
            val server = serverWaiting.matchEntire(line)?.groupValues?.get(1) ?: continue
            if (zygote != null && server != zygote) return true
        }
        return false
    }

    // A later restart must neither erase an earlier failure nor reuse its PID evidence.
    private fun sawExit(lines: List<String>, start: Regex, exit: Regex, reason: String): Boolean {
        var pid: String? = null
        for (line in lines) {
            start.matchEntire(line)?.let { pid = it.groupValues[1] }
            val result = exit.matchEntire(line)?.groupValues ?: continue
            if (result[1] == pid && result[2] == reason) return true
            pid = null
        }
        return false
    }

    // Android 17 netd.rc restarts Zygote when netd exits. Require two complete,
    // distinct process pairs so a replay or an unrelated kill cannot prove a loop.
    private fun repeatedNetworkFailure(lines: List<String>): Boolean {
        var daemon: String? = null
        var zygote: String? = null
        var exited = false
        var previous: Pair<String, String>? = null
        for (line in lines) {
            // init can relaunch either service first after the previous kill.
            daemonStart.matchEntire(line)?.let {
                if (daemon != null) zygote = null
                daemon = it.groupValues[1]
                exited = false
            }
            zygoteStart.matchEntire(line)?.let {
                if (zygote != null) daemon = null
                zygote = it.groupValues[1]
                exited = false
            }
            daemonFailed.matchEntire(line)?.let { exited = it.groupValues[1] == daemon && zygote != null }
            val result = zygoteExit.matchEntire(line)?.groupValues ?: continue
            val netPid = daemon ?: continue
            val zygotePid = zygote ?: continue
            if (exited && result[1] == zygotePid && result[2] == "received SIGKILL" && netPid != zygotePid) {
                if (previous != null && previous.first != netPid && previous.second != zygotePid) return true
                previous = netPid to zygotePid
            }
            daemon = null
            zygote = null
        }
        return false
    }

    internal fun launchEnvironment(
        stage: String, network: Boolean, regionalProbe: Boolean = false,
        source: AppOsSource = AppOsSource.Gsi,
    ) = buildMap {
        put("PATH", "/system/bin")
        put("APPOS_GUEST_DIR", source.guest)
        put("APPOS_EXPECT_BUILD", source.build)
        if ((stage == "store" || stage == "files") && source is AppOsSource.Ota) {
            put("OPENAVM_PREPARED_ID", source.id)
        }
        if (network && stage == "init") {
            put("APPOS_GUEST_NET", "1")
            if (regionalProbe) put("OPENAVM_REGION_PROBE", "cn")
        }
    }

    // Use the captured process result even if the caller was cancelled during renderer
    // or installer cleanup. The AppOS kernel sends its per-boot console to stderr.
    internal fun recordInit(
        log: File, tracker: BootTracker, source: AppOsSource, result: GuestOutput,
        end: AppOsSession.End?, elapsed: Long, frameSeen: Boolean, counters: String?,
        cancelled: Boolean, requestedInstall: Boolean,
    ): BootReport {
        tracker.report?.let { return it }
        val id = tracker.runId
        val install = if (requestedInstall) installEvidence(log.readText(), id) else InstallEvidence()
        tracker.advance(id, bootStage(result.stderr, source, tracker.stage, frameSeen, install, id))
        tracker.observeInstall(id, install)
        val report = checkNotNull(tracker.finish(
            id, end, result.timedOut, result.exitCode, result.pipeIncomplete,
            bootStep(result.stderr, source).name, cancelled, displayEvents(result.stderr, id),
        ))
        log.appendText(buildString {
            appendLine("run=$id process=init exit=${result.exitCode} timedOut=${result.timedOut} ms=$elapsed" +
                " stdout=${result.output.length} stderr=${result.stderr.length} pipeIncomplete=${result.pipeIncomplete}")
            append(report.summaryLines(counters))
        })
        return report
    }

    private fun BootReport.summaryLines(counters: String?) = buildString {
        val prefix = "run=$runId "
        val stageText = stageUnknownReason?.let { "UNKNOWN reason=$it" } ?: stage.name
        appendLine("${prefix}boot stage=$stageText" + (evidence?.let { " evidence=$it" } ?: ""))
        appendLine("${prefix}end=${end.name} exit=${exitCode ?: "unknown"}" +
            " timedOut=${timedOut ?: "unknown"} pipeIncomplete=${pipeIncomplete ?: "unknown"}")
        counters?.let { appendLine(prefix + it) }
        events.forEach { appendLine(prefix + it) }
    }

    // Renderer cleanup publishes counters before a cancellation reaches the caller.
    private fun writeCancelledIfPending(
        log: File, id: String, step: String, report: BootReport, counters: String?,
    ) {
        if (report.runId != id) return
        val pending = log.bufferedReader().use { reader ->
            reader.readLine()?.startsWith("run=$id build=") == true &&
                reader.lineSequence().none {
                    it.startsWith("run=$id process=init ") || it.startsWith("run=$id end=") ||
                        it.startsWith("run=$id stage=init ")
                }
        }
        if (!pending) return
        log.appendText("run=$id process=$step stop=${report.end.name}\n" + report.summaryLines(counters))
    }

    internal suspend fun <T> withInitDiagnostics(
        log: File, id: String, summary: () -> String?,
        report: () -> BootReport = { checkNotNull(BootTracker(id).cancel(id)) },
        step: () -> String = { "init" },
        init: suspend () -> T,
    ): T = try {
        init()
    } catch (cancelled: CancellationException) {
        try {
            withContext(NonCancellable + Dispatchers.IO) {
                // Dispatch back to the UI can be cancelled after a normal
                // terminal record has already been committed on the IO thread.
                writeCancelledIfPending(log, id, step(), report(), summary())
            }
        } catch (failure: Exception) {
            if (failure !== cancelled) cancelled.addSuppressed(failure)
        }
        throw cancelled
    }

    /** Only the pinned image and fixed diagnostic entries, never arbitrary Guest binaries. */
    suspend fun run(
        context: Context,
        source: AppOsSource,
        onFrame: ((String, Bitmap?) -> Unit)? = null,
        onInput: ((AppOsInput?) -> Unit)? = null,
        session: AppOsSession,
        frameCap: AppOsFrameCap = AppOsFrameCap.DEFAULT,
        trimCached: Boolean = false,
        network: Boolean = false,
        regionalProbe: Boolean = false,
        apk: GuestApk? = null,
        onInstall: (GuestInstallStatus) -> Unit = {},
        onCleanGpuStop: () -> Unit = {},
        update: (UserspaceState) -> Unit,
    ) = exclusiveSession {
        check(BuildConfig.APPOS_RUNTIME && context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val id = UUID.randomUUID().toString()
        val screen = session.screen
        val desktop = session.desktop
        require(apk == null || (onFrame != null && apk.source == source && !trimCached))
        require(!(trimCached || network) || onFrame != null)
        require(!regionalProbe || network)
        require(desktop == null || (BuildConfig.GFX_DESKTOP &&
            onFrame != null && onInput != null && !trimCached))
        var gfxSummary: String? = null
        var gpuPosted = false
        var initStarted = false
        var initOutput: GuestOutput? = null
        var cancelledDuringInit = false
        var delivered = 0
        var streamed = 0
        var queued = 0
        var shared = 0
        var end: AppOsSession.End? = null
        val preview = onFrame?.let { show ->
            { run: String, bitmap: Bitmap? ->
                show(run, bitmap)
                if (bitmap != null && run == id) delivered++
            }
        }
        val tracker = BootTracker(id)
        val prep = mutableListOf<String>()
        fun progress() {
            val label = prep.lastOrNull() ?: context.getString(tracker.stage.labelRes())
            update(UserspaceState(running = true, progress = context.getString(R.string.boot_status_running, label)))
        }
        progress()
        val (root, log) = withContext(Dispatchers.IO) {
            check(Os.sysconf(OsConstants._SC_PAGESIZE) == 4096L) { context.getString(R.string.boot_error_page_size) }
            val base = context.dataDir.canonicalFile
            if (desktop != null) {
                check(GuestGpuSettings.hasBaseDriver(context.cacheDir)) {
                    context.getString(org.openavm.R.string.start_gpu_missing)
                }
            }
            if (source is AppOsSource.Ota) {
                val current = currentPreparedRom(context, framework = source.framework)
                require(current?.id == source.id && current.bootable && current.pinnedFramework == source.framework) {
                    context.getString(R.string.boot_error_image_changed)
                }
            }
            val image = base.resolve(source.image)
            require(image.canonicalFile == image && Files.isRegularFile(image.toPath(), NOFOLLOW_LINKS)) {
                context.getString(R.string.boot_error_image_unavailable)
            }
            val store = base.resolve(source.guest)
            require(store.parentFile == context.noBackupFilesDir.canonicalFile && store.canonicalFile == store) {
                context.getString(R.string.boot_error_storage)
            }
            if (!Files.exists(store.toPath(), NOFOLLOW_LINKS)) Files.createDirectory(store.toPath())
            require(Files.isDirectory(store.toPath(), NOFOLLOW_LINKS)) { context.getString(R.string.boot_error_storage) }
            if (!store.resolve("store.current").isFile) {
                val requiredGiB = if (source.isFramework) 12L else 5L
                check(StatFs(store.path).availableBytes >= requiredGiB * 1024 * 1024 * 1024) {
                    context.getString(R.string.boot_error_space, requiredGiB)
                }
            }
            val slot = when {
                source.isFramework -> "framework"
                source is AppOsSource.Ota -> "ota"
                else -> "gsi"
            }
            val file = context.cacheDir.resolve("appos.log")
            file.writeText("run=$id build=${source.build} slot=$slot\n")
            base to file
        }
        fun frameReport() = gfxSummary ?: if (desktop != null || !initStarted) null else
            "preview delivered=$delivered stream=$streamed fallback=${delivered - streamed}" +
                " bufferQueue=$queued streamBitmap=${streamed - queued}" +
                " shared=$shared socketPixelsBytes=${(streamed - shared).toLong() * screen.width * screen.height * 4}"
        val binaries = context.applicationInfo.nativeLibraryDir
        val loader = listOf("$binaries/libapposexec.so", "$binaries/libapposloader.so")
        suspend fun call(
            stage: String, argv: List<String>, timeout: Long, verify: ((GuestOutput) -> Boolean)? = null,
        ) =
            withContext(Dispatchers.IO) {
                val builder = ProcessBuilder(argv).directory(root)
                builder.environment().apply {
                    clear()
                    putAll(launchEnvironment(stage, network, regionalProbe, source))
                }
                currentCoroutineContext().ensureActive()
                val begin = System.nanoTime()
                val result = if (stage == "init") {
                    val power = requireNotNull(context.getSystemService(PowerManager::class.java))
                    fun tooHot() = power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
                    check(!tooHot()) { context.getString(R.string.boot_error_thermal) }
                    suspend fun runInit(requestId: String) = withGuestInstall(
                        context, id, requestId, apk, root.resolve(source.guest).resolve("rw/data"), onInstall,
                    ) {
                        val owner = currentCoroutineContext()
                        owner.ensureActive()
                        session.enterInit()
                        val process = builder.start()
                        initStarted = true
                        // The existing stop poll terminates and reaps init even if the UI job
                        // is cancelled. Preserve its actual exit status and drained stderr.
                        withContext(NonCancellable) {
                            collectGuestOutput(process, timeout, nativeInit = true, nativeStop = {
                                end = session.check((System.nanoTime() - begin) / 1_000_000, tooHot())
                                cancelledDuringInit = end == null && !owner.isActive
                                end != null || cancelledDuringInit
                            }).also { initOutput = it }
                        }
                    }
                    try {
                        if (desktop != null) {
                            withAppOsGfx(context, builder, id, screen, desktop, session,
                                requireNotNull(onInput), { report, posted ->
                                    gfxSummary = report
                                    gpuPosted = posted
                                }, ::runInit)
                        } else {
                            withAppOsPreview(context, id, preview?.let { display ->
                                { run, bitmap ->
                                    if (run == id && bitmap != null) session.fallbackFrame()
                                    display(run, bitmap)
                                }
                            }, trimCached = trimCached, screen = screen, frameCap = frameCap) {
                                withAppOsInput(builder, id, onInput?.let { input ->
                                    { device ->
                                        if (device == null) session.disconnect()
                                        input(device)
                                    }
                                }, preview?.let { display ->
                                    { run, bitmap, path ->
                                        display(run, bitmap)
                                        if (run == id) {
                                            session.streamFrame()
                                            streamed++
                                            if (path != AppOsFramePath.BITMAP) queued++
                                            if (path == AppOsFramePath.SHARED) shared++
                                        }
                                    }
                                }, screen = screen) {
                                    runInit(id)
                                }
                            }
                        }
                    } finally {
                        initOutput?.let {
                            recordInit(
                                log, tracker, source, it, end, (System.nanoTime() - begin) / 1_000_000,
                                delivered > 0 || gpuPosted, frameReport(), cancelledDuringInit, apk != null,
                            )
                        }
                    }
                } else collectGuestOutput(builder.start(), timeout)
                if (stage != "init") {
                    val valid = requireNotNull(verify)(result)
                    val elapsed = (System.nanoTime() - begin) / 1_000_000
                    val failure = if (valid) null else safeFailureReason(result.stderr)
                    log.appendText(
                        "run=$id process=$stage exit=${result.exitCode} timedOut=${result.timedOut} ms=$elapsed" +
                            " valid=$valid stdout=${result.output.length} stderr=${result.stderr.length}" +
                            " pipeIncomplete=${result.pipeIncomplete}" +
                            (failure?.let { " failure=$it" } ?: "") + "\n",
                    )
                    check(valid) {
                        context.getString(
                            if (result.timedOut) R.string.boot_stage_failed_timeout else R.string.boot_stage_failed,
                            stage, result.exitCode,
                        )
                    }
                }
                result
            }
        var currentStep = "loader"
        suspend fun prepareAndBoot(): GuestOutput {
            call("loader", loader, 10_000L, ::checkedLoader)
            prep += context.getString(R.string.boot_prep_loader)
            progress()
            currentStep = "store"
            val ready = call("store", listOf("$binaries/libapposunpack.so", "openavm-gsi"),
                if (source.isFramework) 900_000L else 360_000L) { checkedStore(it, source) }
            prep += context.getString(
                if (ready.output.trimEnd().endsWith("=1")) R.string.boot_prep_store_created
                else R.string.boot_prep_store_reused,
            )
            progress()
            currentStep = "linker"
            call("linker", loader + listOf("@image", BOOTSTRAP, "--help"), 30_000L, ::checkedLinker)
            prep += context.getString(R.string.boot_prep_linker)
            progress()
            currentStep = "secilc"
            val compiled = withContext(Dispatchers.IO) {
                NativePolicy.prepare(root.resolve(source.guest)) { args ->
                    call("secilc", loader + args, 90_000L) { it.clean() }
                }
            }
            prep += context.getString(
                if (compiled) R.string.boot_prep_policy_compiled else R.string.boot_prep_policy_cached,
            )
            progress()
            currentStep = "boot-link"
            call("boot-link", loader + listOf("@boot", BOOTSTRAP, "--list", "/system/bin/init"),
                30_000L) { checkedInitLibraries(it, source) }
            prep += context.getString(R.string.boot_prep_init_libraries)
            progress()
            currentStep = "init"
            return call("init", loader + listOf("@boot", "/system/bin/init", "selinux_setup"), Long.MAX_VALUE)
        }
        var cancellation: CancellationException? = null
        val init = try {
            withInitDiagnostics(log, id, ::frameReport, report = {
                if (gpuPosted || delivered > 0) tracker.observeFrame(id)
                val unknown = if (initStarted && initOutput == null && tracker.stage == BootStage.PREPARING) {
                    "INIT_UNAVAILABLE"
                } else null
                checkNotNull(tracker.cancel(id, unknown))
            }, step = { currentStep }, init = ::prepareAndBoot)
        } catch (cancelled: CancellationException) {
            cancellation = cancelled
            // finish() wins if the cancellation raced the final dispatch back to the UI.
            tracker.cancel(id)
            initOutput
        }
        val report = checkNotNull(tracker.report)
        val stageText = if (report.stageUnknownReason == null) context.getString(report.stage.labelRes())
            else context.getString(R.string.boot_stage_unknown)
        val endText = context.getString(report.end.labelRes())
        val stageSummary = context.getString(R.string.boot_status_last, stageText)
        val summary = context.getString(R.string.boot_stopped_summary, endText, stageText)
        val framesText = when {
            (init == null || desktop != null && gfxSummary == null) && !gpuPosted && delivered == 0 ->
                context.getString(R.string.boot_detail_exit_unknown)
            desktop != null -> context.getString(
                if (gpuPosted) R.string.start_gpu_posted else R.string.start_gpu_no_frame,
            )
            delivered == 0 -> context.getString(R.string.boot_frames_none)
            streamed == delivered -> context.getString(R.string.boot_frames_stream, streamed)
            else -> context.getString(R.string.boot_frames_mixed, streamed, delivered - streamed)
        }
        fun yesNo(value: Boolean?) = context.getString(when (value) {
            true -> R.string.boot_detail_yes
            false -> R.string.boot_detail_no
            null -> R.string.boot_detail_exit_unknown
        })
        val installText = when {
            apk == null -> context.getString(R.string.boot_detail_install_none)
            tracker.install.opened -> context.getString(R.string.boot_detail_install_opened)
            tracker.install.installed -> context.getString(R.string.boot_detail_install_installed)
            else -> context.getString(R.string.boot_detail_install_pending)
        }
        val detailLines = buildList {
            val unknown = report.stageUnknownReason
            if (unknown != null) add(context.getString(R.string.boot_detail_stage_unknown, unknown))
            else add(context.getString(R.string.boot_detail_stage, stageText))
            add(context.getString(R.string.boot_detail_end, endText))
            add(context.getString(
                R.string.boot_detail_exit,
                report.exitCode?.toString() ?: context.getString(R.string.boot_detail_exit_unknown),
            ))
            add(context.getString(R.string.boot_detail_timeout, yesNo(report.timedOut)))
            add(context.getString(R.string.boot_detail_pipe, yesNo(report.pipeIncomplete)))
            report.evidence?.let { add(context.getString(R.string.boot_detail_evidence, it)) }
            add(context.getString(R.string.boot_detail_frames, framesText))
            if (apk != null) add(context.getString(R.string.boot_detail_install, installText))
            addAll(prep)
            if (init?.stderr?.contains("] init: critical process 'keystore2' exited 4 times before boot completed") == true) {
                add(context.getString(R.string.boot_detail_keystore_restarts))
            }
            if (report.end == EndReason.SIGNAL_KILL) {
                if (report.evidence == BootStep.BPF_FAILED.name || report.evidence == BootStep.BPF_JIT_FAILED.name ||
                    report.evidence == BootStep.BPF_HANDOFF_FAILED.name || report.evidence == BootStep.NETD_ABORTED.name
                ) add(context.getString(R.string.boot_detail_network_init_failed))
                else add(context.getString(R.string.boot_detail_sigkill_hint))
            }
            val completed = init?.stderr?.lineSequence()?.any(completedAction::matches) == true
            add(context.getString(
                if (completed) R.string.boot_detail_boot_completed else R.string.boot_detail_boot_not_completed,
            ))
            frameReport()?.let { add(it) }
            val events = report.events
            if (events.isNotEmpty()) {
                add(context.getString(R.string.boot_detail_events) + "\n" + events.joinToString("\n"))
            }
        }
        val failed = report.end != EndReason.USER && report.end != EndReason.CANCELLED &&
            report.end != EndReason.RECLAIMED
        if (report.timedOut == false && report.pipeIncomplete == false &&
            session.canRememberGpu(gpuPosted, end, cancelled = cancelledDuringInit)
        ) onCleanGpuStop()
        update(UserspaceState(
            nativeStatus = stageSummary,
            result = detailLines.joinToString("\n"),
            notice = summary,
            error = if (failed) summary else "",
        ))
        cancellation?.let { throw it }
    }
}
