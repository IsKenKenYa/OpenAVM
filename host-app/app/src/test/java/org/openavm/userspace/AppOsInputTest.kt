// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import android.view.MotionEvent
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openavm.userspace.AppOsInputMotion.Point

class AppOsInputTest {
    @Test fun disabledInputDoesNotCreateOrAdvertiseASocket() {
        val builder = ProcessBuilder("init")
        builder.environment().clear()
        val result = runBlocking {
            withAppOsInput(builder, "run", null) {
                assertTrue(builder.environment().isEmpty())
                17
            }
        }
        assertEquals(17, result)
        assertTrue(builder.environment().isEmpty())
    }

    @Test fun onlyAcceptsControlFromTheSameUidAndMatchingKernelPid() {
        val header = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x58464741).putInt(1).putLong(731).array()
        assertTrue(validAppOsInputPeer(header, 731, 10235, 10235))
        assertFalse(validAppOsInputPeer(header, 731, 2000, 10235))
        assertFalse(validAppOsInputPeer(header, 732, 10235, 10235))
        assertFalse(validAppOsInputPeer(header, 0, 10235, 10235))
        assertFalse(validAppOsInputPeer(header.copyOf(15), 731, 10235, 10235))
        assertFalse(validAppOsInputPeer(header.copyOf(17), 731, 10235, 10235))
        for (i in header.indices) {
            val invalid = header.clone()
            invalid[i] = (invalid[i].toInt() xor 1).toByte()
            assertFalse(validAppOsInputPeer(invalid, 731, 10235, 10235))
        }
    }

    @Test fun coordinatesInsideImageOnly() {
        assertNull(appOsInputAxis(15.999f, 16, 101))
        assertEquals(0f, appOsInputAxis(16f, 16, 101))
        assertEquals(0.5f, appOsInputAxis(66f, 16, 101))
        assertEquals(1f, appOsInputAxis(116f, 16, 101))
        assertEquals(1f, appOsInputAxis(116.5f, 16, 101))
        assertNull(appOsInputAxis(117f, 16, 101))
        assertNull(appOsInputAxis(16f, 16, 0))
        assertNull(appOsInputAxis(Float.NaN, 16, 101))
        assertNull(appOsInputAxis(Float.POSITIVE_INFINITY, 16, 101))
    }

    @Test(timeout = 3_000) fun stalledWriterKeepsOrdinarySamplesLatestMoveAndGestureBoundaries() = runBlocking {
        val queue = AppOsInputQueue()
        val expected = mutableListOf<ByteArray>()
        fun offer(value: Int, move: Boolean = false, keep: Boolean = true) {
            val batch = byteArrayOf(value.toByte())
            assertTrue(queue.offer(batch, move))
            if (keep) expected += batch
        }
        offer(0) // DOWN
        for (i in 1..10) offer(i, move = true)
        repeat(200) { offer(it, move = true, keep = it == 199) }
        offer(11) // POINTER_DOWN
        repeat(200) { offer(it, move = true, keep = it == 199) }
        offer(12) // POINTER_UP
        offer(13, move = true)
        offer(14) // CANCEL
        offer(15) // key
        offer(16) // next DOWN
        offer(17, move = true)
        offer(18) // UP
        for (frame in expected) assertSame(frame, queue.next())
        // Draining restores ordinary sampling and must not strand the next wake-up.
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { queue.next() }
        assertFalse(waiting.isCompleted)
        val next = byteArrayOf(19)
        assertTrue(queue.offer(next))
        assertSame(next, waiting.await())
        queue.cancel()
        assertNull(queue.next())
    }

    @Test(timeout = 3_000) fun fullTransitionQueueFailsClosedAndCancellationDiscardsOldInput() = runBlocking {
        val queue = AppOsInputQueue()
        repeat(32) { assertTrue(queue.offer(byteArrayOf(it.toByte()))) }
        assertFalse(queue.offer(byteArrayOf(32)))
        assertFalse(queue.offer(byteArrayOf(33), move = true))
        queue.cancel()
        assertNull(queue.next())
        assertFalse(queue.offer(byteArrayOf(34)))
        val idle = AppOsInputQueue()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { idle.next() }
        idle.cancel()
        assertNull(waiting.await())
    }

    @Test fun preservesFinalDragPositionButDoesNotMoveOnStationaryTap() {
        val input = AppOsTouchReports()
        val codec = AppOsInputMotion()
        val start = Point(24, 0.1f, 0.2f, 1f)
        for (x in listOf(0.1f, 0.9f)) {
            assertArrayEquals(codec.down(24, start.x, start.y, 1f),
                input.encode(MotionEvent.ACTION_DOWN, 0, listOf(start)))
            val end = start.copy(x = x, pressure = 0f)
            val move = if (start.x == x) byteArrayOf() else requireNotNull(codec.move(listOf(end)))
            assertArrayEquals(move + requireNotNull(codec.up(24)),
                input.encode(MotionEvent.ACTION_UP, 0, listOf(end)))
            assertFalse(input.active)
        }
    }

    @Test fun updatesAllFingersBeforeReorderedPointerTransitionsAndKeepsTwoReports() {
        val input = AppOsTouchReports()
        val codec = AppOsInputMotion()
        val first = Point(11, 0f, 0.2f, 1f)
        val drag = first.copy(x = 0.5f)
        val second = Point(31, 1f, 0.7f, 1f)
        assertArrayEquals(codec.down(11, 0f, 0.2f, 1f),
            input.encode(MotionEvent.ACTION_DOWN, 0, listOf(first)))
        assertArrayEquals(requireNotNull(codec.move(listOf(drag))) + requireNotNull(codec.down(31, 1f, 0.7f, 1f)),
            input.encode(MotionEvent.ACTION_POINTER_DOWN, 0, listOf(second, drag)))
        val moved = listOf(drag.copy(x = 0.6f), second.copy(y = 0.8f))
        assertArrayEquals(codec.move(moved), input.encode(MotionEvent.ACTION_MOVE, 0, moved))
        val lift = listOf(moved[1].copy(x = 0.8f, pressure = 0f), moved[0].copy(y = 0.6f))
        assertArrayEquals(requireNotNull(codec.move(lift)) + requireNotNull(codec.up(31)),
            input.encode(MotionEvent.ACTION_POINTER_UP, 0, lift))
        assertTrue(input.active)
        assertArrayEquals(codec.up(11), input.encode(MotionEvent.ACTION_UP, 0, listOf(lift[1])))
        assertFalse(input.active)
    }

    @Test fun inconsistentTransitionDoesNotMutateSlotsAndCancellationRejectsOldPointerSamples() {
        val input = AppOsTouchReports()
        val first = Point(8, 0f, 0f, 1f)
        val second = first.copy(id = 12)
        requireNotNull(input.encode(MotionEvent.ACTION_DOWN, 0, listOf(first)))
        assertNull(input.encode(MotionEvent.ACTION_POINTER_DOWN, 1, listOf(first.copy(id = 3), second)))
        requireNotNull(input.encode(MotionEvent.ACTION_POINTER_DOWN, 1, listOf(first, second)))
        assertNull(input.encode(MotionEvent.ACTION_POINTER_UP, 1, listOf(second, second)))
        assertNull(input.encode(MotionEvent.ACTION_UP, 0, listOf(second)))
        assertEquals(5 * 32, requireNotNull(input.cancel()).size)
        assertNull(input.encode(MotionEvent.ACTION_MOVE, 0, listOf(first, second)))
        assertNull(input.encode(MotionEvent.ACTION_UP, 0, listOf(first)))
        assertFalse(input.active)
        requireNotNull(input.encode(MotionEvent.ACTION_DOWN, 0, listOf(first)))
    }
}
