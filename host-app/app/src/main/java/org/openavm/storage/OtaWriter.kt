// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.storage

import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.DigestInputStream
import java.security.MessageDigest

// Only these fixed names may become files. Exclude firmware, boot and recovery.
internal val systemImages = listOf("system", "system_ext", "product", "vendor", "odm", "mi_ext")
private const val GIB = 1L shl 30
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

/** Called with a freshly validated full manifest and an empty private directory. */
internal class OtaWriter(
    private val directory: File, private val progress: (String) -> Unit,
) {
    private val chunk = ByteArray(BUFFER)

    fun write(report: RomPackageReport, body: InputStream, availableBytes: Long): List<OtaPartition> {
        require(report.fullSystemCandidate) { "只能提取包含 system 数据的全量 OTA" }
        val manifest = report.manifest
        val block = manifest.blockSize
        require(block in 512L..65536L && block.countOneBits() == 1) { "暂不支持此 OTA 块大小" }
        val parts = systemImages.mapNotNull { id -> manifest.plan.find { it.name == id && it.size > 0 } }
        require(parts.firstOrNull()?.name == "system") { "缺少有效的 system 分区" }
        val total = parts.sumOf { it.size }
        require(total <= 32 * GIB) { "所选系统分区超过 32 GiB" }
        require(availableBytes >= total + GIB) { "空间不足，提取后需保留 1 GiB" }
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
                progress("正在提取 $name · 已写入 ${completed shr 20} MiB")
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
                val n = decodeOtaOperation(op.type, hashed, op.dataLength, maxBytes, sink)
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
            progress("正在校验 ${part.name}.img")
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
