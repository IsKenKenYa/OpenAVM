package org.openavm.userspace

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.StatFs
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val STAGED = "OPENAVM_APEX_STAGE_V1 packages=44 added=38"
private const val STAGE_TIMEOUT_MS = 180_000L

internal fun fullApexStageSucceeded(result: GuestOutput): Boolean =
    !result.timedOut && result.exitCode == 0 &&
        result.output.lineSequence().filter { it.startsWith("OPENAVM_") }.singleOrNull() == STAGED

internal fun stageApexArguments(apk: String, root: File, runId: String, includeGraphics: Boolean = false,
                               prefix: String = "$apk!/lib/arm64-v8a/"): List<String> {
    require(UUID.fromString(runId).toString() == runId && root.name == "openavm-b-$runId")
    val operation = if (includeGraphics) "--stage-apex-graphics" else "--stage-apex"
    return listOf("/system/bin/linker64", "${prefix}libopenavm_gsi_probe.so", operation, runId)
}

/** Debug only. AppOS verifies the pinned image again before providing the remaining trees.
 * The process and its store belong to this run and must be gone before starting init. */
internal suspend fun stageAllGuestApex(context: Context, image: File, root: File, runId: String, includeGraphics: Boolean) =
    withContext(Dispatchers.IO) {
        check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val directory = validateGuestRoot(context.noBackupFilesDir, root)
        val parent = context.dataDir.canonicalFile
        val expected = File(parent, "files/images/system-gsi.img")
        check(directory.parentFile == File(parent, "no_backup") &&
            image.canonicalFile == expected && Files.isRegularFile(expected.toPath(), NOFOLLOW_LINKS)) {
            "全量 APEX 需要本应用通过系统文件选择器导入的镜像"
        }
        // Only count immediately available bytes. This check must not evict caches.
        check(StatFs(directory.path).availableBytes >= 5L * 1024 * 1024 * 1024) { "全量 APEX 暂存需要至少 5 GiB 可用空间" }
        val catalog = loadApexCatalog(context)
        val command = ProcessBuilder(stageApexArguments(context.applicationInfo.sourceDir, directory, runId,
            includeGraphics, context.applicationInfo.runnerPrefix()))
            .directory(parent)
        command.environment().clear()
        currentCoroutineContext().ensureActive()
        val started = TimeSource.Monotonic.markNow()
        val result = collectGuestOutput(command.start(), STAGE_TIMEOUT_MS)
        val elapsed = started.elapsedNow().inWholeMilliseconds
        val valid = fullApexStageSucceeded(result)
        File(context.cacheDir, "guest-APEX_STAGE.log").writeText(
            "run=$runId valid=$valid exit=${result.exitCode} timeout=${result.timedOut} elapsedMs=$elapsed graphics=$includeGraphics\n" +
                result.output + "\n" + result.stderr,
        )
        check(valid) {
            if (result.timedOut) "AppOS 全量 APEX 暂存超时，已停止本轮启动检查"
            else "AppOS 全量 APEX 校验或暂存失败，详见 guest-APEX_STAGE.log"
        }
        catalog
    }

// Full activation logs can exceed the former 96 KiB window. Fail on a truncated
// transcript rather than silently dropping a later error or a service exit.
internal fun readGuestKernelLog(input: InputStream): String {
    val limit = 256 * 1024
    val bytes = input.readNBytes(limit + 1)
    check(bytes.size <= limit) { "Guest 启动日志超过 256 KiB，无法确认完整结果" }
    return String(bytes, Charsets.UTF_8)
}
