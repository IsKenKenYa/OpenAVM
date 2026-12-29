package org.openavm.userspace

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class GuestTask(val label: String, val trace: Boolean = false) {
    READ_BUILD("Toybox"),
    LINK_INIT("init 依赖"),
    MOUNT_PROBE("挂载通知"),
    APEXD_BOOTSTRAP("独立 apexd --bootstrap"),
    START_INIT("init", true),
    READ_FINGERPRINT("getprop"),
    SERVICE_MANAGER("servicemanager", true),
    LINKERCONFIG("独立 linkerconfig"),
    ART_VERSION("独立 ART 版本"),
    POLICY_SAMPLE("策略编译样例"),
    POLICY_CONFLICT("策略冲突样例"),
    COMPILE_POLICY("平台策略编译");

    val policySample get() = this == POLICY_SAMPLE || this == POLICY_CONFLICT
    val compiler get() = policySample || this == COMPILE_POLICY
}

internal data class GuestOutput(
    val exitCode: Int, val output: String, val timedOut: Boolean, val stderr: String = "",
    val graphicsStopped: Boolean = false,
    val graphicsZygoteStopped: Boolean = false,
    val pipeIncomplete: Boolean = false,
)

private const val MAX_OUTPUT = 64 * 1024
private const val MAX_EVIDENCE = 512
internal const val TRUNCATED_EVIDENCE = "OPENAVM_TRUNCATED"
private const val EXECUTION_TIMEOUT_MS = 20_000L
private const val PIPE_CLEANUP_MS = 2_000L
internal fun guestTimeoutMs(task: GuestTask, managedApex: Boolean) = when (task) {
    GuestTask.COMPILE_POLICY -> GuestPolicy.MAX_MINUTES * 60_000L
    GuestTask.SERVICE_MANAGER -> 5_000L
    GuestTask.APEXD_BOOTSTRAP, GuestTask.ART_VERSION -> 8_000L
    // The debug GSI includes the original class and resource preload. The
    // caller monitors thermal status and cancels this managed tree on exit.
    GuestTask.START_INIT -> if (managedApex) 240_000L else EXECUTION_TIMEOUT_MS
    else -> EXECUTION_TIMEOUT_MS
}

private val ROOT_NAME = Regex("openavm-b-[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}", RegexOption.IGNORE_CASE)

