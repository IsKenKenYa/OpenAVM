// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.storage

import android.content.Context
import android.net.Uri
import android.os.StatFs
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Semaphore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import org.openavm.nativebridge.ImageInspectModel
import org.openavm.nativebridge.NativeEnvelopeParser
import org.openavm.nativebridge.OpenAvmNativeBridge

internal data class PreparedRom(
    val id: String, val bytes: Long, val partitions: List<String>, val pinnedDp11: Boolean = false,
    val headers: List<PartitionHeader> = emptyList(),
    val payloadSha256: String? = null,
    val pinnedFramework: Boolean = false,
    private val targetRows: List<String> = emptyList(),
) {
    val bootable get() = pinnedDp11 || pinnedFramework

    fun matchesTargets(selection: OtaExtraction) =
        selection.requiredBytes != null && selection.bytes == bytes && selection.partitions == partitions &&
            targetRows.size == partitions.size && selection.targetRows == targetRows

    // This identifies the saved instance only. A declared hash is never
    // evidence that we have verified the selected document or its signature.
    fun matchesReceipt(report: RomPackageReport): Boolean {
        val payload = payloadSha256 ?: return false
        if (!report.fullSystemCandidate || !report.canAuditIndependently ||
            pinnedFramework != report.frameworkCandidate || !matchesTargets(report.manifest.extraction)
        ) return false
        val computed = report.payloadSha256
        val declared = report.declaredPayloadHash
        if (computed == null && declared == null) return false
        return (computed == null || computed == payload) &&
            (declared == null || declared == Base64.getEncoder().encodeToString(payload.hexToByteArray()))
    }
}

internal data class PartitionHeader(val name: String, val bytes: Long, val format: String)

// Reuse the bounded 128 KiB Rust reader. These are format hints only, never
// proof of a mountable filesystem, an OEM signature or a bootable guest.
private fun inspectHeader(image: File): Result<ImageInspectModel> {
    if (OpenAvmNativeBridge.ensureLoaded().isFailure) return Result.failure(IllegalStateException("JNI unavailable"))
    return try {
        NativeEnvelopeParser.parseImageInspect(OpenAvmNativeBridge.nativeInspectImagePathJson(image.path))
    } catch (unavailable: LinkageError) {
        Result.failure(unavailable)
    }
}

private fun ImageInspectModel.headerLabel() = when (format) {
    "ext4" -> "ext4"
    "erofs" -> erofsBlockSize?.let { "EROFS · 块大小 $it B" } ?: "EROFS"
    "android_sparse" -> "Android Sparse"
    "dynamic_super" -> "Android super"
    else -> "未识别的格式"
}

// UI eligibility only. The native loader verifies the entire image against its own pin before use.
internal const val DP11_BUILD = "DP11.261030.003"
internal const val FRAMEWORK_BUILD = "CP2A.260605.016"
internal const val dp11SystemRow =
    "system 2133286912 2bc98fa49890e220e7b9b0a3386b07afccdbf6326208320985cc134007857554"
internal fun isPinnedDp11(partitionRows: List<String>): Boolean =
    partitionRows.singleOrNull() == dp11SystemRow

// Android 17 CP2A. Match the payload and all selected partitions in the same
// fixed order used by OtaWriter. No image, filename or device name is a pin.
internal val frameworkReceipt = listOf(
    "de73375aba5882874ace54d1870d1d885221d410e53df14318b042e7df4edb9f",
    "system 977903616 5fb004472674e139e77626ec790697aa273a6dcf82c8328488df32e429860aa5",
    "system_ext 816267264 d8bb9355630f2305ff4242bc9df1babd98c96d2f1053a5092b90277a169ae383",
    "product 5211504640 66a052246effd555f9b48313a2329c052c14872a3f5b942286fddc9bd13221fa",
    "vendor 590016512 5a7277b770617519e5ca4d9f3f4ae655902fb3bee5f1c078fc7b40203c9af2d2",
    "odm 5085470720 01081e5964ce32a2b23363c1ef45801a93a66dcb61cf978c10cb7b0685eea6d5",
    "mi_ext 175931392 15347fd83105c93fab38cec54b7ef3291d758197a3aa6bd41f534c985508bc6d",
)

