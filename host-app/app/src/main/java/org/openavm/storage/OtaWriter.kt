// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.storage

import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.DigestInputStream
import java.security.MessageDigest
import org.tukaani.xz.BasicArrayCache

private const val BUFFER = 256 * 1024

internal fun checkRomCancellation() {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
}

private data class Replacement(val name: String, val op: OtaOperation)

/** Iterate in encoded order, even if the write addresses go backwards. */
private class ExtentSink(
    private val file: RandomAccessFile, private val extents: List<OtaExtent>, private val block: Long,
) : OutputStream() {
    private var index = 0
    private var left = 0L

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(bytes: ByteArray, off: Int, len: Int) {
        var done = 0
        while (done < len) {
            checkRomCancellation()
            if (left == 0L) {
                require(index < extents.size) { "OTA 写入超出声明的目标块" }
                val next = extents[index++]
                file.seek(next.startBlock * block)
                left = next.blockCount * block
            }
            val n = minOf(left, (len - done).toLong()).toInt()
            file.write(bytes, off + done, n)
            left -= n
            done += n
        }
    }
}

internal sealed interface OtaProgress {
    data class Writing(val name: String, val mebibytes: Long) : OtaProgress
    data class Payload(val percent: Int) : OtaProgress
    data class Verifying(val name: String) : OtaProgress
}

/** Called with a freshly validated manifest and an empty private directory. */
internal class OtaWriter(
    private val directory: File, private val progress: (OtaProgress) -> Unit,
) {
    private val chunk = ByteArray(BUFFER)
    // A single OTA can contain thousands of independent XZ streams. Reuse
    // dictionaries within this writer only, never across instances or jobs.
    private val xzCache = BasicArrayCache()

    fun write(
        report: RomPackageReport, body: InputStream, availableBytes: Long, temporary: Boolean = false,
    ): List<OtaPartition> {
        require(if (temporary) report.canAuditIndependently else report.fullSystemCandidate) {
            "无法独立还原系统分区"
        }
        val manifest = report.manifest
        val block = manifest.blockSize
        require(block in 512L..65536L && block.countOneBits() == 1) { "暂不支持此 OTA 块大小" }
        val selection = manifest.extraction
        val parts = selection.partitions.map { id -> manifest.plan.first { it.name == id } }
        require(parts.firstOrNull()?.name == "system") { "缺少有效的 system 分区" }
        val total = selection.bytes
        val required = requireNotNull(selection.requiredBytes) { "所选系统分区超过 32 GiB" }
        require(availableBytes >= required) { "空间不足，提取后需保留 1 GiB" }
        val jobs = mutableListOf<Replacement>()
        for (part in parts) {
            require(!part.generatedBlocks) { "${part.name} 需要额外生成校验树或纠错码" }
            require(part.hash != null) { "${part.name} 缺少目标分区摘要" }
            for (op in part.operations) {
                when (op.type) {
                    "ZERO" -> Unit // Fresh, zero-filled files; the final digest covers all holes.
                    "REPLACE", "REPLACE_XZ", "REPLACE_BZ" -> jobs.add(Replacement(part.name, op))
                    else -> throw IllegalArgumentException("${part.name} 包含暂不支持的操作 ${op.type}")
                }
            }
        }
        jobs.sortBy { it.op.dataOffset }
        var end = 0L
        for ((_, op) in jobs) {
            require(op.dataOffset >= end) { "OTA 替换数据范围重叠" }
            end = op.dataOffset + op.dataLength
        }
        for (part in parts) {
            val file = directory.resolve("${part.name}.img")
            check(file.createNewFile())
            RandomAccessFile(file, "rw").use { it.setLength(part.size) }
        }
        var cursor = 0L
        var completed = 0L
        var previous = -1
        for ((name, op) in jobs) {
            checkRomCancellation()
            val percent = (completed * 100 / total).toInt()
            if (percent != previous) {
                progress(OtaProgress.Writing(name, completed shr 20))
                previous = percent
            }
            // Consume gaps so CRC and FILE_HASH also cover skipped partitions.
            while (cursor < op.dataOffset) {
                checkRomCancellation()
                val n = body.read(chunk, 0, minOf(op.dataOffset - cursor, BUFFER.toLong()).toInt())
                require(n > 0) { "OTA 分区数据被截断" }
                cursor += n
            }
            val maxBytes = op.targets.sumOf { it.blockCount } * block
            val hashed = DigestInputStream(body, MessageDigest.getInstance("SHA-256"))
            RandomAccessFile(directory.resolve("$name.img"), "rw").use { target ->
                val sink = ExtentSink(target, op.targets, block)
                val n = decodeOtaOperation(op.type, hashed, op.dataLength, maxBytes, sink, chunk, xzCache)
                require(n > maxBytes - block) { "$name 解压后缺少完整目标块" }
            }
            op.dataHash?.let {
                require(MessageDigest.isEqual(hashed.messageDigest.digest(), it)) { "$name 操作数据摘要不符" }
            }
            cursor += op.dataLength
            completed += maxBytes
        }
        return parts
    }

    fun verify(parts: List<OtaPartition>) {
        for (part in parts) {
            checkRomCancellation()
            progress(OtaProgress.Verifying(part.name))
            val file = directory.resolve("${part.name}.img")
            require(file.length() == part.size) { "${part.name} 目标分区长度不符" }
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { stream ->
                while (true) {
                    checkRomCancellation()
                    val n = stream.read(chunk)
                    if (n < 0) break
                    digest.update(chunk, 0, n)
                }
            }
            require(MessageDigest.isEqual(digest.digest(), part.hash)) { "${part.name} 目标分区摘要不符" }
        }
    }
}
