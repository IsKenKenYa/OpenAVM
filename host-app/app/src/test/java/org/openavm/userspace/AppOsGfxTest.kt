// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import com.jacksonlin.labs.appos.Main
import java.lang.reflect.Modifier
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AppOsGfxTest {
    @Test fun reportRejectsRawDiagnosticsAndNeverTreatsMissingReadCountersAsZero() {
        val initial = JSONObject().put("buffer_reads", 4).put("sessions", 1)
        val status = JSONObject().put("driver", "Translator (Adreno (TM) 830) /path/private")
            .put("buffer_reads", 6).put("sessions", 2).put("error", "private")
        val summary = status.gfxReport(initial, 144)
        assertTrue(summary.contains("driver=Adreno-830"))
        assertTrue(summary.contains("buffer_reads=2"))
        assertTrue(summary.contains("display_reads=unknown"))
        assertFalse(summary.contains("private"))
    }

    @Test fun rendererEvidenceBelongsToTheNewSession() {
        fun status(session: Int, posts: Int, posted: Boolean) = JSONObject()
            .put("sessions", session).put("posted", posted).put("compose_posts", posts).put("native_swaps", posts)
        val first = status(1, 3, true)
        assertTrue(first.newDesktopPost(status(0, 0, false)))
        assertFalse(status(1, 4, true).newDesktopPost(first))
        assertFalse(status(2, 3, true).newDesktopPost(first))
        assertFalse(status(2, 4, false).newDesktopPost(first))
        assertTrue(status(2, 4, true).newDesktopPost(first))
        assertFalse(status(2, 4, true).put("native_swaps", 3).put("native_swap_fails", 1).newDesktopPost(first))
        val legacy = status(2, 4, true).apply { remove("native_swaps") }.put("egl_swaps", 4)
        assertFalse(legacy.newDesktopPost(first))
        assertFalse(status(2, 4, true).newDesktopPost(legacy))
    }

    @Test fun platformSwapTimingSeparatesLockAcquisitionAndFailedCalls() {
        fun sample(swaps: Int, fails: Int, lock: Long, swap: Long) = JSONObject()
            .put("native_swaps", swaps).put("native_swap_fails", fails)
            .put("egl_lock_us", lock).put("native_swap_us", swap)
        val first = sample(12, 2, 23, 3_000_000_000)
        val report = sample(14, 3, 48, 3_000_004_200).gfxReport(first, 144)
        assertTrue(report.contains("native_swaps=2"))
        assertTrue(report.contains("native_swap_fails=1"))
        assertTrue(report.contains("egl_lock_us=25"))
        assertTrue(report.contains("native_swap_us=4200"))
        assertTrue(sample(0, 0, 0, 0).gfxReport(first, 144).contains("native_swap_us=unknown"))
    }

    @Test fun smallerReadsRemainVisibleAndResetCountersDoNotLookLikeZero() {
        val before = JSONObject().put("read_pixels", 11).put("display_reads", 1)
            .put("buffer_reads", 4).put("surface_fences", 42)
        val after = JSONObject().put("read_pixels", 11 + 2 * 320 * 568).put("display_reads", 1)
            .put("buffer_reads", 6).put("surface_fences", 1)
        val report = after.gfxReport(before, 144)
        assertTrue(report.contains("read_pixels=363520"))
        assertTrue(report.contains("buffer_reads=2"))
        assertTrue(report.contains("display_reads=0"))
        assertTrue(report.contains("surface_fences=unknown"))
    }

    @Test fun staticBindingsMatchAppOsJniWithoutLoadingNativeLibraries() {
        val cls = Main::class.java
        val int = Int::class.javaPrimitiveType!!
        val ints = IntArray::class.java
        fun binding(name: String, result: Class<*>, vararg args: Class<*>) {
            val method = cls.getDeclaredMethod(name, *args)
            assertEquals(result, method.returnType)
            assertTrue(Modifier.isStatic(method.modifiers))
            assertEquals(name.startsWith("gfx"), Modifier.isNative(method.modifiers))
        }
        binding("gfxStart", int, Any::class.java, int, int, int, String::class.java)
        binding("gfxSetWindow", int, Any::class.java)
        binding("gfxStatus", String::class.java)
        binding("gfxInput", int, ints, int)
        binding("gesture", int, ints)
        binding("readback", ints, ints)
        assertEquals(-1, Main.gesture(IntArray(4)))
        assertArrayEquals(intArrayOf(-1), Main.readback(IntArray(2)))
    }

    @Test fun keyTapKeepsBothGpioReports() {
        val tap = requireNotNull(AppOsInputMotion().keyTap(GuestKey.RECENTS))
        assertArrayEquals(
            intArrayOf(0, 1, 580, 1, 0, 0, 0, 0, 0, 1, 580, 0, 0, 0, 0, 0),
            appOsGfxQuads(tap),
        )
    }

    @Test fun touchKeepsDevicePressureAndSignedTrackingRelease() {
        val motion = AppOsInputMotion()
        val down = requireNotNull(motion.down(9, 0f, 1f, 0.5f))
        val up = requireNotNull(motion.up(9))
        assertArrayEquals(
            intArrayOf(
                1, 3, 0x2f, 0, 1, 3, 0x39, 0, 1, 3, 0x35, 0, 1, 3, 0x36, 32767,
                1, 3, 0x3a, 512, 1, 0, 0, 0, 1, 3, 0x2f, 0, 1, 3, 0x39, -1, 1, 0, 0, 0,
            ),
            appOsGfxQuads(down + up),
        )
    }

    @Test fun malformedRecordFailsBeforeJni() {
        val tap = requireNotNull(AppOsInputMotion().keyTap(GuestKey.HOME))
        assertThrows(IllegalArgumentException::class.java) { appOsGfxQuads(tap.copyOf(tap.size - 1)) }
        for (offset in listOf(0, 4, 12, 20, 24)) {
            val bad = tap.copyOf()
            bad[offset] = 2
            assertThrows(IllegalArgumentException::class.java) { appOsGfxQuads(bad) }
        }
    }
}
