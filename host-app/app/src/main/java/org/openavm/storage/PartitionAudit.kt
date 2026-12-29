// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.storage

import android.content.Context
import android.content.pm.ApplicationInfo
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.openavm.BuildConfig
import org.openavm.userspace.GuestOutput
import org.openavm.userspace.collectGuestOutput

private const val GIB = 1L shl 30
private const val TIMEOUT_MS = 15 * 60_000L

internal fun auditLimit(available: Long): Long {
    require(available >= 2 * GIB + GIB / 2) { "检查系统文件至少需要 2.5 GiB 可用空间。" }
    return minOf(available - 2 * GIB, 16 * GIB)
}

internal data class PartitionAudit(
    val partitions: Int, val erofs: Int, val entries: Int, val apex: Int, val pending: Int, val api: Int,
    val policy: Boolean, val vintf: Boolean,
) {
    fun describe(): String {
        fun found(value: Boolean) = if (value) "已找到" else "未找到"
        return "已检查 $partitions 个分区 · EROFS $erofs 个，ext4 ${partitions - erofs} 个\n" +
            "Android API $api · $entries 个文件系统条目\n" +
            "APEX 已展开 $apex 个，未选定 $pending 个候选文件。\n" +
            "平台 SELinux 策略${found(policy)}，框架 VINTF 清单${found(vintf)}。\n" +
            "检查结果仅说明镜像内容，未验证厂商签名和启动兼容性。"
    }
}

private val receipt = Regex(
    """OPENAVM_PARTITIONS_V1 partitions=([1-9]) erofs=([0-9]) entries=([1-9][0-9]{0,8}) """ +
        """apex=(0|[1-9][0-9]{0,5}) pending=(0|[1-9][0-9]{0,5}) """ +
        """api=([1-9][0-9]{0,2}) policy=([01]) vintf=([01])""",
)

// Diagnostics can contain Guest-controlled names. Never copy stdout/stderr
// into the UI, even if a partial report preceded a process failure.
internal fun readAuditResult(result: GuestOutput, expected: Int): PartitionAudit {
    require(!result.timedOut && !result.pipeIncomplete) { "文件检查超时或输出不完整。" }
    require(result.exitCode == 0) { "无法完整读取系统文件，请检查镜像格式、完整性和可用空间。" }
    val invalid = "系统文件检查结果不完整，请重试。"
    val match = requireNotNull(receipt.matchEntire(result.output.removeSuffix("\n"))) { invalid }
    val (count, erofs, entries, apex, pending, api, policy, vintf) = match.destructured
    val report = PartitionAudit(
        count.toInt(), erofs.toInt(), entries.toInt(), apex.toInt(), pending.toInt(), api.toInt(),
        policy == "1", vintf == "1",
    )
    require(report.partitions == expected && expected <= systemImages.size && report.erofs <= expected &&
        report.entries >= expected && report.pending != 1 && report.apex + report.pending <= report.entries) { invalid }
    return report
}

internal suspend fun auditPreparedRom(context: Context, expectedId: String): PartitionAudit =
    withContext(Dispatchers.IO) {
        val app = context.applicationInfo
        check(BuildConfig.APPOS_RUNTIME && BuildConfig.DEBUG && app.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val base = context.dataDir.canonicalFile
        check(context.noBackupFilesDir.canonicalFile == base.resolve("no_backup"))
        val scratch = base.resolve("no_backup/ota-images/audit-work").toPath()
        context.romStore().audit(expectedId) { saved, limit ->
            val command = ProcessBuilder("${app.nativeLibraryDir}/libapposunpack.so", "openavm-audit")
                .directory(base)
            command.environment().apply {
                clear()
                put("PATH", "/system/bin")
                put("OPENAVM_PREPARED_ID", saved.id)
                put("OPENAVM_AUDIT_LIMIT", limit.toString())
            }
            currentCoroutineContext().ensureActive()
            val process = command.start()
            try {
                readAuditResult(collectGuestOutput(process, TIMEOUT_MS), saved.partitions.size)
            } finally {
                // A forced stop skips Rust's normal unwinding. Let the same
                // executable acquire its native lock and clean only its own
                // scratch directory, never traverse or delete files in Kotlin.
                if (!process.isAlive && !Files.notExists(scratch, NOFOLLOW_LINKS)) {
                    withContext(NonCancellable) {
                        command.environment()["OPENAVM_AUDIT_CLEAN"] = "1"
                        val cleanup = collectGuestOutput(command.start(), 90_000L)
                        require(cleanup.exitCode == 0 && !cleanup.timedOut && !cleanup.pipeIncomplete &&
                            Files.notExists(scratch, NOFOLLOW_LINKS)) {
                            "临时检查文件尚未清理，请稍后重试。"
                        }
                    }
                }
            }
        }
    }
