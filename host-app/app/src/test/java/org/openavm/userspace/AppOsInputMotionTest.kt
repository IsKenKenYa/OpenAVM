// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openavm.userspace.AppOsInputMotion.Point

class AppOsInputMotionTest {
    @Test fun gpioKeysUseGuestLayoutAndReleaseInOneBatch() {
        val allowed = mapOf(
            GuestKey.POWER to 116, GuestKey.WAKEUP to 143, GuestKey.BACK to 158,
            GuestKey.HOME to 172, GuestKey.RECENTS to 580,
        )
        assertEquals(allowed.keys, GuestKey.entries.toSet())
        for ((key, code) in allowed) {
            val report = ByteBuffer.wrap(requireNotNull(motion.keyTap(key))).order(ByteOrder.LITTLE_ENDIAN)
            for (value in 1L downTo 0L) {
                for ((event, state) in listOf((0x10000L + code) to value, 0L to 0L)) {
                    assertEquals(19, report.int)
                    assertEquals(0, report.int)
                    assertEquals(event, report.long)
                    assertEquals(state, report.long)
                    assertEquals(0L, report.long)
                }
            }
            assertFalse(report.hasRemaining())
        }
    }

    @Test fun navigationDoesNotInterruptTouch() {
        motion.down(3, 0.5f, 0.5f, 1f)
        for (key in GuestKey.entries) assertNull(motion.keyTap(key))
        assertTrue(motion.active)
        motion.up(3)
        assertTrue(motion.keyTap(GuestKey.HOME) != null)
    }

    private val motion = AppOsInputMotion()