/** 仅处理已核对镜像并按清单准备的诊断目录。解释器来自 APK，应用 UID 和权限不变。 */
internal object GuestProcess {
    suspend fun run(
        context: Context, root: File, task: GuestTask, allowTransitions: Boolean = false,
        managedApex: Boolean = false, activated: GuestActivatedApex? = null,
        graphicsCheck: Boolean = false, allocatorPolicy: Boolean = false,
        composerPolicy: Boolean = false,
    ): GuestOutput = withContext(Dispatchers.IO) {
        val guestRoot = validateGuestRoot(context.noBackupFilesDir, root)
        // Bionic 支持直接从 APK 映射按页对齐、未压缩的 PIE。程序路径不来自镜像。
        val runner = context.applicationInfo.runnerPrefix() + "libopenavm_runner.so"
        require(!managedApex || allowTransitions)
        require(!graphicsCheck || (managedApex && task == GuestTask.START_INIT))
        require(!allocatorPolicy || graphicsCheck || task == GuestTask.COMPILE_POLICY)
        require(!composerPolicy || allocatorPolicy)
        val mounts = activated?.arguments(guestRoot, task).orEmpty()
        val builder = ProcessBuilder(listOf("/system/bin/linker64", runner) + guestArguments(
            guestRoot, task, managedApex, mounts, allocatorPolicy && task.compiler, composerPolicy && task.compiler))
            .directory(guestRoot)
        builder.environment().clear()
        // 上游解释器用此目录承载模拟 tmpfs。无需宿主 mount 权限。
        builder.environment()["TMPDIR"] = guestRoot.path
        currentCoroutineContext().ensureActive()
        val timeout = guestTimeoutMs(task, managedApex)
        if (task == GuestTask.START_INIT) {
            val runtime = File(guestRoot, if (managedApex) "openavm-runtime-payload/content" else "apex/com.android.runtime")
            check(runtime.canonicalFile == runtime && runtime.isDirectory) { "Runtime 暂存目录已失效" }
            if (managedApex) {
                val rc = File(guestRoot, "system/etc/init/openavm-apexd.rc")
                check(rc.canonicalFile == rc && rc.isFile) { "缺少已核对的 apexd 服务定义" }
            }
        }
        if (task == GuestTask.APEXD_BOOTSTRAP) {
            // apexd 必须从空的 /apex 开始。不能将 init 预置的 Runtime 文件当作激活产物。
            Files.createDirectory(guestRoot.toPath().resolve("openavm-bootstrap-apex"))
        }
        if (task == GuestTask.ART_VERSION) {
            for (dir in artPaths.values) {
                val tree = File(guestRoot, "openavm-runtime-payload/$dir")
                check(tree.isDirectory && tree.canonicalFile == tree) { "ART 诊断目录失效" }
            }
        }
        if (allowTransitions) {
            require(task == GuestTask.START_INIT || task == GuestTask.SERVICE_MANAGER)
            if (allocatorPolicy) builder.environment()["OPENAVM_ALLOCATOR_POLICY"] = if (composerPolicy) "composer" else "1"
            check(GuestPolicy.restoreVerified(context.cacheDir, guestRoot, allocatorPolicy, composerPolicy)) {
                "Guest 策略缓存已变更"
            }
            builder.environment()["OPENAVM_GUEST_POLICY"] = "1"
        }
        try {
            var zygoteStopped = false
            val stopped: (() -> Boolean)? = if (!graphicsCheck) null else {
                val log = guestRoot.resolve("dev/kmsg").toPath()
                val check = {
                    Files.newInputStream(log, java.nio.file.LinkOption.NOFOLLOW_LINKS).use {
                        val kernel = readGuestKernelLog(it)
                        zygoteStopped = graphicsZygoteExhausted(kernel)
                        zygoteStopped || graphicsBudgetExhausted(kernel)
                    }
                }
                check
            }
            val result = collectGuestOutput(builder.start(), timeout, graphicsStopped = stopped)
            if (result.graphicsStopped && zygoteStopped) result.copy(graphicsZygoteStopped = true) else result
        } finally {
            if (allowTransitions) Files.deleteIfExists(File(guestRoot, GuestPolicy.FILE).toPath())
        }
    }
}

internal fun validateGuestRoot(cacheDir: File, root: File): File {
    val cache = cacheDir.canonicalFile
    require(ROOT_NAME.matches(root.name) && root.parentFile?.canonicalFile == cache) {
        "无效的 Guest 诊断目录"
    }
    val canonical = root.canonicalFile
    require(canonical == File(cache, root.name) && canonical.isDirectory) {
        "Guest 诊断目录已失效或被重定向"
    }
    return canonical
}

internal fun deleteGuestRoot(cacheDir: File, root: File) {
    // init 会创建链接。遍历时不跟随链接，清理范围限定在本次新建的目录。
    Files.walkFileTree(validateGuestRoot(cacheDir, root).toPath(), object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            Files.delete(file)
            return FileVisitResult.CONTINUE
        }
        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
            if (exc != null) throw exc
            Files.delete(dir)
            return FileVisitResult.CONTINUE
        }
    })
}

private val artPaths = mapOf(
    "com.android.runtime" to "content",
    "com.android.art" to "com.android.art",
    "com.android.i18n" to "com.android.i18n",
    "com.android.tzdata" to "com.android.tzdata",
    "com.android.os.statsd" to "com.android.os.statsd",
)

