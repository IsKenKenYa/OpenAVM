// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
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
