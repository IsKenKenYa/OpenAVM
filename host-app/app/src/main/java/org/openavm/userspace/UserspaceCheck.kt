package org.openavm.userspace

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.PowerManager
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.TimeSource
import org.json.JSONObject
import org.openavm.nativebridge.OpenAvmNativeBridge

/** 固定的 Guest 命令各自验收，不把动态链接器的成功当成 Android 启动。 */
internal object UserspaceCheck {
    suspend fun run(
        context: Context,
        image: File,
        includePolicy: Boolean,
        includeGraphics: Boolean,
        update: (UserspaceState) -> Unit,
    ) {
        val summary = mutableListOf<String>()
        val graphics = mutableListOf<String>()
        val runId = UUID.randomUUID().toString()
        val debug = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        require(!includeGraphics || debug) { "图形服务检查仅限调试包" }
        if (debug) withContext(Dispatchers.IO) {
            for (component in listOf("VULKAN", "GRALLOC", "BUFFER_BINDER", "ALLOCATOR_LINK")) {
                File(context.cacheDir, "guest-$component.log").writeText(
                    "run=$runId " + (if (includeGraphics) "pending" else "skipped=standard") + "\n",
                )
            }
            val checks = listOf("BINDER_PROBE", "PERF", "ACCESS_SAMPLE", "ACCESS_PLATFORM", "ACCESS_ALLOCATOR", "BOOT_PROPERTIES", "APEX_STAGE", "KEYMINT")
            for (name in GuestTask.entries.map { it.name } + checks) {
                val platform = name == GuestTask.COMPILE_POLICY.name || name == "ACCESS_PLATFORM"
                val status = if (platform && !includePolicy) "skipped" else "pending"
                File(context.cacheDir, "guest-$name.log").writeText("run=$runId $status\n")
            }
        }
        val failures = mutableListOf<String>()
        fun progress(label: String) = update(UserspaceState(
            running = true, progress = label, result = summary.joinToString("\n"),
            error = failures.joinToString("\n"), graphics = graphics.joinToString("\n"),
        ))
        progress("正在隔离进程内只读检查 GSI…")
        val inspection = UserspaceGuest.inspect(context, image)
        summary += parseInspection(inspection.envelope)
        summary += "隔离检查完成 · UID ${inspection.uid} · PID ${inspection.pid}"
        progress("正在校验镜像 SHA-256 并准备 Runtime APEX 与启动库…")
        val root = withContext(Dispatchers.IO) {
            // Android 的 cache 使用独立的 setgid 缓存组。Guest 属性文件要求 UID/GID 一致。
            File(context.noBackupFilesDir.canonicalFile, "openavm-b-$runId").also {
                check(!it.exists()) { "暂存目录已存在" }
            }
        }
        try {
            val stageStart = TimeSource.Monotonic.markNow()
            val stage = withContext(Dispatchers.IO) {
                OpenAvmNativeBridge.ensureLoaded().getOrThrow()
                val response = JSONObject(OpenAvmNativeBridge.nativePrepareGuestJson(image.path, root.path, debug))
                check(response.opt("ok") == "true") { response.optString("error", "GSI 准备失败") }
                if (debug) stageGuestArt(context, root)
                response.getJSONObject("data")
            }
            val stageMs = stageStart.elapsedNow().inWholeMilliseconds
            summary += "基础暂存 ${stage.getInt("libraries")} 个库 · ${stage.getLong("bytes") / 1024} KiB" +
                if (debug) " · 另已展开 ART" else ""
            val kmsg = withContext(Dispatchers.IO) {
                Files.createFile(File(root, "dev/binder").toPath())
                Files.createDirectory(File(root, "dev/socket").toPath())
                Files.createFile(File(root, "dev/kmsg").toPath())
            }
            if (debug) {
                progress("正在对比原生和 Guest 的整数滤波吞吐量…")
                val perf = measureGuest(context, root, runId)
                if (perf == null) failures += "未取得可验证的原生与 Guest JIT 对照数据"
                else summary += perf.describe()
                progress("正在验证两个 Guest 进程之间的 Binder 事务与句柄…")
                val error = runBinderProbe(context, root, runId)
                if (error == null) summary += "Guest Binder 自测通过 · 句柄传递、退出通知和失效检查"
                else failures += error
            }
            var platformVerified = false
            if (debug && withContext(Dispatchers.IO) { GuestPolicy.restoreVerified(context.cacheDir, root) }) {
                progress("正在检查已核对摘要的平台策略…")
                platformVerified = checkDecisions(context, root, runId, sample = false)
                if (platformVerified) summary += "平台策略 · 已核对 $platformCaseCount 项权限与上下文判定"
                else failures += "平台策略校验未通过，禁止切换 Guest 执行上下文"
                withContext(Dispatchers.IO) {
                    Files.delete(File(root, GuestPolicy.FILE).toPath())
                    File(context.cacheDir, "guest-COMPILE_POLICY.log").writeText(
                        "run=$runId cached=true verified=$platformVerified\n",
                    )
                }
            }
            val managedApex = debug && platformVerified
            if (includeGraphics && !managedApex) {
                failures += "未运行图形服务检查，需先编译并验证平台策略后再试"
            }
            var allocatorLease: GuestAllocatorLease? = null
            var composerStaged = false
            val catalog = if (managedApex) {
                progress("正在用 AppOS 校验并准备 44 个 APEX，完成后由系统服务激活…")
                stageAllGuestApex(context, image, root, runId, includeGraphics).also {
                    summary += "AppOS 已准备 ${it.size} 个 APEX · 等待原版 apexd 激活"
                    if (includeGraphics) summary += "已准备原版 SurfaceFlinger · 异常退出会触发 Zygote 重启"
                    if (includeGraphics && stageGuestSoftwareVulkan(context, root, runId)) {
                        summary += "已准备 SwiftShader 软件 Vulkan 驱动 · 等待 Guest 加载"
                        progress("正在核对图形分配服务的 Guest 策略及访问权限…")
                        val composer = guestComposerRequested(context)
                        if (verifyAllocatorPolicy(context, root, runId, includePolicy, composer)) {
                            allocatorLease = stageGuestAllocator(context, root, runId)
                            if (allocatorLease != null) {
                                if (composer) {
                                    check(stageGuestComposer(context, root, runId)) { "合成服务缓存已失效" }
                                    composerStaged = true
                                    summary += "已核对 ${composerCases.size} 项图形策略判定，等待 init 启动分配与合成服务"
                                } else summary += "已核对 ${allocatorCases.size} 项图形策略判定，等待 init 启动分配服务"
                            } else failures += "缺少分配服务调试资源，未启动服务"
                        } else {
                            failures += "未找到已校验的分配服务策略，请勾选附加策略编译后运行图形检查"
                        }
                    }
                    if (!stageKeyMintService(context, root, runId)) {
                        failures += "调试包缺少软件 KeyMint 入口，未声明服务"
                    }
                }
            } else {
                if (debug) withContext(Dispatchers.IO) {
                    File(context.cacheDir, "guest-APEX_STAGE.log").writeText("run=$runId skipped=no_verified_policy\n")
                    File(context.cacheDir, "guest-KEYMINT.log").writeText("run=$runId skipped=no_verified_policy\n")
                }
                null
            }
            var activated: GuestActivatedApex? = null
            for (task in GuestTask.entries) {
                if (managedApex && task == GuestTask.APEXD_BOOTSTRAP) {
                    withContext(Dispatchers.IO) {
                        File(context.cacheDir, "guest-${task.name}.log").writeText(
                            "run=$runId skipped=managed_by_init evidence=START_INIT\n",
                        )
                    }
                    continue
                }
                if (task == GuestTask.COMPILE_POLICY && (!includePolicy || platformVerified)) continue
                val standaloneTool = task == GuestTask.LINKERCONFIG || task == GuestTask.APEXD_BOOTSTRAP ||
                    task == GuestTask.ART_VERSION
                if (standaloneTool && !debug) continue
                if (task.policySample) {
                    if (!debug) continue
                    val filename = if (task == GuestTask.POLICY_SAMPLE) "lookup.cil" else "conflict.cil"
                    withContext(Dispatchers.IO) {
                        context.assets.open("probes/$filename").use { Files.copy(it, File(root, filename).toPath()) }
                    }
                }
                if (task == GuestTask.MOUNT_PROBE) {
                    if (!debug) continue
                    val present = withContext(Dispatchers.IO) {
                        copyProbe(context, root, "openavm-mount-probe")
                    }
                    if (!present) {
                        failures += "未打包挂载测试程序，跳过通知测试"
                        continue
                    }
                }
                val name = if (task == GuestTask.SERVICE_MANAGER) "独立 servicemanager" else task.label
                progress(when (task) {
                    GuestTask.MOUNT_PROBE -> "正在验证虚拟挂载、重挂载和卸载通知…"
                    GuestTask.LINKERCONFIG -> "正在独立验证 Runtime APEX 的 linkerconfig…"
                    GuestTask.POLICY_SAMPLE, GuestTask.POLICY_CONFLICT -> "正在用精简样例检查 GSI 的策略编译器…"
                    GuestTask.COMPILE_POLICY -> "正在使用 GSI 的 secilc 编译平台策略…"
                    else -> "正在检查 GSI 中的 $name…"
                })
                if (task == GuestTask.START_INIT) withContext(Dispatchers.IO) {
                    // The legacy HIDL client checks a different Binder domain before HAL enumeration.
                    if (managedApex) Files.createFile(root.toPath().resolve("dev/hwbinder"))
                    Files.createDirectories(File(root, "proc/self/task").toPath())
                    prepareBootId(root, runId)
                    val vm = Files.createDirectories(File(root, "proc/sys/vm").toPath())
                    Files.write(vm.resolve("mmap_rnd_bits"), "33\n".toByteArray(), java.nio.file.StandardOpenOption.CREATE_NEW)
                    val device = Files.createDirectories(File(root, "sys/devices/virtual/misc/binder").toPath())
                    Files.createFile(device.resolve("uevent"))
                }
                if (task == GuestTask.LINKERCONFIG) {
                    try {
                        withContext(Dispatchers.IO) {
                            GuestLinkerConfig.prepare(validateGuestRoot(context.noBackupFilesDir, root))
                        }
                    } catch (error: IOException) {
                        failures += "$name · 无法创建独立输出目录"
                        withContext(Dispatchers.IO) {
                            File(context.cacheDir, "guest-${task.name}.log").writeText(
                                "run=$runId task=$task prepare_failed=${error.javaClass.simpleName}\n",
                            )
                        }
                        continue
                    }
                }
                if (task.trace || standaloneTool) withContext(Dispatchers.IO) {
                    Files.delete(kmsg)
                    Files.createFile(kmsg)
                }
                val started = TimeSource.Monotonic.markNow()
                val fullInit = task == GuestTask.START_INIT && managedApex
                val result = if (task == GuestTask.COMPILE_POLICY || fullInit) {
                    coroutineScope {
                        val label = if (fullInit) "Android 启动检查" else "平台策略编译"
                        val monitor = launch {
                            val power = requireNotNull(context.getSystemService(PowerManager::class.java))
                            while (true) {
                                val thermal = withContext(Dispatchers.IO) { power.currentThermalStatus }
                                check(thermal < PowerManager.THERMAL_STATUS_SEVERE) { "设备温度过高，已停止$label" }
                                progress("${label}中 · ${started.elapsedNow().inWholeSeconds} 秒 · 可随时停止")
                                delay(5_000)
                            }
                        }
                        try {
                            GuestProcess.run(context, root, task, allowTransitions = fullInit, managedApex = fullInit,
                                graphicsCheck = fullInit && includeGraphics,
                                allocatorPolicy = fullInit && allocatorLease != null,
                                composerPolicy = fullInit && composerStaged)
                        } finally {
                            monitor.cancel()
                        }
                    }
                } else GuestProcess.run(context, root, task, platformVerified && task.trace,
                    activated = if (task == GuestTask.LINKERCONFIG || task == GuestTask.ART_VERSION) activated else null)
                val elapsedMs = started.elapsedNow().inWholeMilliseconds
                if (task == GuestTask.START_INIT && catalog != null) {
                    allocatorLease?.let { lease ->
                        finishGuestAllocator(context, root, runId, lease)
                        graphics += "Guest 图形分配服务 · ${allocatorStage(result.stderr)}"
                        if (composerStaged) graphics += "Guest 图形合成服务 · ${composerStage(result.stderr)}"
                    }
                    activated = withContext(Dispatchers.IO) {
                        GuestActivatedApex.fromInit(root, result.stderr, context.applicationInfo.uid, catalog)
                    }
                    if (activated == null) failures += "未核对默认命名空间的 44 包激活清单"
                }
                val manifest = if (task == GuestTask.APEXD_BOOTSTRAP) withContext(Dispatchers.IO) {
                    inspectBootstrap(root)
                } else null
                val linkerConfig = if (debug && (task == GuestTask.LINKERCONFIG || task == GuestTask.START_INIT)) withContext(Dispatchers.IO) {
                    val directory = validateGuestRoot(context.noBackupFilesDir, root)
                    if (task == GuestTask.START_INIT) {
                        GuestLinkerConfig.inspectInit(directory, result.stderr, context.applicationInfo.uid)
                    } else GuestLinkerConfig.inspect(directory)
                } else null
                val kernelLog = if (task.trace || standaloneTool) withContext(Dispatchers.IO) {
                    Files.newInputStream(kmsg, LinkOption.NOFOLLOW_LINKS).use(::readGuestKernelLog)
                } else ""
                val postApex = if (task == GuestTask.START_INIT && activated != null &&
                    postApexToolsCompleted(result.stderr, kernelLog)
                ) {
                    val counts = withContext(Dispatchers.IO) {
                        guestClasspathCounts(validateGuestRoot(context.noBackupFilesDir, root))
                    }
                    summary += "derive_sdk、derive_classpath、art_boot 均已退出，状态码 0"
                    if (counts == null) {
                        failures += "未核对 Guest 的四组类路径导出"
                    } else {
                        summary += "已生成类路径 · 启动 ${counts[0]} · dex2oat ${counts[1]} · 系统服务 ${counts[2]} · 独立 JAR ${counts[3]}"
                    }
                    "postApexTools=exited_zero classpathCounts=${counts?.joinToString(",") ?: "unverified"}\n"
                } else ""
                val policySize = if ((task == GuestTask.COMPILE_POLICY || task == GuestTask.POLICY_SAMPLE) &&
                    result.exitCode == 0 && !result.timedOut
                ) {
                    withContext(Dispatchers.IO) { GuestPolicy.readSize(root, sample = task == GuestTask.POLICY_SAMPLE) }
                } else null
                if (debug && policySize != null) {
                    val sample = task == GuestTask.POLICY_SAMPLE
                    val description = if (sample) "精简样例" else "平台策略"
                    progress("正在使用 Starnix 验证${description}的访问决策…")
                    if (checkDecisions(context, root, runId, sample)) {
                        summary += "$description · 已核对允许、拒绝和无效上下文"
                        if (!sample) {
                            if (withContext(Dispatchers.IO) { GuestPolicy.saveVerified(root, context.cacheDir) }) {
                                summary += "平台策略摘要一致，下次检查可复用"
                            } else {
                                failures += "平台策略摘要不匹配，未更新缓存"
                            }
                        }
                    } else {
                        failures += "$description · 访问决策未通过，未启用策略"
                    }
                }
                if (debug) {
                    withContext(Dispatchers.IO) {
                        File(context.cacheDir, "guest-${task.name}.log").writeText(
                            "run=$runId task=$task exit=${result.exitCode} timeout=${result.timedOut} policyBytes=$policySize elapsedMs=$elapsedMs stageMs=$stageMs\n" +
                                linkerConfig?.let { "${it.log}\n" }.orEmpty() +
                                postApex +
                                manifest?.log.orEmpty() +
                                (if (task == GuestTask.START_INIT) "managedApex=$managedApex verifiedManifest=${activated != null}\n" else "") +
                                (when {
                                    result.graphicsZygoteStopped -> "graphicsStopped=zygote_restart_refused\n"
                                    result.graphicsStopped -> "graphicsStopped=both_restarts_refused\n"
                                    else -> ""
                                }) +
                                (if (standaloneTool) "withActivatedApex=${activated != null}\n" else "") +
                                "${if (task == GuestTask.READ_BUILD) "" else result.output}\n${result.stderr}\n$kernelLog",
                        )
                    }
                }
                val expected = if (task == GuestTask.READ_FINGERPRINT) stage.getString("system_fingerprint")
                    else stage.getString("prop_sha256")
                val error = verifyGuestResult(task, result, expected, kernelLog, policySize, linkerConfig)
                if (manifest != null && error == null && !manifest.activeRuntime)
                    failures += "独立 apexd 未生成预期 Runtime 清单"
                if (task == GuestTask.START_INIT && secondStageReached(result.stderr, kernelLog)) {
                    summary += "init 已进入第二阶段"
                    if (platformVerified && vendorLaunched(result.stderr, kernelLog)) {
                        summary += "vendor_init 已执行 · AT_SECURE=1"
                    }
                    if (platformVerified && execRecord.findAll(result.stderr).any { it.groupValues[2] == "ueventd" }) {
                        summary += if (binderColdboot(result.stderr, kernelLog)) {
                            "ueventd 已收到 Binder 事件 · 单设备冷启动完成"
                        } else "ueventd 已执行 · 未确认设备枚举完成"
                    }
                    if ("<6>init: processing action (post-fs-data)" in kernelLog) {
                        summary += "init 已进入 post-fs-data 阶段"
                    }
                }
                if (task == GuestTask.SERVICE_MANAGER && binderInitialized(result.stderr)) {
                    summary += "独立 servicemanager · Binder 版本查询、线程配置和映射完成"
                }
                if (platformVerified && task.trace) {
                    managerPollPid(task, result.stderr, kernelLog)?.let { pid ->
                        val source = if (task == GuestTask.START_INIT) "init 子服务" else "独立诊断"
                        summary += "$source · servicemanager（PID $pid）已注册 Binder 上下文管理器并加入轮询"
                    }
                }
                if (debug && task == GuestTask.START_INIT) {
                    if (catalog != null) summary += managedApexEvidence(result.stderr, kernelLog, catalog)
                    if (activated != null) summary += "默认 APEX 清单已核对 · system 38 个，system_ext 6 个"
                    if (platformVerified && managedApex) {
                        summary += keyMintEvidence(result.stderr, kernelLog)
                        summary += odsignEvidence(result.stderr, kernelLog)
                        surfaceFlingerEvidence(result.stderr, kernelLog)?.let { graphics += it }
                        zygoteExecution(result.stderr, kernelLog)?.let { summary += it }
                        snapshotDeExitCode(result.stderr, kernelLog)?.let { code ->
                            val exit = "apexd-snapshotde 已退出，退出码 $code"
                            if (code == 0) summary += exit else failures += exit
                        }
                        keystoreEvidence(result.stderr, kernelLog)?.let { summary += it }
                        if (kernelLog.lineSequence().any {
                            it.startsWith("<6>init: Command 'start odsign' action=post-fs-data ") &&
                                it.endsWith("failed: service odsign not found")
                        }) summary += "启动受阻 · Guest init 未找到 odsign 服务"
                    }
                    if (linkerConfig?.validBase == true && execRecord.findAll(result.stderr).any {
                        it.groupValues[2] == "linkerconfig"
                    }) {
                        summary += if (managedApex && linkerConfig.validRuntime) {
                            "init 子进程已生成引导阶段的基础和 Runtime 链接配置"
                        } else "init 子进程已生成基础链接配置，未确认 Runtime 专属配置"
                    }
                    progress("正在核对 init 的服务与启动属性…")
                    val snapshot = readBootProperties(context, root, runId)
                    snapshot.signingFailure?.let { failures += it }
                    summary += snapshot.summary(kernelLog)
                    if (includeGraphics) {
                        if (activated != null) {
                            progress("正在检查 Guest Vulkan 设备、队列与离屏回读…")
                            val report = checkGuestVulkan(context, root, runId, activated)
                            if (report == null) failures += "未取得有效的 Guest Vulkan 枚举结果"
                            else if (report.queue?.readback == VulkanReadback.OK) graphics.add(0, report.description())
                            else failures += report.description()
                            progress("正在验证 minigbm 图形缓冲区分配、导入与共享映射…")
                            if (stageGuestGralloc(context, root, runId)) {
                                val buffer = checkGuestGralloc(context, root, runId, activated)
                                if (buffer == null) failures += "未取得有效的 Guest Gralloc 结果"
                                else if (buffer.passed) graphics += buffer.description()
                                else failures += buffer.description()
                                progress("正在用 Guest 链接器核对官方图形分配服务的依赖…")
                                when (checkAllocatorLink(context, root, runId, activated)) {
                                    true -> graphics += "独立 Guest 链接器已解析分配服务的 20 项指定依赖"
                                    false -> failures += "Guest 链接器未能确认分配服务的全部依赖"
                                    null -> graphics += "调试包未包含分配服务，未检查其依赖"
                                }
                            } else {
                                withContext(Dispatchers.IO) {
                                    File(context.cacheDir, "guest-GRALLOC.log").writeText("run=$runId skipped=no_bundle\n")
                                    File(context.cacheDir, "guest-ALLOCATOR_LINK.log").writeText("run=$runId skipped=no_bundle\n")
                                }
                                graphics += "调试包未包含 minigbm，未验证缓冲区分配"
                            }
                            progress("正在通过 Guest Binder 跨进程验证图形缓冲区…")
                            if (checkBufferBinder(context, root, runId)) {
                                graphics += "Guest Binder 独立检查 · 两个进程通过文件描述符共享并双向核对 16 个像素，仅覆盖 4×4 样本"
                            } else failures += "未取得有效的 Guest Binder 跨进程图形缓冲区回执"
                        } else {
                            failures += "缺少已核对的 APEX 清单，未检查 Guest Vulkan"
                        }
                    }
                    if (catalog != null) {
                        progress("正在检查 Guest 软件 KeyMint 的本地 Binder 对象…")
                        if (checkLocalKeyMint(context, root, runId)) {
                            summary += "Guest 软件 KeyMint 接口版本 5 · 独立本地 Binder 检查通过"
                        } else {
                            failures += "Guest 软件 KeyMint 本地检查未通过，详见 guest-KEYMINT.log"
                        }
                    }
                }
                if (error == null) {
                    summary += when (task) {
                        GuestTask.READ_FINGERPRINT -> "getprop 读回的系统指纹与 GSI 一致"
                        GuestTask.READ_BUILD -> "Toybox 读取 build.prop 与镜像一致"
                        GuestTask.MOUNT_PROBE -> "挂载变化通知、隔离和切换通过"
                        GuestTask.LINKERCONFIG -> when {
                            activated == null -> "独立 linkerconfig 对照检查已生成基础配置，未使用激活清单"
                            linkerConfig?.validRuntime == true -> "独立 linkerconfig 已在 44 包清单下生成基础和 Runtime 配置"
                            else -> "独立 linkerconfig 仅确认基础配置，未确认 Runtime 配置"
                        }
                        GuestTask.ART_VERSION -> "独立 dalvikvm64 已报告 ART 版本，未验证 Zygote 或应用"
                        GuestTask.APEXD_BOOTSTRAP -> "独立 apexd 已挂载并激活 Runtime 样本，未验证系统级 APEX 激活"
                        GuestTask.POLICY_SAMPLE -> "secilc 已编译精简测试策略（未加载）"
                        GuestTask.POLICY_CONFLICT -> "secilc 已拒绝违反 neverallow 的测试规则"
                        GuestTask.COMPILE_POLICY -> "平台策略已编译（$policySize 字节），缺 Vendor 策略，未加载"
                        GuestTask.LINK_INIT -> "bootstrap 链接器已解析 init 依赖"
                        else -> error("启动检查未提供独立的就绪凭证")
                    }
                } else {
                    failures += "$name · $error"
                    if (task == GuestTask.READ_BUILD || task == GuestTask.LINK_INIT) break
                }
                Log.i("OpenAVM", "$task exit=${result.exitCode} timeout=${result.timedOut} verified=${error == null}")
            }
            update(UserspaceState(result = summary.joinToString("\n"), error = failures.joinToString("\n"),
                graphics = graphics.joinToString("\n")))
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                if (root.exists()) deleteGuestRoot(context.noBackupFilesDir, root)
            }
        }
    }
}

