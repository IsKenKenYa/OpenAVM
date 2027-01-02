// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestInstallTest {
    private val apk = GuestApk("org.example.test", 42, APK_LIMIT, "d".repeat(64), "f".repeat(32), AppOsSource.Gsi)

    @Test fun requestBodyIsBoundedAsciiAndExcludesApkMetadata() {
        val data = guestInstallTicket(apk.copy(packageName = "bad;\n", versionName = "invalid file name"))
        assertEquals("${apk.token} 536870912 ${apk.sha256}", data.toString(Charsets.US_ASCII))
        assertEquals(107, data.size)
    }

    @Test fun openingIsOptInAndOnlyAcceptsTheParsedPackageId() {
        val launch = apk.copy(openAfterInstall = true, label = "ignored; other")
        assertEquals(
            "${apk.token} ${apk.size} ${apk.sha256} open=org.example.test",
            guestInstallTicket(launch).toString(Charsets.US_ASCII),
        )
        assertEquals(336, guestInstallTicket(launch.copy(packageName = "a." + "z".repeat(221))).size)
        for (bad in listOf("a.b;z", "a.b\n", "a.b -g", "android", "a..z", "a." + "x".repeat(222))) {
            assertThrows(IllegalArgumentException::class.java) {
                guestInstallTicket(launch.copy(packageName = bad))
            }
        }
    }

    @Test fun largerStandalonePackagesUseTheSameTicketFormat() {
        for (size in listOf(134_217_729L, 184L * 1024 * 1024)) {
            val ticket = guestInstallTicket(apk.copy(size = size))
            assertEquals("${apk.token} $size ${apk.sha256}", ticket.toString(Charsets.US_ASCII))
        }
    }

    @Test fun cannotInsertPathsOrFlags() {
        listOf(
            apk.copy(token = "../x"), apk.copy(token = "F".repeat(32)), apk.copy(size = 0),
            apk.copy(size = APK_LIMIT + 1), apk.copy(sha256 = "g".repeat(64)), apk.copy(sha256 = apk.sha256 + "\n"),
        ).forEach { bad -> assertThrows(IllegalArgumentException::class.java) { guestInstallTicket(bad) } }
    }

    @Test fun previousInstallDoesNotProveThisOneSucceeded() {
        listOf(null, 1, 0, '2'.code).forEach {
            assertEquals(GuestInstallStatus.UNCONFIRMED, guestInstallVerdict(it) { error("unexpected lookup") })
        }
        assertEquals(GuestInstallStatus.REJECTED, guestInstallVerdict('0'.code) { error("unexpected lookup") })
        assertEquals(GuestInstallStatus.MISMATCH, guestInstallVerdict('1'.code) { false })
        assertEquals(GuestInstallStatus.VERIFIED, guestInstallVerdict('1'.code) { true })
        assertEquals(GuestInstallStatus.VERIFIED, guestInstallVerdict('N'.code) { true })
        assertEquals(GuestInstallStatus.MISMATCH, guestInstallVerdict('N'.code) { false })
    }


    @Test fun splitTicketBindsBaseAndEverySplitInNameOrder() {
        val baseToken = "0".repeat(32)
        val abiToken = "1".repeat(32)
        val densityToken = "2".repeat(32)
        val abi = GuestApkPart("config.arm64_v8a", 40, "a".repeat(64), abiToken)
        val density = GuestApkPart("config.xxhdpi", 60, "b".repeat(64), densityToken)
        val multi = GuestApk("org.example.test", 42, 200, "c".repeat(64), baseToken, AppOsSource.Gsi,
            splits = listOf(density, abi))
        // The Rust ticket reader independently verifies this canonical set.
        assertEquals("94cd2dd0c5d1ad48ab58825c86f919c804da0dbc917c35bd09749c094dce1a3f", multi.setDigest)
        val header = "set $baseToken 100 ${multi.sha256} ${guestApkSetDigest(multi.parts)} 2"
        val expected = listOf(
            header,
            "config.arm64_v8a $abiToken 40 ${abi.sha256}",
            "config.xxhdpi $densityToken 60 ${density.sha256}",
        ).joinToString("\n")
        assertEquals(expected, guestInstallTicket(multi).toString(Charsets.US_ASCII))
        val withOpen = listOf(
            header + " open=org.example.test",
            "config.arm64_v8a $abiToken 40 ${abi.sha256}",
            "config.xxhdpi $densityToken 60 ${density.sha256}",
        ).joinToString("\n")
        assertEquals(withOpen, guestInstallTicket(multi.copy(openAfterInstall = true)).toString(Charsets.US_ASCII))
    }

    @Test fun splitTicketsRejectInvalidSetsAndStayBounded() {
        val abi = GuestApkPart("config.arm64_v8a", 40, "a".repeat(64), "1".repeat(32))
        val multi = GuestApk("org.example.test", 42, 200, "c".repeat(64), "0".repeat(32), AppOsSource.Gsi,
            splits = listOf(abi))
        val bad = listOf(
            multi.copy(splits = listOf(abi, abi.copy(token = "2".repeat(32)))),
            multi.copy(splits = listOf(abi.copy(splitName = "base"))),
            multi.copy(splits = listOf(abi.copy(splitName = "bad/name"))),
            multi.copy(splits = listOf(abi.copy(token = "../x"))),
            multi.copy(splits = listOf(abi.copy(token = multi.token))),
            multi.copy(splits = listOf(abi, abi.copy(splitName = "config.xxhdpi"))),
            multi.copy(splits = listOf(abi.copy(sha256 = "g".repeat(64)))),
            multi.copy(size = 40),
            multi.copy(size = APK_LIMIT + 1),
            multi.copy(openAfterInstall = true, packageName = "bad;\n"),
        )
        bad.forEachIndexed { index, apk ->
            assertThrows("case $index", IllegalArgumentException::class.java) { guestInstallTicket(apk) }
        }
        val maxSplits = (0 until 63).map { i ->
            val name = "%03d".format(i) + "x".repeat(97)
            GuestApkPart(name, 1, "a".repeat(64), "%032x".format(i + 1))
        }
        val largest = GuestApk("org.example.test", 42, 64, "c".repeat(64), "0".repeat(32), AppOsSource.Gsi,
            splits = maxSplits)
        val ticket = guestInstallTicket(largest)
        assertTrue(ticket.size in 1..(16 * 1024))
        assertThrows(IllegalArgumentException::class.java) {
            guestInstallTicket(largest.copy(splits = maxSplits + GuestApkPart("extra", 1, "a".repeat(64), "f".repeat(32))))
        }
    }

    @Test fun verdictSeparatesInstallSuccessFromForegroundEvidence() {
        assertEquals(GuestInstallStatus.OPEN_REQUESTED,
            guestInstallVerdict('F'.code, openAfterInstall = true) { true })
        assertEquals(GuestInstallStatus.MISMATCH,
            guestInstallVerdict('F'.code, openAfterInstall = true) { false })
        assertEquals(GuestInstallStatus.OPEN_FAILED,
            guestInstallVerdict('N'.code, openAfterInstall = true) { true })
        assertEquals(GuestInstallStatus.MISMATCH,
            guestInstallVerdict('N'.code, openAfterInstall = true) { false })
        assertEquals(GuestInstallStatus.OPEN_FAILED,
            guestInstallVerdict('1'.code, openAfterInstall = true) { true })
        assertEquals(GuestInstallStatus.VERIFIED,
            guestInstallVerdict('F'.code, openAfterInstall = false) { true })
        assertEquals(GuestInstallStatus.REJECTED,
            guestInstallVerdict('0'.code, openAfterInstall = true) { error("unexpected lookup") })
    }
    @Test fun diagnosticRecordsAreAllowlisted() {
        val log = """
            appos-kernel: install verified
            appos-kernel: install command success=true
            appos-kernel: install verified unexpected
            appos-kernel: install command success=true private-package
            appos-kernel: install unavailable errno=22
        """.trimIndent()
        assertEquals(listOf("install verified", "install command success=true", "install unavailable errno=22"),
            AppOsRuntime.displayEvents(log, apk.token))
    }
}
