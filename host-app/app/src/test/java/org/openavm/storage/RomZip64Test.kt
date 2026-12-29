// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.storage

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.HexFormat
import java.util.zip.CRC32
import java.util.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RomZip64Test {
    @get:Rule val temp = TemporaryFolder()

    // CrAU v2, one system REPLACE at offset 0, 4096-byte blocks. Fixed metadata
    // keeps the large fixture's precomputed ZIP CRCs independent of the parser.
    private val small = HexFormat.of().parseHex(
        "437241550000000000000002000000000000001a00000000" +
            "6a180a0673797374656d3a030880204209080018802032021001",
    )
    private val large = HexFormat.of().parseHex(
        "437241550000000000000002000000000000002200000000" +
            "6a200a0673797374656d3a060880a0808010420e08001880a0808010320410818040",
    )
    private val target = (1L shl 32) + 4096

    @Test fun smallZip64CoversBothPathsWithoutSparseFileSupport() {
        fun fixture(size: Int): File {
            val crc = CRC32().apply { update(small); update(ByteArray(size)) }
            return archive(small, size.toLong(), crc.value)
        }
        assertEquals(4096L, inspectRomPackage(fixture(4096)).manifest.expandedBytes)
        assertThrows(IllegalArgumentException::class.java) { inspectRomPackage(fixture(4095)) }
    }

    @Test fun storedPayloadAndDirectoryOffsetExceedUint32() {
        // CRC32 of large followed by 4096 zero-filled 1 MiB chunks and 4096 zeros.
        val file = archive(large, target, 0xda24ae8dL)
        assertTrue(file.length() > target)
        ZipFile(file).use { assertEquals(target + large.size, it.getEntry("payload.bin").size) }
        val result = inspectRomPackage(file)
        assertFalse(result.checkedMetadata)
        assertTrue(result.manifest.hasSystemPayload)
        assertEquals(target, result.manifest.expandedBytes)
    }

    @Test fun oneMissingByteBeyondUint32IsDetectedFromTheManifest() {
        // Valid ZIP64 and CRC, but the REPLACE operation exceeds the entry by one.
        val file = archive(large, target - 1, 0x4b7c2d4dL)
        ZipFile(file).use { assertEquals(target + large.size - 1, it.getEntry("payload.bin").size) }
        assertThrows(IllegalArgumentException::class.java) { inspectRomPackage(file) }
    }

    private fun supportsHole(path: Path): Boolean {
        // SPARSE is only a hint. On Windows check FILE_ATTRIBUTE_SPARSE_FILE
        // before seeking forward. Skip large fixtures on unknown filesystems.
        if (File.separatorChar == '\\') {
            val flags = Files.readAttributes(path, "dos:*")["attributes"] as? Int ?: return false
            return (flags and 0x200) != 0
        }
        return Files.getFileStore(path).type() in setOf("ext4", "xfs", "btrfs", "apfs", "zfs", "tmpfs")
    }

    // ZipOutputStream requires writing every byte of a STORED entry. Emit only
    // the fixed single-entry ZIP64 framing and let the JDK read the actual file.
    private fun archive(header: ByteArray, dataSize: Long, crc: Long): File {
        val file = temp.root.resolve("fixture-$dataSize.zip")
        val path = file.toPath()
        val name = "payload.bin".toByteArray()
        val size = header.size + dataSize
        fun little(bytes: Int) = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val extra = little(20).putShort(1).putShort(16).putLong(size).putLong(size).array()
        fun ByteBuffer.entry() = putShort(45).putShort(0).putShort(0).putInt(0)
            .putInt(crc.toInt()).putInt(-1).putInt(-1)
            .putShort(name.size.toShort()).putShort(extra.size.toShort())
        val local = little(30 + name.size + extra.size).putInt(0x04034b50).entry()
            .put(name).put(extra).array()
        val directory = little(46 + name.size + extra.size).putInt(0x02014b50).putShort(45).entry()
            .putShort(0).putShort(0).putShort(0).putInt(0).putInt(0).put(name).put(extra).array()
        val directoryOffset = local.size + size
        val end = little(56 + 20 + 22)
            .putInt(0x06064b50).putLong(44).putShort(45).putShort(45).putInt(0).putInt(0)
            .putLong(1).putLong(1).putLong(directory.size.toLong()).putLong(directoryOffset)
            .putInt(0x07064b50).putInt(0).putLong(directoryOffset + directory.size).putInt(1)
            .putInt(0x06054b50).putInt(0).putShort(-1).putShort(-1).putInt(-1).putInt(-1).putShort(0)
            .array()
        FileChannel.open(
            path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, StandardOpenOption.SPARSE,
        ).use { channel ->
            val out = Channels.newOutputStream(channel)
            out.write(local)
            out.write(header)
            if (dataSize > 4096) {
                assumeTrue("Temporary filesystem lacks known sparse support", supportsHole(path))
                channel.position(directoryOffset)
            } else {
                out.write(ByteArray(dataSize.toInt()))
            }
            out.write(directory)
            out.write(end)
        }
        return file
    }
}