// 各服务共用诊断日志，首行可能丢失。只在子进程身份和两个有序动作均吻合时补认第二阶段。
internal fun secondStageReached(trace: String, kernelLog: String): Boolean {
    if (kernelLog.lineSequence().any { it.startsWith("<6>init: init second stage started!") }) return true
    if (!vendorLaunched(trace, kernelLog)) return false
    val lines = kernelLog.lines()
    val early = lines.indexOfFirst { it.startsWith("<6>init: processing action (early-init) from (") }
    return early >= 0 && lines.drop(early + 1).any { it.startsWith("<6>init: processing action (post-fs-data) from (") }
}

/** libbinder 的 BinderObserverConfig 需要同一次启动共享的 UUID。不能读取手机自身的 boot_id。 */
internal fun prepareBootId(root: File, runId: String) {
    val id = UUID.fromString(runId)
    require(id.version() == 4 && id.variant() == 2 && id.toString() == runId)
    var path = root.toPath()
    for (component in listOf("proc", "sys", "kernel", "random")) {
        path = path.resolve(component)
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(path)
        check(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) { "Guest boot_id 目录无效" }
    }
    val file = Files.write(path.resolve("boot_id"), "$id\n".toByteArray(), java.nio.file.StandardOpenOption.CREATE_NEW)
    check(file.toFile().setReadOnly()) { "无法保护 Guest boot_id" }
}

