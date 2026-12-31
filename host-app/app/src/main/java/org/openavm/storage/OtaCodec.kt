// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.storage

import java.io.FilterInputStream
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.io.input.BoundedInputStream
import org.tukaani.xz.ArrayCache
import org.tukaani.xz.SingleXZInputStream

// Room for the 64 MiB dictionary of XZ preset 9 and decoder state.
private const val XZ_MEMORY_KIB = 80 * 1024
private const val COPY_BUFFER_BYTES = 64 * 1024

/**
 * Decode one full-payload replacement into staging. The caller owns both
 * streams, verifies operation/partition hashes and pads the final block.
 * A late checksum or length error invalidates all bytes already written.
 */
internal fun decodeOtaOperation(
    type: String,
    input: InputStream,
    packedBytes: Long,
    maxOutputBytes: Long,
    output: OutputStream,
    buffer: ByteArray = ByteArray(COPY_BUFFER_BYTES),
    xzCache: ArrayCache = ArrayCache.getDefaultCache(),
    xzLimitKiB: Int = XZ_MEMORY_KIB,
): Long {
    require(packedBytes > 0 && maxOutputBytes > 0 && buffer.isNotEmpty()) { "OTA 更新操作长度异常" }
    checkInterruption()
    val bounded = BoundedInputStream.builder().apply {
        setInputStream(CancellableInput(input))
        setMaxCount(packedBytes)
        setPropagateClose(false)
    }.get()
    // Buffer *inside* the limit. In particular bzip2 consumes individual
    // bytes, and any read-ahead must still be visible to the trailing check.
    val source = if (type == "REPLACE_BZ") bounded.buffered(COPY_BUFFER_BYTES) else bounded
    val decoder = when (type) {
        "REPLACE" -> {
            require(packedBytes <= maxOutputBytes) { "OTA 原始数据超过目标范围" }
            source
        }
        "REPLACE_XZ" -> {
            require(xzLimitKiB in 1..XZ_MEMORY_KIB)
            SingleXZInputStream(source, xzLimitKiB, xzCache)
        }
        "REPLACE_BZ" -> BZip2CompressorInputStream(source, false)
        else -> throw IllegalArgumentException("不支持的 OTA 替换操作")
    }
    return decoder.use {
        var written = 0L
        while (true) {
            checkInterruption()
            // Read to decoder EOF even at the exact output limit. This checks
            // the stream footer and rejects an extra byte before writing it.
            val left = maxOutputBytes - written
            val count = it.read(buffer, 0, if (left < buffer.size) left.toInt() + 1 else buffer.size)
            checkInterruption()
            if (count == -1) break
            require(count > 0 && count <= left) { "OTA 解压数据超过目标范围" }
            output.write(buffer, 0, count)
            written += count
        }
        require(written > 0 && source.read() == -1 && bounded.count == packedBytes) {
            "OTA 更新数据为空、截断或含多余内容"
        }
        written
    }
}

private fun checkInterruption() {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
}

// Compressed headers and whole blocks may be read before the first output.
private class CancellableInput(input: InputStream) : FilterInputStream(input) {
    override fun read(): Int {
        checkInterruption()
        return super.read()
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        checkInterruption()
        val count = super.read(bytes, offset, length)
        require(count != 0 || length == 0) { "读取 OTA 数据时未返回内容" }
        return count
    }
}