internal fun guestArguments(
    root: File, task: GuestTask, managedApex: Boolean = false, mounts: List<String> = emptyList(),
    compileAllocator: Boolean = false, compileComposer: Boolean = false,
): List<String> = buildList {
    require(!compileAllocator || task == GuestTask.COMPILE_POLICY)
    require(!compileComposer || compileAllocator)
    require(!managedApex || task == GuestTask.START_INIT)
    addAll(listOf("--no-dev", "--no-proc"))
    require(mounts.isEmpty() || task == GuestTask.LINKERCONFIG || task == GuestTask.ART_VERSION)
    addAll(mounts)
    // 只把标准空设备提供给 init 的标准流，不暴露宿主 Binder、kmsg 或整个 proc、sys。
    if (task.trace) addAll(listOf("--strace-full", "--bind", "/dev/null:/dev/null"))
    // 托管模式由 init 的子服务从空 tmpfs 开始挂载并写出清单，不预置任何模块。
    if (!managedApex && task == GuestTask.START_INIT) {
        addAll(listOf("--bind", "${root.path}/apex/com.android.runtime:/apex/com.android.runtime:ro"))
    }
    if (task == GuestTask.LINKERCONFIG || task == GuestTask.APEXD_BOOTSTRAP) add("--strace-full")
    if (task == GuestTask.APEXD_BOOTSTRAP) {
        addAll(listOf("--bind", "${root.path}/openavm-bootstrap-apex:/apex"))
    }
    if (task == GuestTask.ART_VERSION) {
        // 仅验证已核对镜像的原始 ARM64 ART 和库，不加载外部 DEX 或运行应用。
        if (mounts.isEmpty()) for ((module, dir) in artPaths) addAll(listOf(
            "--bind", "${root.path}/openavm-runtime-payload/$dir:/apex/$module:ro",
        ))
        addAll(listOf("-E", "ANDROID_ROOT=/system", "-E", "ANDROID_ART_ROOT=/apex/com.android.art",
            "-E", "ANDROID_DATA=/data", "-E", "ANDROID_I18N_ROOT=/apex/com.android.i18n",
            "-E", "ANDROID_TZDATA_ROOT=/apex/com.android.tzdata"))
    }
    // 仅加速固定样本里的策略编译器。构建时禁用可读写执行的单一映射。
    if (task.compiler) add("--jit")
    // init 在 Guest 内检查属性区所有者。只启用上游的虚拟身份，宿主保持应用 UID。
    if (task == GuestTask.SERVICE_MANAGER) add("--fake-id=1000:1000")
    val runtime = task == GuestTask.READ_BUILD || task == GuestTask.READ_FINGERPRINT ||
        task == GuestTask.MOUNT_PROBE || task == GuestTask.LINKERCONFIG
    if (task == GuestTask.START_INIT || task == GuestTask.APEXD_BOOTSTRAP ||
        (runtime && task != GuestTask.READ_BUILD)
    ) add("--fake-id=0:0")
    add("-E")
    add(when {
        task == GuestTask.ART_VERSION -> "LD_LIBRARY_PATH=/apex/com.android.art/lib64:" +
            "/apex/com.android.i18n/lib64:/apex/com.android.os.statsd/lib64:/system/lib64"
        runtime -> "LD_LIBRARY_PATH=/system/lib64"
        else -> "LD_LIBRARY_PATH=/system/lib64/bootstrap:/system/lib64"
    })
    add(root.path)
    when (task) {
        GuestTask.READ_BUILD -> addAll(listOf("/system/bin/toybox", "cat", "/system/build.prop"))
        GuestTask.LINK_INIT -> addAll(listOf("/system/bin/bootstrap/linker64", "--list", "/system/bin/init"))
        GuestTask.MOUNT_PROBE -> add("/openavm-mount-probe")
        GuestTask.START_INIT -> addAll(listOf("/system/bin/init", "second_stage"))
        GuestTask.READ_FINGERPRINT -> addAll(listOf("/system/bin/getprop", "ro.build.fingerprint"))
        GuestTask.SERVICE_MANAGER -> add("/system/bin/servicemanager")
        GuestTask.ART_VERSION -> addAll(listOf("/apex/com.android.art/bin/dalvikvm64", "-showversion"))
        GuestTask.APEXD_BOOTSTRAP -> addAll(listOf("/system/bin/apexd", "--bootstrap"))
        GuestTask.LINKERCONFIG -> addAll(
            listOf("/apex/com.android.runtime/bin/linkerconfig", "--target", "/${GuestLinkerConfig.TARGET}"),
        )
        GuestTask.POLICY_SAMPLE, GuestTask.POLICY_CONFLICT -> {
            addAll(listOf(
                "/system/bin/secilc", "-M", "true", "-c", GuestPolicy.VERSION.toString(), "/lookup.cil",
            ))
            if (task == GuestTask.POLICY_CONFLICT) add("/conflict.cil")
            addAll(listOf("-o", "/${task.name}.policy", "-f", "/${task.name}.contexts"))
        }
        GuestTask.COMPILE_POLICY -> addAll(
            // 默认仅编译平台。图形附加策略不使用需要版本映射的 Vendor 属性。
            listOf(
                "/system/bin/secilc", "-v", "-v", "-m", "-M", "true", "-G", "-c", GuestPolicy.VERSION.toString(),
                "/system/etc/selinux/plat_sepolicy.cil",
                "/system_ext/etc/selinux/system_ext_sepolicy.cil",
                "/product/etc/selinux/product_sepolicy.cil",
            ) + listOfNotNull(
                "/${GuestPolicy.ALLOCATOR_CIL}".takeIf { compileAllocator },
                "/${GuestPolicy.COMPOSER_CIL}".takeIf { compileComposer },
            ) + listOf(
                "-o", "/${GuestPolicy.FILE}", "-f", "/openavm-file-contexts",
            ),
        )
    }
}