internal fun vendorLaunched(trace: String, kernelLog: String): Boolean = execRecord.findAll(trace).any { match ->
    val (pid, kind) = match.destructured
    kind == "vendor_init" && kernelLog.lineSequence().any {
        it == "<6>init: Forked subcontext for 'u:r:vendor_init:s0' with pid $pid"
    }
}

internal fun binderColdboot(trace: String, kernelLog: String): Boolean {
    val process = execRecord.findAll(trace).singleOrNull { it.groupValues[2] == "ueventd" } ?: return false
    val pid = process.groupValues[1]
    if (binderEvent.findAll(trace).none { it.groupValues[1] == pid && it.range.first > process.range.last }) return false
    val lines = kernelLog.lines()
    val started = lines.indexOf("<6>init: ... started service 'ueventd' has pid $pid")
    if (started == -1 || lines.any { it.contains("Service 'ueventd' (pid $pid) exited") }) return false
    val later = lines.drop(started + 1)
    // A fast coldboot can publish the property before init starts its wait.
    val ready = later.indexOfFirst {
        it.startsWith("<6>init: Wait for property 'ro.cold_boot_done=true' took ") ||
            it == """<6>init: start_waiting_for_property("ro.cold_boot_done", "true"): already set"""
    }
    val next = later.indexOfFirst { it.startsWith("<6>init: processing action (SetMmapRndBits)") }
    return ready >= 0 && next > ready && later.take(next).any { it.startsWith("<6>ueventd: Coldboot took ") }
}

