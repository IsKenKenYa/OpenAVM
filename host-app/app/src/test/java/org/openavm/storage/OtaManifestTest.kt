// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.storage

import com.google.protobuf.CodedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OtaManifestTest {
    @get:Rule val temp = TemporaryFolder()

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    // Synthetic Signatures protobufs exercise both offsets, not authenticity.
    private fun signature(label: String) = proto {
        writeByteArray(1, proto { writeByteArray(2, label.toByteArray()) })
    }

    private fun payload(): ByteArray {
        val block = ByteArray(4096) { (it % 251).toByte() }
        val metadataSignature = signature("TEST_ONLY_METADATA")
        val payloadSignature = signature("TEST_ONLY_PAYLOAD")
        val replace = operation(0, size = block.size.toLong()) + proto { writeByteArray(8, sha256(block)) }
        val manifest = partition(op = replace) + partition("vendor") + partition("system_ext") +
            partition("product") + proto {
                writeUInt64(4, block.size.toLong())
                writeUInt64(5, payloadSignature.size.toLong())
                writeByteArray(15, proto { writeBool(2, true) })
            }
        val header = ByteBuffer.allocate(24)
            .putInt(0x43724155).putLong(2).putLong(manifest.size.toLong()).putInt(metadataSignature.size)
        return header.array() + manifest + metadataSignature + block + payloadSignature
    }

    private fun archive(data: ByteArray, extra: String = "", props: String? = null): File {
        val file = temp.newFile()
        val length = ByteBuffer.wrap(data).getLong(12)
        val end = if (length in 1..(data.size - 24L)) 24 + length.toInt() else data.size
        fun digest(bytes: ByteArray) = Base64.getEncoder().encodeToString(sha256(bytes))
        val defaults = "FILE_SIZE=${data.size}\nFILE_HASH=${digest(data)}\n" +
            "METADATA_SIZE=$end\nMETADATA_HASH=${digest(data.copyOf(end))}\n"
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("payload.bin").apply {
                method = ZipEntry.STORED
                size = data.size.toLong()
                crc = CRC32().apply { update(data) }.value
            })
            zip.write(data)
            zip.putNextEntry(ZipEntry("payload_properties.txt"))
            zip.write((props ?: defaults).toByteArray())
            zip.putNextEntry(ZipEntry("META-INF/com/android/metadata"))
            zip.write(("ota-type=AB\npre-device=demo\npost-build-incremental=TEST_ONLY\n" + extra).toByteArray())
        }
        return file
    }

    @Test fun fullCandidateIsReadOnlyAndCanAlsoInspectRawPayload() {
        val data = payload()
        val zip = archive(data)
        val before = zip.readBytes()
        val report = inspectRomPackage(zip)
        assertFalse(report.incremental)
        assertTrue(report.checkedMetadata)
        assertEquals("demo", report.device)
        assertEquals("TEST_ONLY", report.build)
        assertEquals(4L * 4096, report.manifest.expandedBytes)
        assertEquals(4096L, report.manifest.blockSize)
        assertEquals(setOf("REPLACE", "ZERO"), report.manifest.operationTypes)
        assertTrue(report.manifest.hasSystemPayload)
        assertTrue(report.describe().contains("全量 OTA 候选"))
        ZipFile(zip).use {
            val text = it.getInputStream(it.getEntry("payload_properties.txt")).bufferedReader().use { r -> r.readText() }
            val encoded = text.lineSequence().single { line -> line.startsWith("FILE_HASH=") }.substringAfter('=')
            assertArrayEquals(sha256(data), Base64.getDecoder().decode(encoded))
        }
        assertArrayEquals(before, zip.readBytes())
        val raw = inspectRomPackage(temp.newFile().apply { writeBytes(data) })
        assertEquals(report.manifest, raw.manifest)
        assertFalse(raw.checkedMetadata)
        // Optional, synthetic SAF fixture for the physical-device smoke test.
        System.getenv("OPENAVM_OTA_TEST_FIXTURES")?.let { dir ->
            zip.copyTo(File(dir, "OpenAVM-TEST-ONLY.zip"), overwrite = false)
        }
    }

    @Test fun payloadVerificationIncludesBothSignatureRegionsAndData() {
        val data = payload()
        val file = archive(data)
        val quick = inspectRomPackage(file)
        assertEquals(null, quick.payloadSha256)
        assertFalse(quick.checkedPayloadHash)
        val updates = mutableListOf<Int>()
        val full = inspectRomPackage(file) { updates += it }
        assertTrue(full.checkedPayloadHash)
        assertEquals(sha256(data).toHexString(), full.payloadSha256)
        assertEquals(100, updates.last())
        assertTrue(updates.zipWithNext().all { (a, b) -> a in 0 until b })
        val raw = inspectRomPackage(temp.newFile().apply { writeBytes(data) }) {}
        assertFalse(raw.checkedPayloadHash)
        assertEquals(full.payloadSha256, raw.payloadSha256)
        val expected = Base64.getEncoder().encodeToString(sha256(data))
        val metadataEnd = 24 + ByteBuffer.wrap(data).getLong(12).toInt()
        for (offset in listOf(metadataEnd, data.size / 2, data.lastIndex)) {
            val corrupt = data.clone().apply { this[offset] = (this[offset].toInt() xor 1).toByte() }
            val other = archive(corrupt, props = "FILE_HASH=$expected")
            assertEquals(quick.manifest, inspectRomPackage(other).manifest)
            assertThrows(IllegalArgumentException::class.java) { inspectRomPackage(other) {} }
        }
    }

    @Test fun interruptedChecksStopBeforeReadingMorePayload() {
        val file = archive(payload())
        val before = file.readBytes()
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            inspectRomPackage(file) { throw java.util.concurrent.CancellationException() }
        }
        assertArrayEquals(before, file.readBytes())
        assertTrue(inspectRomPackage(file) {}.checkedPayloadHash)
    }

    @Test fun requiredBaseOverridesFullCandidate() {
        val report = inspectRomPackage(archive(payload(), "pre-build-incremental=old\n"))
        assertTrue(report.incremental)
        assertFalse(report.describe().contains("全量 OTA 候选"))
    }

    @Test fun metadataAndPayloadHaveBounds() {
        val data = payload()
        for (props in listOf("FILE_SIZE=0", "METADATA_HASH=bad", "METADATA_SIZE=1",
            "FILE_SIZE=0\nFILE_SIZE=${data.size}", "x".repeat(65537))) {
            val file = archive(data, props = props)
            assertThrows(IllegalArgumentException::class.java) { inspectRomPackage(file) }
        }
        for (bad in listOf(data.copyOf(24), data.clone().apply { this[8] = 1 },
            data.clone().apply { this[12] = 127 }, data.clone().apply { this[20] = -1 })) {
            val file = archive(bad)
            assertThrows(IllegalArgumentException::class.java) { inspectRomPackage(file) }
        }
    }

    private fun proto(block: CodedOutputStream.() -> Unit): ByteArray {
        val bytes = ByteArrayOutputStream()
        CodedOutputStream.newInstance(bytes).apply(block).flush()
        return bytes.toByteArray()
    }

    private fun extent(start: Long, blocks: Long) = proto {
        writeUInt64(1, start)
        writeUInt64(2, blocks)
    }

    private fun operation(
        kind: Int, offset: Long = 0, size: Long = 0, start: Long = 0, blocks: Long = 1,
    ) = proto {
        writeEnum(1, kind)
        writeUInt64(2, offset)
        writeUInt64(3, size)
        writeByteArray(6, extent(start, blocks))
    }

    private fun partition(
        name: String = "system",
        bytes: Long = 4096,
        op: ByteArray? = operation(6),
        extra: CodedOutputStream.() -> Unit = {},
    ) = proto {
        writeByteArray(13, proto {
            writeString(1, name)
            writeByteArray(7, proto { writeUInt64(1, bytes) })
            if (op != null) writeByteArray(8, op)
            extra()
        })
    }

    private fun rejected(bytes: ByteArray, dataSize: Long = 0) {
        assertThrows(IllegalArgumentException::class.java) { inspectOtaManifest(bytes, dataSize) }
    }

    @Test fun emptyZeroedOrDiscardedSystemIsNotAFullCandidateEvenWithOtherImageData() {
        val vendor = partition("vendor", op = operation(0, size = 4096))
        for (system in listOf(partition(bytes = 0, op = null), partition(), partition(op = operation(7)))) {
            val manifest = system + vendor
            val header = ByteBuffer.allocate(24).putInt(0x43724155).putLong(2)
                .putLong(manifest.size.toLong()).putInt(0)
            val report = inspectRomPackage(archive(header.array() + manifest + ByteArray(4096)))
            assertFalse(report.manifest.hasSystemPayload)
            assertFalse(report.describe().contains("全量 OTA 候选"))
        }
    }

    @Test fun lateBlockSizeAndUnorderedExtentsUseTheDeclaredGeometry() {
        val replacement = operation(0, size = 16385, start = 2) + proto { writeByteArray(6, extent(0, 1)) }
        val part = partition(bytes = 3L * 16384, op = replacement) {
            writeByteArray(8, operation(6, start = 1))
        }
        val manifest = inspectOtaManifest(part + proto { writeUInt32(3, 16384) }, 16385)
        assertEquals(16384L, manifest.blockSize)
        assertTrue(manifest.hasSystemPayload)
        val small = proto { writeUInt32(3, 512) } + partition(bytes = 512)
        assertEquals(512L, inspectOtaManifest(small, 0).blockSize)
        rejected(part, 16385)
        rejected(partition() + proto { writeUInt32(3, 0) })
        rejected(partition() + proto { writeUInt64(3, 1L shl 32) })
        rejected(partition(op = operation(0, size = 4097)), 4097)
        rejected(partition(bytes = 8192, op = operation(0, size = 4096, blocks = 2)), 4096)
    }

    @Test fun rejectsMissingOverlappingOrOutOfRangeDestinations() {
        rejected(partition(op = proto { writeEnum(1, 6) }))
        rejected(partition(op = operation(6, blocks = 0)))
        rejected(partition(op = operation(6, start = 1)))
        rejected(partition(op = operation(6, start = Long.MAX_VALUE)))
        rejected(partition(op = operation(6, start = -1)))
        rejected(partition(op = operation(6) + proto { writeByteArray(6, extent(0, 1)) }))
        rejected(partition(bytes = 8192) { writeByteArray(8, operation(6)) })
        rejected(partition(bytes = 8192))
        rejected(partition(bytes = 8192, op = operation(6, start = 1)))
        rejected(partition(bytes = 12288) { writeByteArray(8, operation(6, start = 2)) })
        rejected(partition(bytes = 4097))
        rejected(partition() + partition("vendor", bytes = 8192))
        rejected(partition() + partition("vendor", bytes = 0))
        // Neither the bitmap nor the image itself should have to fit in memory.
        val large = partition(bytes = 1L shl 42, op = operation(6, blocks = 1L shl 30))
        assertEquals(1L shl 42, inspectOtaManifest(large, 0).expandedBytes)
    }

    @Test fun derivedVerityAndFecRegionsAreNotMissingWrites() {
        val bytes = partition(bytes = 12288) {
            writeByteArray(10, extent(0, 1))
            writeByteArray(11, extent(1, 1))
            writeByteArray(14, extent(0, 2))
            writeByteArray(15, extent(2, 1))
        }
        assertEquals(12288L, inspectOtaManifest(bytes, 0).expandedBytes)
        rejected(partition { writeByteArray(11, extent(1, 1)) })
    }

    @Test fun deltaAndPartialUpdatesRetainTheirClassificationAndDestinationBounds() {
        val copy = operation(4, start = 1) + proto { writeByteArray(4, extent(0, 1)) }
        val delta = partition(bytes = 8192, op = copy) {
            writeByteArray(6, proto { writeUInt64(1, 4096) })
            writeByteArray(8, operation(0, size = 4096))
        } + proto { writeUInt32(12, 9) }
        assertTrue(inspectOtaManifest(delta, 4096).hasSource)
        val part = partition(bytes = 8192, op = operation(6, start = 1))
        assertTrue(inspectOtaManifest(part + proto { writeBool(16, true) }, 0).partialUpdate)
        assertTrue(inspectOtaManifest(part + proto { writeUInt32(12, 9) }, 0).hasSource)
        rejected(partition(op = copy))
        rejected(partition(op = operation(6, start = 1)) + proto { writeBool(16, true) })
    }

    @Test fun fullPayloadUsesOffsetsRelativeToDataSection() {
        val bytes = partition(op = operation(8, 0, 100)) +
            partition("system_ext", op = operation(1, 100, 200)) +
            proto {
                writeUInt64(4, 300)
                writeUInt64(5, 15)
                writeByteArray(15, proto { writeBool(2, true) })
                writeBool(16, true)
                writeString(100, "future field")
            }
        val manifest = inspectOtaManifest(bytes, 315)
        assertFalse(manifest.hasSource)
        assertTrue(manifest.partialUpdate)
        assertTrue(manifest.dynamicPartitions)
        assertEquals(listOf("system", "system_ext"), manifest.partitions)
        assertEquals(setOf("REPLACE_XZ", "REPLACE_BZ"), manifest.operationTypes)
        assertEquals(8192L, manifest.expandedBytes)
        rejected(bytes, 314)
        rejected(bytes, 316)
    }

    @Test fun oldImagesDeltaVersionsAndSourceOperationsAreDetectedIndependently() {
        val oldInfo = partition { writeByteArray(6, proto { writeUInt64(1, 2048) }) }
        val copy = partition(op = operation(4))
        val delta = partition() + proto { writeUInt32(12, 9) }
        val src = partition(op = operation(6) + proto { writeByteArray(4, proto { writeUInt64(2, 1) }) })
        for (bytes in listOf(oldInfo, copy, delta, src)) {
            assertTrue(inspectOtaManifest(bytes, 0).hasSource)
        }
        for (kind in listOf(3, 5, 9, 10, 11, 12, 13)) {
            assertTrue(inspectOtaManifest(partition(op = operation(kind, 0, 5)), 5).hasSource)
        }
    }

    @Test fun partitionNamesAreSafeAndUnambiguous() {
        for (name in listOf("", ".", "../system", "a/b", "a\\b", "sys\u0000tem", "a".repeat(65))) {
            rejected(partition(name))
        }
        rejected(partition() + partition("SYSTEM"))
        rejected(partition { writeString(1, "vendor") })
        rejected(partition { writeByteArray(7, proto { writeUInt64(1, 4096) }) })
        rejected(proto { repeat(513) { writeRawBytes(partition("p$it")) } })
    }

    @Test fun rejectsInvalidSizesAndDataRangesEvenWithReorderedFields() {
        rejected(partition(bytes = -1L))
        rejected(partition(bytes = Long.MAX_VALUE) + partition("vendor"))
        rejected(partition(op = operation(0, Long.MAX_VALUE, 1)), Long.MAX_VALUE)
        rejected(partition(op = operation(8, 12, 2)), 13)
        rejected(partition(op = operation(0)))
        rejected(partition(op = operation(6, size = 1)), 1)
        rejected(partition(op = operation(1, 0, 3)) + proto { writeUInt64(4, 2); writeUInt64(5, 5) }, 7)
        rejected(partition() + proto { writeUInt64(4, 0) })
        rejected(partition(), -1)
    }

    @Test fun rejectsGroupsWrongWireTypesTruncationAndUnknownOperations() {
        val ok = partition()
        rejected(byteArrayOf())
        rejected(ok.copyOf(ok.size - 1))
        rejected(ok + proto { writeTag(123, 3); writeTag(123, 4) })
        rejected(ok + proto { writeUInt32(13, 3) })
        rejected(ok + proto { writeUInt32(12, 0); writeUInt32(12, 1) })
        rejected(partition(op = proto { writeTag(5, 3); writeTag(5, 4) }))
        rejected(partition(op = operation(99)))
        rejected(partition(op = byteArrayOf()))
        rejected(partition(op = operation(6) + proto { writeEnum(1, 4) }))
    }
}