// Some Process implementations can block in close/destroy even after interrupt.
// Only the wait is a child of the deadline. Failure to reap is always fatal.
private suspend fun CoroutineScope.cleanupIo(block: () -> Unit): Boolean = withContext(NonCancellable) {
    val result = this@cleanupIo.async { runInterruptible { block() } }
    withTimeoutOrNull(PIPE_CLEANUP_MS) { result.await() } != null
}

// strace 会覆盖最早的 exec。保留固定格式的解释器回执，记录数量受派生预算限制。
internal val execRecord = Regex("""(?m)^OPENAVM_EXEC pid=([1-9]\d{0,8}) context=u:r:(vendor_init|ueventd|servicemanager|casefolding_remover|linkerconfig|apexd|keystore|hal_keymint_system|system_suspend|surfaceflinger|hal_graphics_allocator_default|hal_graphics_composer_default|derive_sdk|derive_classpath|art_boot|odsign|odrefresh|zygote):s0 secure=1$""")
internal val binderEvent = Regex("""(?m)^OPENAVM_UEVENT pid=([1-9]\d{0,8}) device=binder bytes=120$""")
internal val serverRecord = Regex(
    """OPENAVM_SERVER pid=([1-9]\d{0,8}) parent=([1-9]\d{0,8}) event=(forked|startup|domain|library|exit)""",
)
private val evidenceRecord = Regex(
    """(?m)^OPENAVM_(?:(?:EXEC|UEVENT|POLICY|BINDER|ACCESS|PEER|SECURITY|LOOP|APEX|IPC|KEYSTORE|ODSIGN|ZYGOTE|SERVER|FLINGER|ALLOCATOR|COMPOSER|DRM) [a-zA-Z0-9_.:= -]{1,180}""" +
        """|LABEL pid=[1-9]\d{0,8} path=/data/(?:misc(?:/keystore|/odsign(?:/metrics)?)?|system(?:/environ)?) op=(?:create|read) result=-?\d{1,5})$""",
)