internal fun copyProbe(context: Context, root: File, filename: String): Boolean {
    require(filename in setOf("openavm-mount-probe", "openavm-binder-peer", "openavm-perf-probe",
        KEYMINT_ASSET, VULKAN_ASSET, GRALLOC_ASSET))
    if (context.assets.list("probes")?.contains(filename) != true) return false
    val file = File(root, filename)
    context.assets.open("probes/$filename").use { Files.copy(it, file.toPath()) }
    check(file.setExecutable(true, true)) { "无法设置 Guest 测试程序的文件模式" }
    return true
}

// 仅识别同一进程、同一描述符的成功调用。Context Manager 注册另行验收。
internal fun binderInitialized(trace: String): Boolean {
    val opened = Regex("""(?m)^(\d+) openat\(AT_FDCWD, "/dev/binder", O_RDWR\|O_CLOEXEC\) = (\d+)$""")
        .find(trace) ?: return false
    val (pid, fd) = opened.destructured
    val tail = trace.substring(opened.range.last + 1).substringBefore("$pid close($fd)")
    fun ioctl(request: String) = Regex("""(?m)^$pid ioctl\($fd, $request, 0x[0-9a-f]+\) = 0$""").containsMatchIn(tail)
    return ioctl("0xc0046209") && ioctl("0x40046205") &&
        Regex("""(?m)^$pid mmap\(NULL, [1-9]\d*, PROT_READ, MAP_PRIVATE\|MAP_NORESERVE, $fd, 0x0\) = 0x[1-9a-f][0-9a-f]*$""")
            .containsMatchIn(tail)
}