private val frameworkFileHash = Base64.getEncoder().encodeToString(frameworkReceipt.first().hexToByteArray())
private val frameworkTargets = frameworkReceipt.drop(1)

// post-build-incremental is a vendor version, not ro.build.id. Only use
// pinned payload or system rows to suggest which missing partitions matter.
internal val RomPackageReport.frameworkHint: Boolean
    get() = declaredPayloadHash == frameworkFileHash || payloadSha256 == frameworkReceipt.first() ||
        frameworkTargets.first() in manifest.extraction.targetRows

internal fun isPinnedFramework(payload: String, partitionRows: List<String>): Boolean =
    payload == frameworkReceipt.first() && partitionRows == frameworkTargets

// This is a routing hint only. Publication requires the verified receipt
// below, even if the ZIP declared exactly the expected hashes.
internal val RomPackageReport.dp11Candidate: Boolean
    get() = fullSystemCandidate && manifest.extraction.partitions == listOf("system") &&
        isPinnedDp11(manifest.extraction.targetRows)

internal val RomPackageReport.hasFrameworkTargets: Boolean
    get() = manifest.extraction.partitions == systemImages && manifest.extraction.targetRows == frameworkTargets

internal val RomPackageReport.frameworkCandidate: Boolean
    get() = fullSystemCandidate && canAuditIndependently && hasFrameworkTargets &&
        (declaredPayloadHash != null || payloadSha256 != null) &&
        (declaredPayloadHash == null || declaredPayloadHash == frameworkFileHash) &&
        (payloadSha256 == null || payloadSha256 == frameworkReceipt.first())

internal class FrameworkMismatch : IllegalArgumentException()

internal fun Context.romDirectory(framework: Boolean) =
    noBackupFilesDir.resolve(if (framework) "ota-framework" else "ota-images")

internal fun Context.romStore(framework: Boolean = false) = PreparedRomStore(romDirectory(framework), framework)

internal suspend fun currentPreparedRom(
    context: Context, withHeaders: Boolean = false, framework: Boolean = false,
): PreparedRom? = runInterruptible(Dispatchers.IO) {
    context.romStore(framework).current(if (withHeaders) ::inspectHeader else null)
}

internal suspend fun prepareRomDocument(
    context: Context, uri: Uri, checked: RomPackageReport, progress: (OtaProgress) -> Unit,
): PreparedRom = withRomDocument(context, uri) { file ->
    context.romStore(checked.frameworkCandidate).prepare(file, checked, progress)
}

internal suspend fun discardPreparedRom(context: Context, expectedId: String, framework: Boolean = false) =
    runInterruptible(Dispatchers.IO) { context.romStore(framework).discard(expectedId) }

