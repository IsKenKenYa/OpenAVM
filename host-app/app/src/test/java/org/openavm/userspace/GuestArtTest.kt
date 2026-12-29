package org.openavm.userspace

import java.io.ByteArrayOutputStream
import java.nio.file.FileAlreadyExistsException
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestArtTest {
    @get:Rule val folder = TemporaryFolder()
    private val target get() = folder.root.resolve("com.android.art.apex")
    private val payload = ByteArray(160_007) { it.toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(payload).toHexString()

    private fun archive(vararg names: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("apex_pubkey").apply {
                method = ZipEntry.STORED
                size = 1L
                crc = CRC32().apply { update(7) }.value
            })
            zip.write(7)
            for (name in names) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(payload)
            }
        }
        return out.toByteArray()
    }

    private fun extract(bytes: ByteArray, length: Long = payload.size.toLong(), hash: String = sha) {
        extractOriginalArt(bytes.inputStream(), target.toPath(), length, hash)
    }

    @Test
    fun acceptsTheExpectedDeflatedBytesAndDoesNotOverwrite() {
        val bytes = archive("original_apex")
        extract(bytes)
        try {
            assertArrayEquals(payload, target.readBytes())
            assertThrows(FileAlreadyExistsException::class.java) { extract(bytes) }
            assertArrayEquals(payload, target.readBytes())
        } finally {
            assertTrue(target.setWritable(true))
        }
    }

    @Test
    fun rejectsMissingDuplicateOrUnexpectedNamesAndRemovesPartialOutput() {
        val twin = archive("original_apex", "original_apez")
            .toString(Charsets.ISO_8859_1).replace("original_apez", "original_apex")
            .toByteArray(Charsets.ISO_8859_1)
        for (bad in listOf(archive(), twin, archive("other/original_apex"), archive("original_apex", "../invalid"))) {
            assertThrows(IllegalStateException::class.java) { extract(bad) }
            assertFalse(target.exists())
        }
    }

    @Test
    fun lengthIsBoundedWhileInflatingAndDigestIsMandatory() {
        val bytes = archive("original_apex")
        for (offset in listOf(-1, 1)) {
            assertThrows(IllegalStateException::class.java) { extract(bytes, payload.size.toLong() + offset) }
            assertFalse(target.exists())
        }
        assertThrows(IllegalStateException::class.java) { extract(bytes, hash = "0".repeat(64)) }
        assertFalse(target.exists())
    }

    @Test
    fun rejectsForeignRootsAndWrongCapexBeforeWritingAnyApex() {
        val root = folder.newFolder("openavm-b-${UUID.randomUUID()}")
        val apex = root.resolve("system/apex")
        assertTrue(apex.mkdirs())
        root.resolve("openavm-art.capex").writeBytes(archive("original_apex"))
        assertThrows(IllegalArgumentException::class.java) { extractGuestArt(folder.newFolder("other"), root) }
        assertThrows(IllegalStateException::class.java) { extractGuestArt(folder.root, root) }
        assertFalse(apex.resolve(target.name).exists())
    }
}