internal fun verifyGuestResult(
    task: GuestTask,
    result: GuestOutput,
    expected: String,
    kernelLog: String = "",
    policySize: Long? = null,
    linkerConfig: GuestLinkerConfig.Evidence? = null,
): String? {
    if (task.trace) {
        val end = when {
            result.timedOut -> "超时，已终止"
            result.graphicsStopped -> "图形检查已提前结束"
            result.exitCode == 125 -> "已触发诊断进程限制或初始化失败"
            else -> "进程退出 ${result.exitCode}"
        }
        val detail = when {
            task == GuestTask.START_INIT && result.graphicsZygoteStopped ->
                "Zygote 已停止，init 拒绝重启，本轮无法继续启动桌面"
            task == GuestTask.START_INIT && result.graphicsStopped ->
                "图形进程退出，Zygote 已停止，两项服务均无法重启"
            task == GuestTask.SERVICE_MANAGER && "Binder driver '/dev/binder' could not be opened" in result.stderr ->
                "无法打开 Guest /dev/binder"
            task == GuestTask.SERVICE_MANAGER && "Check failed: selinux_status_open" in kernelLog ->
                "无法读取 Guest SELinux 状态"
            "Failed to set servicemanager ready property" in kernelLog ->
                "无法写入 servicemanager.ready 就绪属性"
            "Could not self register servicemanager" in kernelLog ->
                "servicemanager 自注册失败"
            task == GuestTask.START_INIT && "Failed to initialize property area" in kernelLog ->
                "系统属性区初始化失败"
            task == GuestTask.START_INIT && "Could not set execcon for 'u:r:vendor_init:s0'" in kernelLog ->
                "无法设置 Guest vendor_init 的 SELinux 执行上下文"
            task == GuestTask.START_INIT && lastManagerExit(kernelLog) != null ->
                "init 拉起的 servicemanager 已退出，未确认服务就绪"
            task == GuestTask.START_INIT && kernelLog.lineSequence().any {
                it.startsWith("<6>init: Command 'start servicemanager'") && "failed:" in it
            } -> "未能启动 servicemanager，详见启动日志"
            task == GuestTask.START_INIT && result.timedOut &&
                kernelLog.lineSequence().lastOrNull { it.startsWith("<6>init: processing action") }
                    ?.contains("(wait_for_coldboot_done)") == true -> "仍在等待 Guest 设备冷启动完成"
            task == GuestTask.START_INIT && result.timedOut && zygoteStartReached(kernelLog) ->
                "已处理 zygote-start 动作，未确认 Android 启动完成"
            task == GuestTask.START_INIT && result.timedOut && "service apexd not found" in kernelLog &&
                "<6>init: processing action (post-fs-data)" in kernelLog -> "已进入 post-fs-data，缺少 apexd 启动服务"
            task == GuestTask.START_INIT && result.timedOut &&
                kernelLog.lineSequence().lastOrNull { it.startsWith("<6>init: processing action") }
                    ?.contains("(post-fs-data)") == true &&
                kernelLog.lineSequence().any { it.startsWith("<6>init: Wait for property 'apexd.status=activated' took ") } ->
                "已越过 APEX 激活等待点，仍停在 post-fs-data"
            else -> kernelLog.lineSequence().lastOrNull { it.startsWith("<2>${task.label}: ") }
                ?.removePrefix("<2>${task.label}: ")?.take(150) ?: "未确认服务就绪"
        }
        return "$detail（$end）"
    }
    if (task == GuestTask.APEXD_BOOTSTRAP) {
        if (runtimeMounted(result, kernelLog)) return null
        // 独立任务的退出码无法证明激活，也不参与启动属性读回。
        val end = if (result.timedOut) "超时，已终止" else "退出码 ${result.exitCode}"
        val detail = kernelLog.lineSequence().lastOrNull {
            (it.startsWith("<2>") || it.startsWith("<3>")) && "apexd" in it
        }?.take(150) ?: if (result.timedOut && "Need to pre-allocate" in kernelLog &&
            "\"/dev/loop-control\"" in result.stderr && "OPENAVM_LOOP " !in result.stderr
        ) "未完成 Guest loop 设备预分配" else "未验证 APEX 激活"
        return "仅检查引导包（$end）$detail"
    }
    if (result.timedOut) return "超时，已终止"
    if (task == GuestTask.ART_VERSION) {
        val lines = (result.output + "\n" + result.stderr).lineSequence()
        return if (result.exitCode == 0 && lines.any { it.startsWith("ART version ") && it.length > 12 })
            null else "未读到原版 ART 版本（退出码 ${result.exitCode}）"
    }
    if (task == GuestTask.LINKERCONFIG) {
        if (result.exitCode == 0 && linkerConfig?.validBase == true) return null
        val detail = kernelLog.lineSequence().lastOrNull { "linkerconfig" in it }?.take(150)
            ?: linkerConfig?.log?.lineSequence()?.firstOrNull() ?: "未取得配置文件证据"
        return "未确认基础配置（退出码 ${result.exitCode}）$detail"
    }
    if (task == GuestTask.POLICY_CONFLICT) {
        if (result.exitCode == 255 && "neverallow check failed at /lookup.cil:" in result.stderr &&
            "allow at /conflict.cil:" in result.stderr
        ) return null
        return "未证实编译器拒绝冲突规则（退出码 ${result.exitCode}）"
    }
    if (task == GuestTask.POLICY_SAMPLE) {
        if (result.exitCode == 0 && policySize != null && policySize >= 20) return null
        return "未生成精简策略（退出码 ${result.exitCode}）${result.stderr.trim().takeLast(160)}"
    }
    if (task == GuestTask.COMPILE_POLICY && result.exitCode != 0) {
        val cause = result.stderr.lineSequence().firstOrNull { it.startsWith("Failed to ") }
            ?: result.stderr.trim().takeLast(200)
        return "退出码 ${result.exitCode} · ${cause.take(200)}"
    }
    val reason = when {
        result.exitCode != 0 -> "退出码 ${result.exitCode}"
        task == GuestTask.COMPILE_POLICY -> {
            if (policySize != null && policySize >= 1024) return null
            return "未生成有效的 policydb 文件头"
        }
        task == GuestTask.MOUNT_PROBE -> {
            if (result.output.trimEnd() == "OPENAVM_MOUNT_PROBE_OK") return null
            return "未收到挂载测试的完整结果"
        }
        task == GuestTask.READ_BUILD -> {
            val digest = MessageDigest.getInstance("SHA-256").digest(result.output.toByteArray())
            if (digest.joinToString("") { "%02x".format(it) } == expected) return null
            "build.prop 哈希不符"
        }
        task == GuestTask.READ_FINGERPRINT -> {
            if (expected.isNotBlank() && result.output.removeSuffix("\n") == expected) return null
            return "未读回 GSI 系统指纹"
        }
        else -> {
            if (result.output.contains("/system/lib64/libbase.so") &&
                result.output.contains("/system/lib64/bootstrap/libc.so")) return null
            "无法确认 init 的库路径"
        }
    }
    return "$reason ${result.stderr.ifBlank { result.output }.take(200)}".trim()
}
