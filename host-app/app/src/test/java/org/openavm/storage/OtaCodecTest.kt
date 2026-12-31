// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.storage

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tukaani.xz.BasicArrayCache
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.MemoryLimitException
import org.tukaani.xz.XZOutputStream

class OtaCodecTest {
    private val compressed = listOf("REPLACE_XZ", "REPLACE_BZ")
    private val all = compressed + "REPLACE"
    private val plain = ByteArray(4096) { (it % 197).toByte() }

    private fun pack(type: String, data: ByteArray = plain): ByteArray {
        val result = ByteArrayOutputStream()
        val encoder = when (type) {
            "REPLACE_XZ" -> XZOutputStream(result, LZMA2Options(0))
            "REPLACE_BZ" -> BZip2CompressorOutputStream(result, 1)
            "REPLACE" -> return data
            else -> error("Unknown fixture type")
        }
        encoder.use { it.write(data) }
        return result.toByteArray()
    }

    @Test fun sharedScratchDoesNotLeakOutputAcrossIndependentOperations() {
        val cache = BasicArrayCache()
        val buffer = ByteArray(513) { -1 }
        for ((index, type) in (all + "REPLACE_XZ").withIndex()) {
            val target = ByteArray(256 * 1024 - index * 619) { (it + index).toByte() }
            val packed = pack(type, target)
            val output = ByteArrayOutputStream()
            val size = decodeOtaOperation(type, packed.inputStream(), packed.size.toLong(), target.size.toLong(),
                output, buffer, cache)
            assertEquals(target.size.toLong(), size)
            assertArrayEquals(target, output.toByteArray())
        }
    }

    @Test fun streamsLargeReplacementsWithoutReadingTheNextOperationOrClosingCallerStreams() {
        val data = ByteArray(256 * 1024 + 67).also { java.util.Random(72).nextBytes(it) }
        for (type in all) {
            val packed = pack(type, data)
            val input = object : ByteArrayInputStream(packed + 42.toByte()) {
                var closed = false
                override fun close() { closed = true }
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                    super.read(bytes, offset, minOf(length, 127))
            }
            val output = object : ByteArrayOutputStream() {
                var closed = false
                override fun close() { closed = true }
            }
            val bytes = decodeOtaOperation(type, input, packed.size.toLong(), data.size + 4096L, output)
            assertEquals(data.size.toLong(), bytes)
            assertArrayEquals(data, output.toByteArray())
            assertFalse(input.closed)
            assertFalse(output.closed)
            assertEquals(42, input.read())
        }
    }

    @Test fun outputBoundIsExactAndCannotOverflow() {
        val data = ByteArray(128 * 1024)
        for (type in all) {
            val packed = pack(type, data)
            fun decode(max: Long, output: ByteArrayOutputStream) =
                decodeOtaOperation(type, packed.inputStream(), packed.size.toLong(), max, output)
            assertEquals(data.size.toLong(), decode(data.size.toLong(), ByteArrayOutputStream()))
            assertEquals(data.size.toLong(), decode(Long.MAX_VALUE, ByteArrayOutputStream()))
            for (limit in listOf(1L, 65536L, data.size - 1L)) {
                val output = ByteArrayOutputStream()
                assertThrows(IllegalArgumentException::class.java) { decode(limit, output) }
                assertTrue(output.size() <= limit)
            }
        }
    }

    @Test fun singleCompressedMemberRejectsTrailingBytesConcatenationAndEmptyOutput() {
        for (type in compressed) {
            val packed = pack(type)
            for (bad in listOf(packed + 1.toByte(), packed + packed, pack(type, byteArrayOf()))) {
                assertThrows(IllegalArgumentException::class.java) {
                    decodeOtaOperation(type, bad.inputStream(), bad.size.toLong(), 8192, ByteArrayOutputStream())
                }
            }
        }
    }

    @Test fun checksCompressedFootersAndRejectsMissingBytes() {
        for (type in all) {
            val packed = pack(type)
            assertThrows(IllegalArgumentException::class.java) {
                decodeOtaOperation(type, packed.inputStream(), packed.size + 1L, 8192, ByteArrayOutputStream())
            }
            if (type == "REPLACE") continue
            assertThrows(IOException::class.java) {
                decodeOtaOperation(type, packed.inputStream(), packed.size - 1L, 4096, ByteArrayOutputStream())
            }
            // Corrupt the XZ footer or the bzip2 combined CRC (before bit padding).
            val index = packed.lastIndex - 1
            packed[index] = (packed[index].toInt() xor 1).toByte()
            assertThrows(IOException::class.java) {
                decodeOtaOperation(type, packed.inputStream(), packed.size.toLong(), 4096, ByteArrayOutputStream())
            }
        }
    }

    @Test fun rejectsHugeXzDictionaryBeforeDecoding() {
        // Edit only the first LZMA2 block's property and header CRC. Avoid
        // allocating an oversized encoder dictionary in this test.
        val packed = pack("REPLACE_XZ")
        val start = 12
        val crcOffset = start + ((packed[start].toInt() and 255) + 1) * 4 - 4
        assertEquals(0x21, packed[start + 2].toInt())
        assertEquals(1, packed[start + 3].toInt())
        packed[start + 4] = 30 // 128 MiB
        val crc = CRC32().apply { update(packed, start, crcOffset - start) }
        ByteBuffer.wrap(packed).order(ByteOrder.LITTLE_ENDIAN).putInt(crcOffset, crc.value.toInt())
        assertThrows(MemoryLimitException::class.java) {
            decodeOtaOperation("REPLACE_XZ", packed.inputStream(), packed.size.toLong(), 4096, ByteArrayOutputStream())
        }
    }

    @Test fun invalidBoundsAndUnsupportedOperationsLeaveInputUntouched() {
        val input = plain.inputStream()
        for ((type, packed, limit) in listOf(
            Triple("REPLACE", 0L, 4096L),
            Triple("REPLACE", -1L, 4096L),
            Triple("REPLACE", 1L, 0L),
            Triple("REPLACE", Long.MAX_VALUE, 4096L),
            Triple("SOURCE_COPY", 1L, 1L),
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                decodeOtaOperation(type, input, packed, limit, ByteArrayOutputStream())
            }
        }
        assertEquals(plain.size, input.available())
    }

    @Test fun interruptedInputStopsBeforePublishingOutputAndKeepsInterruptFlag() {
        val input = object : ByteArrayInputStream(plain) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                Thread.currentThread().interrupt()
                return super.read(bytes, offset, length)
            }
        }
        val output = ByteArrayOutputStream()
        try {
            assertThrows(InterruptedIOException::class.java) {
                decodeOtaOperation("REPLACE", input, plain.size.toLong(), 4096, output)
            }
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(0, output.size())
        } finally {
            Thread.interrupted()
        }
    }
}
