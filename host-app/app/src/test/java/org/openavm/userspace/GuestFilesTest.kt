// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestFilesTest {
    @Test fun importUsesOnlyOneVisibleNameWithinTheAppOsByteLimit() {
        val max = "图".repeat(85)
        assertEquals(max, transferName(max))
        for (bad in listOf(null, "", " ", ".part", "..", "a/b", "a\\b", "a\n", "a\u0000", "x\u202ey", max + "x")) {
            val error = assertThrows(GuestFileException::class.java) { transferName(bad) }
            assertEquals(GuestFileError.BAD_NAME, error.reason)
        }
    }

    @Test fun listingPreservesPickerIdentityAndTruncation() {
        val json = """{"ok":true,"id":1,"path":"Download","more":true,"skipped":1,
            "entries":[{"type":"f","name":"照片 (1).jpg","size":2147483648,"mtime":1723456789123}]}"""
        val listing = guestDownloads(json)
        assertTrue(listing.more)
        assertEquals(GuestDownload("照片 (1).jpg", 2147483648L, 1723456789123L), listing.files.single())
        for (bad in listOf(json.replace("Download", "DCIM"), json.replace("\"f\"", "\"l\""),
            json.replace("2147483648", "2147483649"), json.replace("2147483648", "-1"))) {
            assertThrows(IllegalArgumentException::class.java) { guestDownloads(bad) }
        }
    }

    @Test fun anUnsafeGuestNameDoesNotHideOtherDownloads() {
        val listing = guestDownloads("""{"ok":true,"id":1,"path":"Download","more":false,
            "entries":[{"type":"f","name":"img\u202egnp.apk","size":8,"mtime":1},
                {"type":"f","name":"photo.png","size":10,"mtime":2}]}""")
        assertEquals(GuestDownload("photo.png", 10, 2), listing.files.single())
        assertTrue(listing.more)
    }

    @Test fun streamsWithoutKnownLengthAndEmptyFilesRoundTrip() {
        for (bytes in listOf(ByteArray(0), ByteArray(270001) { it.toByte() })) {
            for (size in listOf(-1L, bytes.size.toLong())) {
                val out = ByteArrayOutputStream()
                assertEquals(bytes.size.toLong(), copySelectedDocument(bytes.inputStream(), out, size))
                assertArrayEquals(bytes, out.toByteArray())
            }
        }
    }

    @Test fun partialOrGrowingDocumentDoesNotBecomeACompleteImport() {
        for (size in listOf(1L, 3L, 2147483649L)) {
            val error = assertThrows(GuestFileException::class.java) {
                copySelectedDocument(byteArrayOf(1, 2).inputStream(), ByteArrayOutputStream(), size)
            }
            assertEquals(if (size > 2147483648) GuestFileError.TOO_LARGE else GuestFileError.CHANGED, error.reason)
        }
        val lost = object : InputStream() {
            override fun read(): Int = throw IOException("provider closed")
        }
        assertThrows(IOException::class.java) { copySelectedDocument(lost, ByteArrayOutputStream(), -1) }
    }
}
