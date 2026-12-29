// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppOsPreviewTest {
    @Test fun acceptsOnlyKnownGuestBackgroundServiceReceipts() {
        val suffix = "(pid 421) exited with status 14 oneshot service took 21.250000 seconds in background"
        val line = "[   23.132456] init: Service 'openavm-trim' $suffix"
        val log = listOf(line, "$line /data/secret", line.replace("trim", "other")).joinToString("\n")
        assertEquals(listOf("trim service $suffix"), AppOsRuntime.displayEvents(log, "a".repeat(32)))
    }

    @Test fun recordsTheTransitionFromRecordingToFallbackWithoutAcceptingArbitraryServices() {
        val prefix = "[    5.001234] init: "
        val valid = listOf(
            "... started service 'vendor.openavm-preview' has pid 41",
            "Service 'vendor.openavm-preview' (pid 41) exited with status 1",
            "... started service 'vendor.openavm-fallback' has pid 42",
            "Service 'vendor.openavm-fallback' (pid 42) received SIGKILL waiting took 0.004 seconds",
        )
        val invalid = listOf(
            valid[0].replace("vendor.", "vendorX"),
            valid[2].replace("vendor.", ""),
            valid[2].replace("fallback", "fallback-extra"),
            valid[3] + " /data/secret",
        )
        val log = (valid + invalid).joinToString("\n") { prefix + it }
        assertEquals(valid.map { prefix + it }, AppOsRuntime.bootRecord.findAll(log).map { it.value }.toList())
        assertEquals(listOf(
            "preview service has pid 41",
            "preview service (pid 41) exited with status 1",
            "fallback service has pid 42",
            "fallback service (pid 42) received SIGKILL waiting took 0.004 seconds",
        ), AppOsRuntime.displayEvents(log, "a".repeat(32)))
    }

    @Test fun standalonePreviewAndMaintenanceServicesKeepTheirOriginalLabels() {
        val log = listOf("preview", "install", "trim").joinToString("\n") {
            "[    1.000001] init: ... started service 'openavm-$it' has pid 9"
        }
        assertEquals(listOf("preview service has pid 9", "install service has pid 9", "trim service has pid 9"),
            AppOsRuntime.displayEvents(log, "a".repeat(32)))
    }

    @Test fun onlyKnownStreamEventsReachDiagnostics() {
        val lines = listOf("stream ready", "stream opened", "stream first frame",
            "stream closed frames=801", "stream failed errno=22", "stream refused writer")
        val input = (lines + listOf("stream failed errno=12 sensitive", "stream opened /data/path",
            "stream closed frames=1234567")).joinToString("\n") { "appos-kernel: $it" }
        assertEquals(lines, AppOsRuntime.displayEvents(input, "a".repeat(32)))
    }

    @Test fun frameCapDiagnosticsAreLimitedToKnownRates() {
        val expected = listOf("stream cap=display") +
            listOf(10, 20, 30, 60, 90, 120, 144, 165).map { "stream cap fps=$it" }
        val input = (expected + listOf("stream cap fps=0", "stream cap fps=300", "stream cap fps=10 extra"))
            .joinToString("\n") { "appos-kernel: $it" }
        assertEquals(expected, AppOsRuntime.displayEvents(input, "a".repeat(32)))
    }

    private fun header(width: Int, height: Int, format: Int = 1, color: Int = 1): ByteArray =
        ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(width).putInt(height).putInt(format).putInt(color).array()

    @Test fun onlyCanonicalBootIdsMayNameFiles() {
        val token = "0123456789abcdef0123456789abcdef"
        val id = "01234567-89ab-cdef-0123-456789abcdef"
        assertEquals(token, appOsPreviewToken(id))
        assertEquals(token, appOsPreviewToken(token))
        for (bad in listOf("", "../$token", "$token-", id.uppercase(), "$token\n",
            token.drop(1), token + "0", token.replace('f', 'z'), id.replace('-', '/'))) {
            assertNull(appOsPreviewToken(bad))
        }
    }

    @Test fun acceptsOnlyCompletePackedRgbaAndRgbx() {
        for (format in 1..2) for (color in 0..2) {
            val layout = AppOsPreviewFormat(3, 2, format, color)
            assertEquals(24, layout.bytes)
            val bytes = header(3, 2, format, color)
            assertEquals(layout, appOsPreviewHeader(bytes, 40))
            for (size in listOf(-1L, 0L, 16L, 39L, 41L, 48L, Long.MAX_VALUE)) {
                assertNull(appOsPreviewHeader(bytes, size))
            }
        }
    }

    @Test fun rejectsTruncationUnsupportedLayoutAndOverflow() {
        val good = header(4096, 1024)
        val limit = 16L + 4 * 1024 * 1024 * 4
        assertEquals(AppOsPreviewFormat(4096, 1024, 1, 1), appOsPreviewHeader(good, limit))
        for (bad in listOf(good.copyOf(15), good.copyOf(17), header(4096, 1024, 0),
            header(4096, 1024, 3), header(4096, 1024, 1, -1), header(4096, 1024, 1, 3),
            header(8192, 512), header(512, 8192), header(-4096, -1024))) {
            assertNull(appOsPreviewHeader(bad, limit))
        }
        assertNull(appOsPreviewHeader(header(0, 1), 16))
        assertNull(appOsPreviewHeader(header(1, 0), 16))
        assertNull(appOsPreviewHeader(header(Int.MIN_VALUE, 2), 16))
        assertNull(appOsPreviewHeader(header(4096, 1025), limit + 4096 * 4))
        assertNull(appOsPreviewHeader(header(1, 1).reversedArray(), 20))
    }
}