internal suspend fun collectGuestOutput(
    process: Process,
    timeoutMs: Long = EXECUTION_TIMEOUT_MS,
    nativeInit: Boolean = false,
    nativeStop: (() -> Boolean)? = null,
    graphicsStopped: (() -> Boolean)? = null,
): GuestOutput {
    // A descendant can hold a pipe open after waitFor. Keep blocking platform
    // calls outside the caller's job and freeze output before closing the pipes.
    val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    var reaped = false
    suspend fun terminateGuest() {
        if (reaped) return
        val finished = io.cleanupIo {
            if (process.isAlive) {
                process.destroyForcibly()
                if (!process.waitFor(PIPE_CLEANUP_MS, TimeUnit.MILLISECONDS)) {
                    throw IOException("无法确认 Guest 诊断进程已终止")
                }
            }
        }
        if (!finished) throw IOException("终止 Guest 诊断进程超时")
        reaped = true
    }
    val stdout = process.inputStream
    val stderr = process.errorStream
    val outputLock = Any()
    var frozen = false
    var closeAttempted = false
    suspend fun closePipes(): Boolean {
        synchronized(outputLock) { frozen = true }
        closeAttempted = true
        return io.cleanupIo { stdout.use { stderr.close() } }
    }
    try {
        process.outputStream.close()
        // Long graphics checks now observe allocator, composer and SF transactions
        // before Zygote and system_server. Expand only the filtered ASCII stream.
        val recordLimit = if (graphicsStopped != null) 2048 else MAX_EVIDENCE
        val byteLimit = if (graphicsStopped != null) 188 * 1024 else 60 * 1024
        val records = mutableListOf<String>()
        var recordBytes = 0
        var truncated = false
        // APEX work can displace the last events of an early Keystore exit.
        // In discarded windows retain only the syscall name and errno. Never
        // persist its paths, arguments, buffer contents or successful values.
        var keystorePrefix: String? = null
        var zygotePrefix: String? = null
        var serverPrefix: String? = null
        var serverForkSeen = false
        val lastCalls = ArrayDeque<String>()
        val zygoteCalls = ArrayDeque<String>()
        val serverCalls = ArrayDeque<String>()
        val callName = Regex("""[a-z][a-z0-9_]{0,27}""")
        val errno = Regex("""\) = -1 (?:errno (\d{1,4})|(E[A-Z0-9_]{1,19}))(?: \([^()\r\n]*\))?$""")
        // 只从将要丢弃的字节中取回执，避免窗口重叠造成重复挂载。真实的重复事件必须保留。
        fun keepRecords(previous: ByteArray, minimum: Int): Int {
            if (minimum <= 0) return 0
            // 回执长度有界。超长的普通 strace 行无需一直等到换行。
            val cut = (minimum - 1 until minOf(previous.size, minimum + 224))
                .firstOrNull { previous[it] == '\n'.code.toByte() }?.plus(1) ?: minimum
            if (!truncated) {
                val window = String(previous, 0, cut, Charsets.UTF_8).substringBeforeLast('\n', "")
                val evidence = if (nativeInit) AppOsRuntime.bootRecord else evidenceRecord
                for (match in evidence.findAll(window)) {
                    val line = match.value
                    val kind = line.substringBefore(' ')
                    // 丢弃预读、空闲设备查询和已存在设备的重复预分配，保留配置及挂载的真实失败。
                    if (kind == "OPENAVM_LOOP" && ("cmd=1262 " in line || "cmd=4c82 " in line ||
                        line.endsWith(" cmd=4c80 result=-17"))
                    ) continue
                    if ((kind == "OPENAVM_PEER" || kind == "OPENAVM_SECURITY") &&
                        records.count { it.startsWith("$kind ") } >= 8
                    ) continue
                    if (records.size >= recordLimit || recordBytes + line.length + 1 > byteLimit) {
                        truncated = true
                        break
                    }
                    records.add(line)
                    recordBytes += line.length + 1
                }
                // 逐行按时间绑定 PID，避免混入同一个窗口中派生前或退出后的调用。
                if (keystorePrefix == null && zygotePrefix == null && "OPENAVM_EXEC " !in window) return cut
                for (entry in window.lineSequence()) {
                    if (entry.startsWith("OPENAVM_EXEC ")) {
                        val (pid, domain) = execRecord.matchEntire(entry)?.destructured ?: continue
                        if (domain == "zygote") {
                            zygoteCalls.clear()
                            zygotePrefix = "$pid "
                            serverPrefix = null
                        } else if (domain == "keystore") {
                            lastCalls.clear()
                            keystorePrefix = "$pid "
                        }
                        continue
                    }
                    if (entry.startsWith("OPENAVM_SERVER ")) {
                        val (child, parent, event) = serverRecord.matchEntire(entry)?.destructured ?: continue
                        if (event == "forked") {
                            serverCalls.clear()
                            serverPrefix = if (!serverForkSeen && zygotePrefix == "$parent " &&
                                child != parent && keystorePrefix != "$child "
                            ) "$child " else null
                            serverForkSeen = true
                        } else if (event == "exit" && serverPrefix == "$child " && zygotePrefix == "$parent ") {
                            serverPrefix = null
                        }
                        continue
                    }
                    val prefix = keystorePrefix
                    val zygote = zygotePrefix
                    val server = serverPrefix
                    val calls = when {
                        zygote != null && entry.startsWith(zygote) -> zygoteCalls
                        prefix != null && entry.startsWith(prefix) -> lastCalls
                        server != null && entry.startsWith(server) -> serverCalls
                        else -> continue
                    }
                    val name = entry.substringAfter(' ').substringBefore('(', "")
                    if (!callName.matches(name)) continue
                    val error = errno.find(entry)?.let { match ->
                        match.groups[1]?.let { "-" + it.value } ?: match.groupValues[2]
                    }
                    if (calls !== lastCalls && error == null && (name == "mprotect" || name == "clock_gettime" ||
                        name == "futex" || name == "writev")
                    ) continue
                    if (calls.size == 24) calls.removeFirst()
                    calls.addLast(if (error == null) name else "$name($error)")
                }
            }
            return cut
        }
        fun drain(stream: InputStream, bytes: ByteArrayOutputStream, tail: Boolean) = io.async {
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            try {
                while (true) {
                    val count = runInterruptible { stream.read(buffer) }
                    if (count < 0) break
                    synchronized(outputLock) {
                        if (frozen) return@async null
                        // stdout 保留开头用于摘要校验，stderr 滚动保留最后的启动错误。
                        if (tail && count > MAX_OUTPUT - bytes.size()) {
                            val previous = bytes.toByteArray()
                            val cut = keepRecords(previous, previous.size / 2)
                            bytes.reset()
                            bytes.write(previous, cut, previous.size - cut)
                        }
                        bytes.write(buffer, 0, minOf(count, MAX_OUTPUT - bytes.size()))
                    }
                }
                null
            } catch (error: IOException) {
                error
            }
        }
        val bytes = ByteArrayOutputStream()
        val errors = ByteArrayOutputStream()
        val reader = drain(stdout, bytes, tail = false)
        val errReader = drain(stderr, errors, tail = true)
        // Android 的带超时 waitFor 会轮询。阻塞等待由协程作超时和取消，不拖慢短命令。
        val completion = withTimeoutOrNull(timeoutMs) {
            runInterruptible(Dispatchers.IO) {
                if (nativeInit && nativeStop != null) {
                    while (!process.waitFor(750, TimeUnit.MILLISECONDS)) {
                        if (nativeStop()) return@runInterruptible false
                    }
                } else if (graphicsStopped == null) {
                    process.waitFor()
                } else {
                    // In this one-shot mode, a rejected restart after the
                    // only Zygote died also precludes an interactive desktop.
                    while (!process.waitFor(2, TimeUnit.SECONDS)) {
                        if (graphicsStopped()) return@runInterruptible false
                    }
                }
                true
            }
        }
        val exited = completion == true
        reaped = exited
        if (!exited) terminateGuest()
        val readErrors = withTimeoutOrNull(PIPE_CLEANUP_MS) { listOfNotNull(reader.await(), errReader.await()) }
        val closed = closePipes()
        val incomplete = readErrors == null || !closed
        // 强制终止时平台可能一并关闭管道，保留已读取的诊断内容。
        if (exited) readErrors?.firstOrNull()?.let { throw it }
        // ASCII 回执之外另留 4 KiB 给截断标记及三个进程各 24 个调用摘要。
        val diagnostic = buildString {
            records.forEach { appendLine(it) }
            // On a native boot report, keep earlier, complete milestones
            // distinct from an incomplete tail after init has already exited.
            if (truncated || (incomplete && !nativeInit)) appendLine(TRUNCATED_EVIDENCE)
            if (incomplete) appendLine("Guest pipe cleanup timed out")
            if (lastCalls.isNotEmpty()) appendLine("keystore syscall tail " + lastCalls.joinToString(" "))
            if (zygoteCalls.isNotEmpty()) appendLine("zygote syscall tail " + zygoteCalls.joinToString(" "))
            if (serverCalls.isNotEmpty()) appendLine("system_server syscall tail " + serverCalls.joinToString(" "))
            append(errors.toString("UTF-8"))
        }
        return GuestOutput(process.exitValue(), bytes.toString("UTF-8"), completion == null || (incomplete && !nativeInit),
            diagnostic, graphicsStopped = !nativeInit && completion == false, pipeIncomplete = incomplete)
    } finally {
        try {
            try {
                terminateGuest()
            } finally {
                if (!closeAttempted && !closePipes()) throw IOException("关闭 Guest 诊断管道超时")
            }
        } finally {
            io.cancel()
        }
    }
}
