// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.storage

import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.Uri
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
internal const val MIN_AUDIT_FREE_BYTES = 2 * GIB + GIB / 2

// The scanner's reserve includes the writer's normal 1 GiB margin. Keep the
// writer's existing cap before adding the larger reserve, even for huge OTAs.
internal fun OtaExtraction.auditRequiredBytes(): Long? = requiredBytes?.let { bytes + MIN_AUDIT_FREE_BYTES }

internal fun auditLimit(available: Long): Long {
    require(available >= MIN_AUDIT_FREE_BYTES) { "检查系统文件至少需要 2.5 GiB 可用空间。" }
    return minOf(available - 2 * GIB, 16 * GIB)
}

internal data class PartitionAudit(
    val partitions: Int, val erofs: Int, val entries: Int, val apex: Int, val pending: Int, val api: Int,
    val policy: Boolean, val vintf: Boolean, val overlappingLibs: Int?,
    val abi: String? = null, val build: String? = null,
    val duplicateApex: Int? = null, val artContainers: Int? = null,
) {
    val legacy get() = build == null && duplicateApex == null && artContainers == null
}

private val legacyReceipt = Regex(
    """OPENAVM_PARTITIONS_V2 partitions=([1-9]) erofs=([0-9]) entries=([1-9][0-9]{0,8}) """ +
        """apex=(0|[1-9][0-9]{0,5}) pending=(0|[1-9][0-9]{0,5}) """ +
        """api=([1-9][0-9]{0,2}) policy=([01]) vintf=([01]) overlaps=(na|0|[1-9][0-9]{0,4})""",
)
private val receipt = Regex(
    """OPENAVM_PARTITIONS_V3 partitions=([1-9]) erofs=([0-9]) entries=([1-9][0-9]{0,8}) """ +
        """apex=(0|[1-9][0-9]{0,5}) pending=(0|[1-9][0-9]{0,5}) """ +
        """api=([1-9][0-9]{0,2}) policy=([01]) vintf=([01]) overlaps=(na|0|[1-9][0-9]{0,4}) """ +
        """abi=(na|[a-z0-9_-]{1,32}) build=([A-Za-z0-9._+-]{1,64}) """ +
        """dups=(0|[1-9][0-9]{0,4}) art=(0|[1-9][0-9]{0,3})""",
)

// Diagnostics can contain Guest-controlled names. Never copy stdout/stderr
// into the UI, even if a partial report preceded a process failure.
internal fun readAuditResult(result: GuestOutput, expected: Int): PartitionAudit {
    require(!result.timedOut && !result.pipeIncomplete) { "文件检查超时或输出不完整。" }
    require(result.exitCode == 0) { "无法完整读取系统文件，请检查镜像格式、完整性和可用空间。" }
    val invalid = "系统文件检查结果不完整，请重试。"
    val output = result.output.removeSuffix("\n")
    val current = receipt.matchEntire(output)
    val legacy = if (current == null) legacyReceipt.matchEntire(output) else null
    val report = when {
        current != null -> {
            val fields = current.groupValues
            PartitionAudit(
                fields[1].toInt(), fields[2].toInt(), fields[3].toInt(), fields[4].toInt(),
                fields[5].toInt(), fields[6].toInt(), fields[7] == "1", fields[8] == "1",
                fields[9].toIntOrNull(), fields[10].takeUnless { it == "na" }, fields[11],
                fields[12].toInt(), fields[13].toInt(),
            )
        }
        legacy != null -> {
            val (count, erofs, entries, apex, pending, api, policy, vintf, overlaps) = legacy.destructured
            PartitionAudit(
                count.toInt(), erofs.toInt(), entries.toInt(), apex.toInt(), pending.toInt(), api.toInt(),
                policy == "1", vintf == "1", overlaps.toIntOrNull(),
            )
        }
        else -> throw IllegalArgumentException(invalid)
    }
    val containers = report.apex + report.pending
    require(report.partitions == expected && expected <= systemImages.size && report.erofs <= expected &&
        report.entries >= expected && report.pending != 1 && containers <= report.entries &&
        (report.artContainers == null || report.artContainers <= containers) &&
        (report.duplicateApex == null || report.duplicateApex == 0 || report.duplicateApex < containers) &&
        (report.overlappingLibs == null || report.overlappingLibs == 0 ||
            (report.overlappingLibs <= 65535 && report.apex >= 2))) { invalid }
    return report
}

internal suspend fun auditPreparedRom(
    context: Context, expectedId: String, framework: Boolean = false,
): PartitionAudit = withContext(Dispatchers.IO) {
    context.romStore(framework).audit(expectedId, partitionScanner(context, staged = false, framework = framework))
}

internal suspend fun auditRomDocument(
    context: Context, uri: Uri, checked: RomPackageReport, progress: (OtaProgress) -> Unit,
): Pair<RomPackageReport, PartitionAudit> = withContext(Dispatchers.IO) {
    val framework = checked.frameworkCandidate
    val scan = partitionScanner(context, staged = true, framework = framework)
    context.romStore(framework).auditDocument(
        checked, progress,
        open = { read -> withRomDocument(context, uri, read) },
        scan = { saved, limit ->
            progress(OtaProgress.Scanning)
            // The temporary receipt is removed when this lease ends. Keep the
            // verified payload hash, never a reference to the temporary slot.
            checked.copy(
                payloadSha256 = requireNotNull(saved.payloadSha256),
                checkedPayloadHash = checked.declaredPayloadHash != null,
            ) to scan(saved, limit)
        },
    )
}

private fun partitionScanner(
    context: Context, staged: Boolean, framework: Boolean,
): suspend (PreparedRom, Long) -> PartitionAudit {
    val app = context.applicationInfo
    check(BuildConfig.APPOS_RUNTIME && BuildConfig.DEBUG && app.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
    val base = context.dataDir.canonicalFile
    check(context.noBackupFilesDir.canonicalFile == base.resolve("no_backup"))
    val scratch = context.romDirectory(framework).resolve("audit-work").toPath()
    return { saved, limit ->
        val command = ProcessBuilder("${app.nativeLibraryDir}/libapposunpack.so", "openavm-audit")
            .directory(base)
        command.environment().apply {
            clear()
            put("PATH", "/system/bin")
            put("OPENAVM_PREPARED_ID", saved.id)
            put("OPENAVM_AUDIT_LIMIT", limit.toString())
            if (framework) put("OPENAVM_AUDIT_FRAMEWORK", "1")
            if (staged) put("OPENAVM_AUDIT_STAGED", "1")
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
