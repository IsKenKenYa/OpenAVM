// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestApkTest {
    @get:Rule val folder = TemporaryFolder()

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


    @Test fun splitNamesFollowThePlatformGrammar() {
        assertTrue(validApkSplitName("config.arm64_v8a"))
        assertTrue(validApkSplitName("feature_1"))
        assertTrue(validApkSplitName("a".repeat(100)))
        for (bad in listOf("", "base", "..", "a..b", ".a", "-a", "a/b", "a b", "a\n", "a".repeat(101))) {
            assertFalse(bad, validApkSplitName(bad))
        }
    }

    @Test fun splitSetsRequireOneBaseAndUniqueValidParts() {
        val base = GuestApkPart(null, 100, "a".repeat(64), "1".repeat(32))
        val split = GuestApkPart("config.arm64_v8a", 50, "b".repeat(64), "2".repeat(32))
        assertEquals(base, validateGuestApkSet(listOf(base, split)))
        assertEquals(base, validateGuestApkSet(listOf(split, base)))
        assertEquals(base.copy(token = ""),
            validateGuestApkSet(listOf(base.copy(token = ""), split.copy(token = "")), requireTokens = false))
        val badSets = listOf(
            listOf(split),
            listOf(base, base.copy(token = "3".repeat(32))),
            listOf(base, split, split.copy(token = "3".repeat(32))),
            listOf(base, split.copy(splitName = "base")),
            listOf(base, split.copy(splitName = "bad/name")),
            listOf(base, split.copy(size = 0)),
            listOf(base, split.copy(sha256 = "g".repeat(64))),
            listOf(base, split.copy(token = "../x")),
            listOf(base.copy(size = APK_LIMIT), split.copy(size = 1)),
            listOf(base.copy(size = APK_LIMIT + 1)),
            listOf(base) + (0 until 64).map { i ->
                GuestApkPart("s$i", 1, "b".repeat(64), "2".repeat(32))
            },
        )
        badSets.forEachIndexed { index, parts ->
            assertThrows("case $index", IllegalArgumentException::class.java) { validateGuestApkSet(parts) }
        }
    }

    @Test fun splitSetDigestIsCanonicalAndOrderIndependent() {
        val base = GuestApkPart(null, 100, "a".repeat(64), "1".repeat(32))
        val abi = GuestApkPart("config.arm64_v8a", 20, "b".repeat(64), "2".repeat(32))
        val density = GuestApkPart("config.xxhdpi", 30, "c".repeat(64), "3".repeat(32))
        val canonical = "base 100 ${base.sha256}\n" +
            "config.arm64_v8a 20 ${abi.sha256}\n" +
            "config.xxhdpi 30 ${density.sha256}\n"
        val expected = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.US_ASCII)).toHexString()
        assertEquals(expected, guestApkSetDigest(listOf(density, base, abi)))
        assertEquals(expected, guestApkSetDigest(listOf(abi, density, base)))
        assertFalse(expected == guestApkSetDigest(listOf(abi.copy(size = 21), density, base)))
        assertFalse(expected == guestApkSetDigest(listOf(abi.copy(splitName = "config.armeabi_v7a"), density, base)))
        assertFalse(expected == guestApkSetDigest(listOf(abi.copy(sha256 = "d".repeat(64)), density, base)))
    }

    @Test fun splitModelKeepsBaseAndTotalSizesDistinct() {
        val base = GuestApkPart(null, 100, "a".repeat(64), "1".repeat(32))
        val split = GuestApkPart("config.arm64_v8a", 50, "b".repeat(64), "2".repeat(32))
        val apk = GuestApk("org.example.app", 7, 150, base.sha256, base.token, AppOsSource.Gsi, splits = listOf(split))
        assertEquals(100L, apk.baseSize)
        assertEquals(150L, apk.totalSize)
        assertEquals(listOf(base, split), apk.parts)
        assertEquals(guestApkSetDigest(listOf(base, split)), apk.setDigest)
        val single = GuestApk("org.example.app", 7, 100, base.sha256, base.token, AppOsSource.Gsi)
        assertEquals(100L, single.baseSize)
        assertEquals(base.sha256, single.setDigest)
    }

    @Test fun launcherCountIsCarriedForConfirmation() {
        val apk = GuestApk("org.example.app", 7, 100, "a".repeat(64), "1".repeat(32), AppOsSource.Gsi)
        assertNull(apk.launcherCount)
        assertEquals(0, apk.copy(launcherCount = 0).launcherCount)
        assertEquals(2, apk.copy(launcherCount = 2).launcherCount)
    }

    @Test fun inspectionStagingMovesOrCopiesWithoutOverwriting() {
        val source = folder.newFile("source.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val destination = folder.root.resolve("staged.apk")
        val moved = stageInspectionFile(source, destination)
        assertEquals(InspectionFileMove.MOVED, moved)
        assertFalse(source.exists())
        assertArrayEquals(byteArrayOf(1, 2, 3), destination.readBytes())
        restoreInspectionFile(source, destination, moved)
        assertTrue(source.exists())
        assertFalse(destination.exists())
        assertArrayEquals(byteArrayOf(1, 2, 3), source.readBytes())

        val source2 = folder.newFile("source2.apk").apply { writeBytes(byteArrayOf(4, 5)) }
        val destination2 = folder.root.resolve("staged2.apk")
        val copied = stageInspectionFile(source2, destination2, move = { _, _ ->
            throw IOException("move unavailable")
        })
        assertEquals(InspectionFileMove.COPIED, copied)
        assertTrue(source2.exists())
        assertArrayEquals(byteArrayOf(4, 5), destination2.readBytes())
        restoreInspectionFile(source2, destination2, copied)
        assertTrue(source2.exists())
        assertFalse(destination2.exists())
        assertArrayEquals(byteArrayOf(4, 5), source2.readBytes())

        val occupied = folder.newFile("occupied.apk").apply { writeBytes(byteArrayOf(9)) }
        val source3 = folder.newFile("source3.apk").apply { writeBytes(byteArrayOf(7)) }
        assertThrows(IllegalArgumentException::class.java) { stageInspectionFile(source3, occupied) }
        assertArrayEquals(byteArrayOf(9), occupied.readBytes())
        assertArrayEquals(byteArrayOf(7), source3.readBytes())
    }

    @Test fun singleArchiveUsesTheFileAndSplitLookupKeepsBothSelectionOrders() {
        val base = folder.newFile("main.apk").apply { writeText("base") }
        val part = folder.newFile("feature.apk").apply { writeText("split") }
        withInspectionArchive(listOf(base)) { archive, paths ->
            assertEquals(base, archive)
            assertEquals(listOf(base), paths)
        }
        for (files in listOf(listOf(base, part), listOf(part, base))) {
            val expected = files.map { it.readText() }
            val staged = withInspectionArchive(files) { archive, paths ->
                assertTrue(archive.isDirectory)
                assertEquals(paths.toSet(), archive.listFiles()!!.toSet())
                assertEquals(expected, paths.map { it.readText() })
                archive
            }
            assertFalse(staged.exists())
            assertEquals(expected, files.map { it.readText() })
        }
    }

    @Test fun interruptedInspectionRestoresFilesAndDoesNotLeaveACacheDirectory() {
        val base = folder.newFile("base.apk").apply { writeText("original") }
        val part = folder.newFile("feature.apk").apply { writeText("feature") }
        assertThrows(CancellationException::class.java) {
            withInspectionArchive(listOf(base, part)) { _, _ -> throw CancellationException() }
        }
        assertThrows(IOException::class.java) {
            withInspectionArchive(listOf(base, folder.root.resolve("missing.apk"))) { _, _ ->
                error("unexpected inspection")
            }
        }
        assertEquals("original", base.readText())
        assertEquals("feature", part.readText())
        assertEquals(setOf(base, part), folder.root.listFiles()!!.toSet())
    }

    @Test fun mapsOnlyTheUnclaimedArchiveToTheBaseAcrossHostPathLayouts() {
        val selected = linkedSetOf("feature.apk", "base.apk", "config.apk")
        assertEquals("base.apk", selectedBasePath(selected, listOf("config.apk", "feature.apk")))
        assertEquals("single.apk", selectedBasePath(setOf("single.apk"), emptyList()))
        for (bad in listOf(listOf("config.apk"), listOf("feature.apk", "feature.apk"),
            listOf("config.apk", "other.apk"), selected.toList())) {
            assertThrows(IllegalArgumentException::class.java) { selectedBasePath(selected, bad) }
        }
    }

    @Test fun splitSpaceBudgetUsesInitialAvailableSpaceForTheWholeSet() {
        assertTrue(guestApkTotalFits(0, 100, 300))
        assertFalse(guestApkTotalFits(0, 100, 299))
        assertTrue(guestApkTotalFits(100, 200, 900))
        assertFalse(guestApkTotalFits(100, 200, 899))
        assertTrue(guestApkTotalFits(100, 100, 600))
        assertFalse(guestApkTotalFits(100, 100, 599))
        assertFalse(guestApkTotalFits(APK_LIMIT, 1, Long.MAX_VALUE))
    }

    @Test fun launcherEntriesRespectExportedAliasesAndTargets() {
        fun component(
            name: String,
            alias: Boolean = false,
            target: String? = null,
            enabled: Boolean = true,
            exported: Boolean = true,
            launcher: Boolean = true,
        ) = LauncherComponent(name, alias, target, enabled, exported, launcher)
        assertEquals(0, countLauncherEntries(emptyList()))
        assertEquals(1, countLauncherEntries(listOf(component("a.Main"))))
        assertEquals(0, countLauncherEntries(listOf(component("a.Main", exported = false))))
        assertEquals(0, countLauncherEntries(listOf(component("a.Main", enabled = false))))
        assertEquals(0, countLauncherEntries(listOf(component("a.Main", launcher = false))))
        assertEquals(2, countLauncherEntries(listOf(component("a.Main"), component("a.Second"))))
        assertEquals(1, countLauncherEntries(listOf(
            component("a.Main", exported = false, launcher = false),
            component("a.Alias", alias = true, target = "a.Main"),
        )))
        assertEquals(0, countLauncherEntries(listOf(
            component("a.Main", launcher = false),
            component("a.Alias", alias = true, target = "a.Main", exported = false),
        )))
        assertEquals(0, countLauncherEntries(listOf(
            component("a.Main", launcher = false),
            component("a.Alias", alias = true, target = "a.Missing"),
        )))
        assertEquals(0, countLauncherEntries(listOf(
            component("a.Main", enabled = false, launcher = false),
            component("a.Alias", alias = true, target = "a.Main"),
        )))
        assertEquals(0, countLauncherEntries(listOf(
            component("a.Alias1", alias = true, target = "a.Main", launcher = false),
            component("a.Alias2", alias = true, target = "a.Alias1"),
            component("a.Main", launcher = false),
        )))
        assertEquals(2, countLauncherEntries(listOf(
            component("a.Main"),
            component("a.Alias", alias = true, target = "a.Main"),
        )))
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