    private fun records(bytes: ByteArray?, vararg axes: Pair<Int, Int>) {
        val b = ByteBuffer.wrap(requireNotNull(bytes)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals((axes.size + 1) * 32, b.remaining())
        for ((code, value) in axes.toList() + (0 to 0)) {
            assertEquals(19, b.int)
            assertEquals(0, b.int)
            assertEquals(code, b.short.toInt())
            assertEquals(if (code == 0) 0 else 3, b.short.toInt())
            assertEquals(1, b.int)
            assertEquals(value.toLong(), b.long)
            assertEquals(0L, b.long)
        }
        assertFalse(b.hasRemaining())
    }

    @Test fun encodesTouchOnlyWithBoundedAxesAndSignedLift() {
        assertFalse(motion.active)
        records(motion.down(31, 0f, 1f, 0f),
            0x2f to 0, 0x39 to 0, 0x35 to 0, 0x36 to 32767, 0x3a to 1)
        assertTrue(motion.active)
        records(motion.move(listOf(Point(31, 0.5f, 0.25f, 1.5f))),
            0x2f to 0, 0x35 to 16384, 0x36 to 8192, 0x3a to 1024)
        records(motion.up(31), 0x2f to 0, 0x39 to -1)
        assertFalse(motion.active)
        assertNull(motion.up(31))
        assertNull(motion.cancel())
    }

    @Test fun reorderedPointersKeepSlotsAndReuseGetsANewTrackingId() {
        motion.down(30, 0f, 0f, 1f)
        motion.down(2, 0f, 0f, 1f)
        records(motion.move(listOf(Point(2, 1f, 0f, 0.5f), Point(30, 0f, 1f, 0.25f))),
            0x2f to 1, 0x35 to 32767, 0x36 to 0, 0x3a to 512,
            0x2f to 0, 0x35 to 0, 0x36 to 32767, 0x3a to 256)
        records(motion.up(30), 0x2f to 0, 0x39 to -1)
        assertTrue(motion.active)
        records(motion.down(5, 1f, 1f, 1f),
            0x2f to 0, 0x39 to 2, 0x35 to 32767, 0x36 to 32767, 0x3a to 1024)
        records(motion.cancel(), 0x2f to 0, 0x39 to -1, 0x2f to 1, 0x39 to -1)
        assertFalse(motion.active)
    }

    @Test fun rejectsInvalidContactsBeforeMutation() {
        for (id in listOf(-1, 32, Int.MAX_VALUE)) {
            assertNull(motion.down(id, 0f, 0f, 0f))
            assertNull(motion.up(id))
        }
        for (invalid in listOf(Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, -0.01f)) {
            assertNull(motion.down(1, invalid, 0f, 0f))
            assertNull(motion.down(1, 0f, invalid, 0f))
            assertNull(motion.down(1, 0f, 0f, invalid))
        }
        assertNull(motion.down(1, 1.01f, 0f, 0f))
        assertNull(motion.down(1, 0f, 1.01f, 0f))
        assertFalse(motion.active)
        records(motion.down(31, 0f, 0f, 0f), 0x2f to 0, 0x39 to 0, 0x35 to 0, 0x36 to 0, 0x3a to 1)
        assertNull(motion.down(31, 0f, 0f, 1f))
        assertNull(motion.up(-1))
        motion.down(0, 0f, 0f, 0f)
        val first = Point(31, 0.25f, 0f, 1f)
        assertNull(motion.move(emptyList()))
        assertNull(motion.move(listOf(first)))
        assertNull(motion.move(listOf(first, first)))
        assertNull(motion.move(listOf(first, first.copy(id = 4))))
        assertNull(motion.move(listOf(first, first.copy(id = 0, pressure = Float.NaN))))
        records(motion.cancel(), 0x2f to 0, 0x39 to -1, 0x2f to 1, 0x39 to -1)
    }

    @Test fun rejectsEleventhContactAndCancelsAllSlotsInOneBatch() {
        for (id in 31 downTo 22) assertTrue(motion.down(id, 0f, 0f, 1f) != null)
        assertNull(motion.down(0, 0f, 0f, 1f))
        val releases = (0..9).flatMap { listOf(0x2f to it, 0x39 to -1) }
        records(motion.cancel(), *releases.toTypedArray())
        assertFalse(motion.active)
        records(motion.down(0, 0f, 0f, 1f),
            0x2f to 0, 0x39 to 10, 0x35 to 0, 0x36 to 0, 0x3a to 1024)
    }

    @Test fun trackingWrapSkipsAStillHeldFinger() {
        motion.down(4, 0f, 0f, 1f)
        repeat(65535) {
            motion.down(5, 0f, 0f, 1f)
            motion.up(5)
        }
        records(motion.down(5, 0f, 0f, 1f),
            0x2f to 1, 0x39 to 1, 0x35 to 0, 0x36 to 0, 0x3a to 1024)
    }

    @Test fun cancelAfterReorderedMultiTouchReleasesEverySlotAndAcceptsNewInput() {
        val multi = AppOsInputMotion()
        for (id in listOf(9, 2, 31, 0)) assertTrue(multi.down(id, 0.25f, 0.75f, 1f) != null)
        assertTrue(multi.move(listOf(
            Point(31, 1f, 0f, 1f), Point(0, 0f, 1f, 1f),
            Point(9, 0.5f, 0.5f, 1f), Point(2, 1f, 1f, 1f),
        )) != null)
        val release = requireNotNull(multi.cancel())
        val report = ByteBuffer.wrap(release).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(9, report.remaining() / 32)
        for (slot in 0..3) {
            assertEquals(19, report.int)
            assertEquals(0, report.int)
            assertEquals(0x2f, report.short.toInt())
            assertEquals(3, report.short.toInt())
            assertEquals(1, report.int)
            assertEquals(slot.toLong(), report.long)
            assertEquals(0L, report.long)
            assertEquals(19, report.int)
            assertEquals(0, report.int)
            assertEquals(0x39, report.short.toInt())
            assertEquals(3, report.short.toInt())
            assertEquals(1, report.int)
            assertEquals(-1L, report.long)
            assertEquals(0L, report.long)
        }
        // EV_SYN / SYN_REPORT
        assertEquals(19, report.int)
        assertEquals(0, report.int)
        assertEquals(0, report.short.toInt())
        assertEquals(0, report.short.toInt())
        assertEquals(1, report.int)
        assertEquals(0L, report.long)
        assertEquals(0L, report.long)
        assertFalse(report.hasRemaining())
        assertFalse(multi.active)
        assertNull(multi.move(listOf(Point(9, 0.5f, 0.5f, 1f))))
        assertTrue(multi.keyTap(GuestKey.BACK) != null)
        assertTrue(multi.down(9, 0f, 0f, 1f) != null)
    }
}
