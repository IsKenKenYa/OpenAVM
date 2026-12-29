package org.openavm.userspace

import android.content.Context
import android.content.pm.ApplicationInfo
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal const val GRALLOC_ASSET = "openavm-gralloc-probe"
internal const val GRALLOC_LIBS = "probes/minigbm/lib64"
private const val BUNDLE = "openavm-minigbm"

// Cuttlefish 17174557. Standalone probes use a separate copy from the init service.
internal val grallocLibraries = mapOf(
    "libminigbm_gralloc.so" to (135_064 to "288e8b73a53f6ad0b8b2ef11f77567e6ae37d67c07c05cc57f1815d1efbec239"),
    "libdrm.so" to (133_744 to "eb6434bcea01fbb467e050ca89c6dd6b7eb67fc10e04bdb94f71d2da042bd9f7"),
)

private fun verifiedGrallocBytes(name: String, input: InputStream, expected: Pair<Int, String>): ByteArray {
    val (size, hash) = expected
    val bytes = input.readNBytes(size + 1)
    check(bytes.size == size && MessageDigest.getInstance("SHA-256").digest(bytes).toHexString() == hash) {
        "Guest minigbm 库长度或摘要不符 · $name"
    }
    return bytes
}

internal fun grallocBundleBytes(
    assets: String, expected: Map<String, Pair<Int, String>>, names: Set<String>, open: (String) -> InputStream,
): Map<String, ByteArray> {
    check(names == expected.keys) { "Guest minigbm 资产缺失或含额外文件" }
    return expected.mapValues { (name, pin) ->
        open("$assets/$name").use { verifiedGrallocBytes(name, it, pin) }
    }
}

internal fun installGuestGralloc(root: File, names: Set<String>, open: (String) -> InputStream): Boolean {
    if (names.isEmpty()) return false
    check(root.canonicalFile == root && Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
    val files = grallocBundleBytes(GRALLOC_LIBS, grallocLibraries, names, open)
    val bundle = Files.createDirectory(root.toPath().resolve(BUNDLE))
    val libs = Files.createDirectory(bundle.resolve("lib64"))
    for ((name, bytes) in files) {
        val path = Files.write(libs.resolve(name), bytes, CREATE_NEW)
        Os.chmod(path.toString(), OsConstants.S_IRUSR)
    }
    return true
}

private fun grallocRoot(context: Context, root: File, runId: String): File {
    check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
    return validateGuestRoot(context.noBackupFilesDir, root).also { check(it.name == "openavm-b-$runId") }
}

internal suspend fun stageGuestGralloc(context: Context, root: File, runId: String): Boolean =
    withContext(Dispatchers.IO) {
        val directory = grallocRoot(context, root, runId)
        val names = context.assets.list(GRALLOC_LIBS).orEmpty().toSet()
        installGuestGralloc(directory, names) { context.assets.open(it) }
    }

// Re-check the exact input set after init has stopped, before starting the probe.
internal fun verifyStagedGralloc(root: File) {
    val bundle = root.resolve(BUNDLE)
    val libs = bundle.resolve("lib64")
    check(Files.isDirectory(bundle.toPath(), NOFOLLOW_LINKS) && bundle.list()?.singleOrNull() == "lib64" &&
        Files.isDirectory(libs.toPath(), NOFOLLOW_LINKS) && libs.list()?.toSet() == grallocLibraries.keys) {
        "Guest minigbm 暂存目录失效"
    }
    for (name in grallocLibraries.keys) {
        val path = libs.resolve(name).toPath()
        check(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Guest minigbm 文件失效 · $name" }
        Files.newInputStream(path, NOFOLLOW_LINKS).use { verifiedGrallocBytes(name, it, grallocLibraries.getValue(name)) }
    }
}

internal enum class GrallocReport(private val detail: String) {
    OK("4×4 缓冲区导出、重新导入及再次导出后双向像素匹配，未验证系统图形服务或显示"),
    LOAD("加载 minigbm 失败"),
    ABI("minigbm 接口不匹配"),
    OPEN("打开 Guest 设备失败"),
    DRIVER("初始化驱动失败"),
    BACKEND("后端不匹配"),
    CREATE("创建缓冲区失败"),
    LAYOUT("缓冲区布局不符"),
    EXPORT("导出缓冲区失败"),
    IMPORT("导入缓冲区失败"),
    REEXPORT("再次导出缓冲区失败"),
    MAP("映射缓冲区失败"),
    MISMATCH("像素回读不符"),
    CLEANUP("资源清理失败");

    val passed get() = this == OK
    fun description() = "Guest Gralloc 独立检查 · $detail"
}

internal fun guestGrallocReport(result: GuestOutput): GrallocReport? {
    if (result.timedOut || result.exitCode != 0 || result.graphicsStopped || TRUNCATED_EVIDENCE in result.stderr) return null
    return GrallocReport.entries.singleOrNull { result.output == "OPENAVM_GRALLOC_V1 result=${it.name.lowercase()}\n" }
}

/** Never reuse init-created paths or follow a redirected parent during cleanup. */
internal inline fun <T> withGrallocCard(root: File, run: (File) -> T): T {
    val dev = root.toPath().resolve("dev")
    check(root.canonicalFile == root && Files.isDirectory(dev, NOFOLLOW_LINKS)) { "Guest dev 目录无效" }
    val dri = Files.createDirectory(dev.resolve("dri"))
    val card = Files.createFile(dri.resolve("card0"))
    try {
        return run(card.toFile())
    } finally {
        check(root.canonicalFile == root && Files.isDirectory(dev, NOFOLLOW_LINKS) &&
            Files.isDirectory(dri, NOFOLLOW_LINKS)) { "Guest dri 目录已变更" }
        Files.delete(card)
        Files.delete(dri)
    }
}

internal suspend fun checkGuestGralloc(
    context: Context, root: File, runId: String, activated: GuestActivatedApex,
): GrallocReport? = withContext(Dispatchers.IO) {
    val directory = grallocRoot(context, root, runId)
    val log = File(context.cacheDir, "guest-GRALLOC.log")
    if (!copyProbe(context, directory, GRALLOC_ASSET)) {
        log.writeText("run=$runId missing debug asset\n")
        return@withContext null
    }
    verifyStagedGralloc(directory)
    val args = activated.grallocArguments(directory)
    check(args.take(2) == listOf("--no-dev", "--no-proc") && args.takeLast(2) == listOf(directory.path, "/$GRALLOC_ASSET"))
    val runner = context.applicationInfo.runnerPrefix() + "libopenavm_runner.so"
    val command = ProcessBuilder(listOf("/system/bin/linker64", runner) + args).directory(directory)
    command.environment().clear()
    command.environment()["TMPDIR"] = directory.path
    val result = withGrallocCard(directory) { card ->
        val mode = OsConstants.S_IRUSR or OsConstants.S_IWUSR
        Os.chmod(card.path, mode)
        val st = Os.lstat(card.path)
        check(st.st_uid == context.applicationInfo.uid && st.st_nlink == 1L && st.st_size == 0L &&
            st.st_mode == (OsConstants.S_IFREG or mode)) { "Guest DRM 标记失效" }
        currentCoroutineContext().ensureActive()
        collectGuestOutput(command.start(), 12_000L)
    }
    val report = guestGrallocReport(result)
    log.writeText(buildString {
        appendLine("run=$runId valid=${report != null} exit=${result.exitCode} timeout=${result.timedOut}")
        if (report != null) append(result.output)
    })
    report
}