/** One private preparation slot. The Guest has no mapping to this directory. */
internal class PreparedRomStore(
    private val root: File,
    private val framework: Boolean = false,
    // Count only currently free space. Do not evict other apps' caches for a ROM.
    private val available: (File) -> Long = { StatFs(it.path).availableBytes },
) {
    private val staging = root.resolve("partial")
    private val ready = root.resolve("ready")
    private val receipt = "verified.txt"
    private val leaves = systemImages.map { "$it.img" } + receipt

    // The audit may suspend and resume on another IO thread. Use a permit
    // instead of a thread-owned monitor alongside the cross-process file lock.
    private companion object {
        val permit = Semaphore(1, true)
    }

    private inline fun <T> locked(wait: Boolean = true, action: () -> T): T {
        val busy = "分区正在使用，请稍后重试。"
        if (wait) permit.acquire() else require(permit.tryAcquire()) { busy }
        try {
            checkRomCancellation()
            require(root.mkdir() || Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
            val lock = root.resolve("store.lock")
            require(lock.createNewFile() || Files.isRegularFile(lock.toPath(), NOFOLLOW_LINKS))
            java.io.RandomAccessFile(lock, "rw").use { handle ->
                val lease = if (wait) handle.channel.lock() else requireNotNull(handle.channel.tryLock()) { busy }
                lease.use {
                    cleanPartial()
                    return action()
                }
            }
        } finally {
            permit.release()
        }
    }

    suspend fun audit(expectedId: String, scan: suspend (PreparedRom, Long) -> PartitionAudit): PartitionAudit =
        locked(wait = false) {
            currentCoroutineContext().ensureActive()
            val saved = readReady()
            require(saved?.id == expectedId) { "分区已更改，请重新选择。" }
            scan(saved, auditLimit(available(root)))
        }

    // A killed extraction or removal may leave known leaves behind. No tree
    // traversal, arbitrary paths or deletion of the currently published slot.
    private fun cleanPartial() {
        if (Files.notExists(staging.toPath(), NOFOLLOW_LINKS)) return
        require(Files.isDirectory(staging.toPath(), NOFOLLOW_LINKS)) { "临时分区目录异常" }
        for (leaf in leaves) Files.deleteIfExists(staging.resolve(leaf).toPath())
        Files.delete(staging.toPath())
    }

    fun current(inspect: ((File) -> Result<ImageInspectModel>)? = null): PreparedRom? = locked {
        val saved = readReady()
        if (saved == null || inspect == null) return@locked saved
        saved.copy(headers = saved.partitions.map { name ->
            checkRomCancellation()
            val image = ready.resolve("$name.img")
            val size = image.length()
            val header = inspect(image).getOrNull()
            val label = if (header?.fileSizeBytes == size) header.headerLabel() else "镜像头检查失败"
            PartitionHeader(name, size, label)
        })
    }

    private fun readReady(): PreparedRom? {
        if (Files.notExists(ready.toPath(), NOFOLLOW_LINKS)) return null
        return readInventory(ready)
    }

    private fun readInventory(directory: File): PreparedRom {
        require(Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) { "已提取分区目录异常" }
        val file = directory.resolve(receipt)
        require(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() in 1..2048)
        val rows = file.readLines()
        val id = rows.first()
        val sha = Regex("[a-f0-9]{64}")
        require(UUID.fromString(id).toString() == id && rows.size in 3..systemImages.size + 2 && sha.matches(rows[1]))
        var total = 0L
        val names = mutableListOf<String>()
        val partitions = rows.drop(2)
        for (row in partitions) {
            val cols = row.split(' ')
            require(cols.size == 3 && cols[0] in systemImages && cols[0] !in names && sha.matches(cols[2]))
            val image = directory.resolve("${cols[0]}.img")
            require(Files.isRegularFile(image.toPath(), NOFOLLOW_LINKS) && image.length() == cols[1].toLong())
            total = Math.addExact(total, image.length())
            names += cols[0]
        }
        require("system" in names)
        require(directory.list()?.toSet() == names.map { "$it.img" }.toSet() + receipt) { "分区目录与校验记录不符" }
        if (framework && !isPinnedFramework(rows[1], partitions)) throw FrameworkMismatch()
        return PreparedRom(
            id, total, names, pinnedDp11 = !framework && isPinnedDp11(partitions),
            payloadSha256 = rows[1], pinnedFramework = framework, targetRows = partitions,
        )
    }

    fun discard(expectedId: String) = locked {
        require(readReady()?.id == expectedId) { "分区已变化，请重新确认" }
        Files.move(ready.toPath(), staging.toPath(), ATOMIC_MOVE)
        cleanPartial()
    }

    fun prepare(
        file: File, checked: RomPackageReport, progress: (OtaProgress) -> Unit = {},
    ): PreparedRom = locked {
        require(checked.fullSystemCandidate) { "缺少完整系统，无法提取" }
        try {
            // Retry of the same verified package reuses the published slot. A
            // different package is refused before anything is overwritten.
            existingReady(checked)?.let { return@locked it }
            val saved = extract(file, checked, progress, temporary = false)
            Files.move(staging.toPath(), ready.toPath(), ATOMIC_MOVE)
            saved
        } finally {
            cleanPartial()
        }
    }

    private fun existingReady(checked: RomPackageReport): PreparedRom? {
        if (Files.notExists(ready.toPath(), NOFOLLOW_LINKS)) return null
        if (framework != checked.frameworkCandidate) throw FrameworkMismatch()
        val saved = readReady() ?: return null
        if (saved.matchesReceipt(checked)) return saved
        throw IllegalArgumentException("已保留一组分区，请先确认移除")
    }

    // Keep both locks across the interruptible SAF read and the native scan.
    // A temporary extraction never reads, moves or replaces the published slot.
    suspend fun <T> auditDocument(
        checked: RomPackageReport, progress: (OtaProgress) -> Unit,
        open: suspend ((File) -> PreparedRom) -> PreparedRom,
        scan: suspend (PreparedRom, Long) -> T,
    ): T = locked(wait = false) {
        currentCoroutineContext().ensureActive()
        try {
            val saved = open { extract(it, checked, progress, temporary = true) }
            currentCoroutineContext().ensureActive()
            // Space can change during extraction. Bound the native scratch
            // against what is actually free now, including sparse-file effects.
            scan(saved, auditLimit(available(root)))
        } finally {
            cleanPartial()
        }
    }

    private fun extract(
        file: File, checked: RomPackageReport, progress: (OtaProgress) -> Unit, temporary: Boolean,
    ): PreparedRom {
        require(if (temporary) checked.canAuditIndependently else checked.fullSystemCandidate) {
            "缺少完整系统，无法提取"
        }
        if (!temporary) {
            if (framework != checked.frameworkCandidate) throw FrameworkMismatch()
            require(Files.notExists(ready.toPath(), NOFOLLOW_LINKS)) { "已保留一组分区，请先确认移除" }
        }
        Files.createDirectory(staging.toPath())
        val writer = OtaWriter(staging, progress)
        var parts = emptyList<OtaPartition>()
        val result = readRomPackage(file, { progress(OtaProgress.Payload(it)) }) { actual, data ->
            // Reopening an SAF URI may yield different contents or a new
            // provider. Bind to the exact header, manifest and OTA identity.
            require(
                actual.metadataSha256 == checked.metadataSha256 &&
                    actual.checkedMetadata == checked.checkedMetadata &&
                    actual.declaredPayloadHash == checked.declaredPayloadHash &&
                    actual.device == checked.device && actual.build == checked.build &&
                    actual.type == checked.type && actual.declaredSdk == checked.declaredSdk,
            ) { "卡刷包已更改，请重新检查" }
            val free = available(staging)
            if (temporary) {
                val required = requireNotNull(actual.manifest.extraction.auditRequiredBytes()) {
                    "所选系统分区超过 32 GiB"
                }
                require(free >= required) { "空间不足，临时提取后需保留 2.5 GiB" }
            }
            parts = writer.write(actual, data, free, temporary = temporary)
        }
        val digest = requireNotNull(result.payloadSha256)
        require(checked.payloadSha256 == null || checked.payloadSha256 == digest) { "payload 已更改" }
        writer.verify(parts)
        staging.resolve(receipt).writeText(buildString {
            appendLine(UUID.randomUUID().toString())
            appendLine(digest)
            for (part in parts) {
                appendLine(partitionDigestRow(part.name, part.size, requireNotNull(part.hash)))
            }
        })
        val saved = readInventory(staging)
        checkRomCancellation()
        return saved
    }
}
