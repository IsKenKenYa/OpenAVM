// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestApkTest {
    @Test fun onlyShowsShortPlainArchiveText() {
        assertEquals("测试应用", apkDisplayText("  测试应用 "))
        assertEquals("1.6 β", apkDisplayText("1.6 β"))
        for (bad in listOf(null, "", "   ", "a".repeat(81), "label\nOK", "label\u0000", "x\u202ey",
            "first\u2028second", "aa\u2066bb")) {
            assertNull(apkDisplayText(bad))
        }
    }

    @Test fun comparesVersionCodesWithoutAssumingAnUnknownAppIsNew() {
        val apk = GuestApk("org.example.app", 7, 1024, "d".repeat(64), "f".repeat(32),
            AppOsSource.Gsi, versionName = "1.6")
        assertNull(apk.change)
        assertEquals(GuestApk.Change.UPDATE, apk.copy(installedVersion = 6).change)
        assertEquals(GuestApk.Change.SAME_VERSION, apk.copy(installedVersion = 7).change)
        assertEquals(GuestApk.Change.DOWNGRADE, apk.copy(installedVersion = Long.MAX_VALUE).change)
        assertEquals(GuestApk.Change.UPDATE, apk.copy(version = Long.MAX_VALUE, installedVersion = 0).change)
    }

    @Test fun cacheNamesOnlyAcceptOneLowercaseNonce() {
        val nonce = "0123456789abcdef".repeat(2)
        assertEquals("openavm-import-$nonce.apk", guestApkFileName(nonce))
        for (bad in listOf("", nonce.dropLast(1), nonce.uppercase(), "$nonce.apk", "../$nonce", "$nonce\n")) {
            assertThrows(IllegalArgumentException::class.java) { guestApkFileName(bad) }
        }
    }

    @Test fun invalidPackageIdentitiesAreRejected() {
        validateGuestApkInfo("com.example.App_2", 0, signed = true, split = false)
        validateGuestApkInfo("a." + "b".repeat(221), Long.MAX_VALUE, signed = true, split = false)
        for (name in listOf("android", ".example", "a..b", "a.b.", "a.b-1", "a.0", "a._b", "a.b\n", "a.b;id",
            "a/b.c", "a.b c", "a." + "b".repeat(222))) {
            assertThrows(name, IllegalArgumentException::class.java) {
                validateGuestApkInfo(name, 1, signed = true, split = false)
            }
        }
    }

    @Test fun requiresSigningInformationAndStandalonePackage() {
        assertThrows(IllegalArgumentException::class.java) {
            validateGuestApkInfo("com.example", 1, signed = false, split = false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateGuestApkInfo("com.example", 1, signed = true, split = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateGuestApkInfo("com.example", -1, signed = true, split = false)
        }
    }

    @Test fun digestMatchesOnlyBytesCopiedFromTheProvider() {
        for (size in listOf(-1L, 3L)) {
            val output = ByteArrayOutputStream()
            val result = runBlocking {
                copyGuestApk("abc".byteInputStream(), size) { bytes, n -> output.write(bytes, 0, n) }
            }
            assertEquals(3L, result.first)
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", result.second)
            assertEquals("abc", output.toString("UTF-8"))
        }
    }

    @Test fun truncatedOversizedAndEmptySelectionsFail() {
        for (size in listOf(-2L, 0L, 2L, 4L, APK_LIMIT + 1L, Long.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { copyGuestApk("abc".byteInputStream(), size) { _, _ -> } }
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { copyGuestApk("".byteInputStream(), -1L) { _, _ -> } }
        }
    }

    @Test fun readProgressTracksCommittedBytesAndFinishesOnlyAfterEof() {
        val updates = mutableListOf<Int>()
        val total = 512L * 1024
        var written = 0L
        runBlocking {
            copyGuestApk(ZeroStream(total), total, onProgress = { percent ->
                assertEquals((written * 100 / total).toInt(), percent)
                updates += percent
            }) { _, n -> written += n }
        }
        assertTrue(updates.zipWithNext().all { (first, next) -> first < next })
        assertEquals(100, updates.last())
        updates.clear()
        runBlocking {
            copyGuestApk(ZeroStream(total), -1L, onProgress = { updates += it }) { _, _ -> }
        }
        assertEquals(listOf(100), updates)
        for (actual in listOf(total - 1, total + 1)) {
            updates.clear()
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking {
                    copyGuestApk(ZeroStream(actual), total, onProgress = { updates += it }) { _, _ -> }
                }
            }
            assertTrue(100 !in updates)
        }
    }

    @Test fun aPipeWithoutLengthCanReachTheLimitButCannotCrossIt() {
        val limit = 512L * 1024 * 1024
        val count = runBlocking { copyGuestApk(ZeroStream(limit), -1L) { _, _ -> }.first }
        assertEquals(limit, count)
        var written = 0L
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { copyGuestApk(ZeroStream(limit + 1), -1L) { _, n -> written += n } }
        }
        assertEquals(limit, written)
    }

    @Test fun storageBudgetIncludesCacheStagingAndTheInstalledCopy() {
        for (bytes in listOf(1L, 184L * 1024 * 1024, APK_LIMIT)) {
            assertTrue(guestApkFits(bytes, bytes * 3, cached = false))
            assertFalse(guestApkFits(bytes, bytes * 3 - 1, cached = false))
            assertTrue(guestApkFits(bytes, bytes * 2, cached = true))
            assertFalse(guestApkFits(bytes, bytes * 2 - 1, cached = true))
        }
        assertFalse(guestApkFits(Long.MAX_VALUE, Long.MAX_VALUE, cached = false))
    }

    @Test fun lowSpaceRejectsKnownSizesBeforeReadingAndPipesBeforeWriting() {
        val unreadable = object : InputStream() {
            override fun read(): Int = throw AssertionError("unexpected read")
        }
        val noWrite: (ByteArray, Int) -> Unit = { _, _ -> throw AssertionError("unexpected write") }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { copyGuestApk(unreadable, APK_LIMIT, APK_LIMIT * 3 - 1, write = noWrite) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { copyGuestApk(unreadable, APK_LIMIT + 1, write = noWrite) }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { copyGuestApk(ZeroStream(4), -1L, 9L, write = noWrite) }
        }
        assertEquals(3L, runBlocking { copyGuestApk(ZeroStream(3), -1L, 9L) { _, _ -> }.first })
    }

    @Test fun sinkErrorsAndCancellationStopCopying() {
        assertThrows(IOException::class.java) {
            runBlocking { copyGuestApk(ZeroStream(123), 123) { _, _ -> throw IOException("write failed") } }
        }
        var writes = 0
        assertThrows(CancellationException::class.java) {
            runBlocking {
                copyGuestApk(ZeroStream(1024 * 1024), -1L) { _, _ ->
                    writes++
                    cancel()
                }
            }
        }
        assertEquals(1, writes)
    }

    private class ZeroStream(private var left: Long) : InputStream() {
        override fun read(): Int = error("Expected buffered reads")
        override fun read(bytes: ByteArray, off: Int, len: Int): Int {
            if (left == 0L) return -1
            val n = minOf(left, len.toLong()).toInt()
            bytes.fill(0, off, off + n)
            left -= n
            return n
        }
    }
}
