// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AppOsDisplayTest {
    @Test fun blackFrameIgnoresPaddingButChecksEveryColorByteWithoutConsumingPixels() {
        for (order in listOf(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)) {
            val pixels = ByteBuffer.allocateDirect(20).order(order)
            pixels.putInt(-1).putInt(0).putInt(0).putInt(0).putInt(-1)
            pixels.position(4).limit(16)
            pixels.put(7, 0xff.toByte()).put(11, 0x78)
            assertTrue(isBlackAppOsFrame(pixels))
            for (index in 4 until 16) {
                if (index % 4 == 3) continue
                pixels.put(index, 1)
                assertFalse(isBlackAppOsFrame(pixels))
                pixels.put(index, 0)
            }
            assertEquals(4, pixels.position())
            assertEquals(16, pixels.limit())
            assertEquals(order, pixels.order())
        }
    }

    @Test fun emptyAndTruncatedFramesCannotTriggerWake() {
        for (length in listOf(0, 1, 2, 3, 7)) {
            assertFalse(isBlackAppOsFrame(ByteBuffer.allocate(length)))
        }
    }

    @Test fun countsCompleteSecondsIncludingIdleGapsWithoutExtrapolatingPartialFrames() {
        val peak = AppOsDeliveryPeak()
        assertEquals(0, peak.completedPeak(5000))
        for (t in listOf(5000L, 5050L, 5999L)) peak.delivered(t)
        assertEquals(0, peak.completedPeak(5999))
        assertEquals(3, peak.completedPeak(6000))
        peak.delivered(6000)
        for (t in 10950L..10999L step 10L) peak.delivered(t)
        assertEquals(3, peak.completedPeak(10999))
        peak.delivered(11000)
        assertEquals(5, peak.completedPeak(11001))
    }

    private val header = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(1024).putInt(768).putInt(2).putInt(1).array()
    private val frameBytes = 1024 * 768 * 4

    @Test fun sharedFrameConsumesNoSocketPixelsAndRejectCanUseSameFrame() = runBlocking {
        var headers = 0
        var bytes = 0
        val reader = AppOsDisplayReader({ 10L }) { target, _ ->
            if (target.isDirect) {
                bytes += target.remaining()
                target.position(target.limit())
            } else {
                headers++
                target.put(header)
            }
        }
        val replies = listOf(1, 2, 0, 1)
        for (code in replies) {
            val deadline = reader.begin()
            val black = appOsSharedResult(code)
            if (black == null) {
                assertEquals(3, headers)
                assertEquals(0, bytes)
                reader.payload(deadline, null)
            } else {
                assertEquals(code == 2, black)
            }
        }
        assertEquals(4, headers)
        assertEquals(frameBytes, bytes)
        for (code in listOf(-1, 3, 127, 255)) {
            assertThrows(IOException::class.java) { appOsSharedResult(code) }
        }
    }

    @Test fun invalidLayoutNeverBorrowsAHardwareBuffer() {
        var acquired = false
        val reader = AppOsDisplayReader({ 5L }) { target, _ ->
            target.put(encoded(AppOsScreen.TABLET))
        }
        assertThrows(IOException::class.java) {
            runBlocking { reader.next { acquired = true; null } }
        }
        assertFalse(acquired)
    }

    @Test fun surfaceReadRespectsPlaneBoundsAndWaitsForValidHeader() = runBlocking {
        val plane = ByteBuffer.allocateDirect(frameBytes + 32)
        plane.position(8)
        var validated = false
        val reader = AppOsDisplayReader({ 0L }) { target, _ ->
            if (!target.isDirect) {
                target.put(header)
                validated = true
            } else {
                assertEquals(frameBytes, target.remaining())
                target.put(42).position(frameBytes - 1)
                target.put(7)
            }
        }
        val result = reader.next {
            assertTrue(validated)
            appOsPackedPlane(reader.layout, plane, 4096, 4)
        }
        assertEquals(frameBytes, result.remaining())
        assertEquals(8, plane.position())
        assertEquals(0, plane.get(7).toInt())
        assertEquals(42, plane.get(8).toInt())
        assertEquals(7, plane.get(7 + frameBytes).toInt())
        assertEquals(0, plane.get(8 + frameBytes).toInt())
    }

    @Test fun unsupportedPlanesFallBackBeforeReadingAnyPayload() = runBlocking {
        val reader = AppOsDisplayReader({ 0L }) { target, _ ->
            if (target.isDirect) target.position(target.limit()) else target.put(header)
        }
        val plane = ByteBuffer.allocateDirect(frameBytes)
        val fallback = reader.next()
        for ((buffer, row, pixel) in listOf(
            Triple(plane, 4112, 4),
            Triple(plane, 4096, 3),
            Triple(plane.asReadOnlyBuffer(), 4096, 4),
            Triple(plane.duplicate().apply { position(1) }, 4096, 4),
            Triple(ByteBuffer.allocate(frameBytes), 4096, 4),
        )) {
            assertSame(fallback, reader.next { appOsPackedPlane(reader.layout, buffer, row, pixel) })
        }
    }

    private fun encoded(screen: AppOsScreen, format: Int = 2, color: Int = 1): ByteArray =
        ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(screen.width).putInt(screen.height).putInt(format).putInt(color).array()

    @Test fun everyRequestedLayoutReadsExactlyOnePackedFrame() = runBlocking {
        for (screen in AppOsScreen.entries) {
            val expected = screen.width * screen.height * 4
            val reader = AppOsDisplayReader({ 0L }, screen) { target, _ ->
                if (target.isDirect) {
                    assertEquals(expected, target.remaining())
                    target.position(target.limit())
                } else {
                    target.put(encoded(screen))
                }
            }
            assertEquals(expected, reader.next().remaining())
        }
    }

    @Test fun rejectsUnrequestedLayoutsAndColorChangesBeforeReadingPixels() {
        val screen = AppOsScreen.TABLET
        for (bad in listOf(
            encoded(AppOsScreen.LEGACY), // Same byte count, different orientation.
            encoded(AppOsScreen.PHONE),
            encoded(screen, format = 1),
            encoded(screen, color = 2),
        )) {
            var payloads = 0
            val reader = AppOsDisplayReader({ 0L }, screen) { target, _ ->
                if (target.isDirect) {
                    payloads++
                    target.position(target.limit())
                } else {
                    target.put(if (payloads == 0) encoded(screen) else bad)
                }
            }
            runBlocking { reader.next() }
            assertThrows(IOException::class.java) { runBlocking { reader.next() } }
            assertEquals(1, payloads)
        }
    }

    @Test fun fragmentedFramesReuseOneDirectBufferAndResetIdleWait() = runBlocking {
        var clock = 10L
        var frame = 0
        val reader = AppOsDisplayReader({ clock }) { target, deadline ->
            if (!target.isDirect && target.position() == 0) {
                assertEquals(Long.MAX_VALUE, deadline)
                clock += 60_000
                frame++
            } else {
                assertTrue(deadline in (clock + 1) until Long.MAX_VALUE)
            }
            if (target.isDirect) {
                val end = target.position() + minOf(target.remaining(), 65535)
                target.put(frame.toByte())
                target.position(end - 1)
                target.put(frame.toByte())
            } else {
                target.put(header[target.position()])
            }
        }
        val first = reader.next()
        assertTrue(first.isDirect)
        assertEquals(frameBytes, first.remaining())
        assertEquals(1, first.get().toInt())
        assertEquals(1, first.get(frameBytes - 1).toInt())
        first.position(first.limit())
        val second = reader.next()
        assertSame(first, second)
        assertEquals(frameBytes, second.remaining())
        assertEquals(2, second.get().toInt())
        assertEquals(2, second.get(frameBytes - 1).toInt())
    }

    @Test fun invalidHeaderNeverRequestsPixelData() {
        val rotated = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(768).putInt(1024).putInt(2).putInt(1).array()
        for (bad in header.indices.map { index ->
            header.clone().apply { this[index] = (this[index].toInt() xor 1).toByte() }
        } + listOf(rotated)) {
            val reader = AppOsDisplayReader({ 0L }) { target, _ ->
                assertEquals(16, target.capacity())
                target.put(bad)
            }
            assertThrows(IOException::class.java) { runBlocking { reader.next() } }
        }
    }

    @Test fun rejectsEofDuringHeaderOrPixels() {
        for (limit in listOf(0, 1, 15, 16, 17, 16 + frameBytes - 1)) {
            var remaining = limit
            val reader = AppOsDisplayReader({ 0L }) { target, _ ->
                val count = minOf(remaining, target.remaining())
                if (target.isDirect) target.position(target.position() + count)
                else target.put(header, 0, count)
                remaining -= count
            }
            assertThrows(IOException::class.java) { runBlocking { reader.next() } }
            assertEquals(0, remaining)
        }
    }

    @Test fun slowChunksDoNotRefreshDeadline() {
        var clock = 90_000L
        var bound = 0L
        val reader = AppOsDisplayReader({ clock }) { target, deadline ->
            when {
                deadline == Long.MAX_VALUE -> target.put(header[0])
                !target.isDirect -> {
                    bound = deadline
                    target.put(header, 1, 15)
                    clock = deadline - 1
                }
                else -> {
                    assertEquals(bound, deadline)
                    target.position(target.limit())
                    clock = deadline
                }
            }
        }
        assertThrows(IOException::class.java) { runBlocking { reader.next() } }
        assertTrue(bound in 90_001L until Long.MAX_VALUE)
    }

    @Test fun idleReaderStopsOnCancellation() = runBlocking {
        val reader = AppOsDisplayReader({ 0L }) { _, deadline ->
            assertEquals(Long.MAX_VALUE, deadline)
            awaitCancellation()
        }
        val idle = launch(start = CoroutineStart.UNDISPATCHED) { reader.next() }
        idle.cancelAndJoin()
        assertTrue(idle.isCancelled)
    }

    @Test fun retryPolicyAllowsAfterCooldownAndResets() {
        val retry = AppOsSurfaceRetry(1_000L)
        assertTrue(retry.allow(0L))
        retry.failed(100L)
        assertFalse(retry.allow(100L))
        assertFalse(retry.allow(1_099L))
        assertTrue(retry.allow(1_100L))
        retry.succeeded()
        assertTrue(retry.allow(1_100L))
        retry.failed(2_000L)
        retry.reset()
        assertTrue(retry.allow(2_000L))
    }

    @Test fun transientSurfaceFailureRetriesAfterCooldownAndNewAttachmentImmediately() {
        var now = 0L
        var opens = 0
        val writer = AppOsSurfaceWriter<String>(
            open = { opens++; if (opens == 1 || opens == 3) FailingQueue() else FastQueue() },
            now = { now },
            log = { _, _ -> },
        )
        assertNull(writer.acquire("A"))
        assertEquals(1, opens)
        assertNull(writer.acquire("A"))
        assertEquals(1, opens)
        now = 999L
        assertNull(writer.acquire("A"))
        assertEquals(1, opens)
        now = 1_000L
        assertEquals("image", writer.acquire("A"))
        assertEquals(2, opens)
        // A new Attachment resets the cooldown immediately.
        writer.releaseUnless("B")
        assertNull(writer.acquire("B"))
        assertEquals(3, opens)
        assertEquals("image", writer.acquire("C"))
        assertEquals(4, opens)
    }

    @Test fun releaseUnlessKeepsTheWriterForTheSameAttachment() {
        val queues = mutableListOf<FastQueue>()
        val writer = AppOsSurfaceWriter<String>(
            open = { FastQueue().also { queues += it } },
            now = { 0L },
            log = { _, _ -> },
        )
        assertEquals("image", writer.acquire("A"))
        writer.releaseUnless("A")
        assertFalse(queues.single().closed)
        assertTrue(writer.acquired)
        // A detach cannot invalidate a plane until the writer finishes using it.
        writer.releaseUnless("B")
        assertFalse(queues.single().closed)
        assertTrue(writer.acquired)
        assertFalse(writer.present())
        assertFalse(writer.acquired)
        assertTrue(queues.single().closed)
    }

    @Test fun replacementClosesTheOldProducerBeforeConnectingToTheSameSurface() {
        val queues = mutableListOf<FastQueue>()
        val writer = AppOsSurfaceWriter<Any>(
            open = {
                assertTrue(queues.all { it.closed })
                FastQueue().also { queues += it }
            },
            now = { 0L },
        )
        assertEquals("image", writer.acquire(Any()))
        assertTrue(writer.present())
        // The StateFlow update can arrive after this new frame.
        assertEquals("image", writer.acquire(Any()))
        assertEquals(2, queues.size)
        writer.close()
        assertTrue(queues.all { it.closed })
    }

    @Test fun detachedSnapshotCannotReopenAQueueAfterTheWatcherReleasedIt() {
        val attachment = Any()
        var current: Any? = attachment
        val queues = mutableListOf<FastQueue>()
        val writer = AppOsSurfaceWriter<Any>(
            open = { FastQueue().also { queues += it } },
            now = { 0L },
            attached = { it === current },
        )
        assertEquals("image", writer.acquire(attachment))
        assertTrue(writer.present())
        current = null
        writer.releaseUnless(null)
        assertNull(writer.acquire(attachment))
        assertTrue(queues.single().closed)
    }

    @Test fun detachDuringPresentationReleasesTheQueueWithoutWaitingForAnotherFrame() {
        lateinit var writer: AppOsSurfaceWriter<String>
        var closed = false
        val queue = object : AppOsImageQueue {
            override fun dequeue(): Any = "image"
            override fun plane(image: Any): ByteBuffer? = null
            override fun present(image: Any) {
                writer.releaseUnless(null)
                assertFalse(closed)
            }
            override fun close() { closed = true }
        }
        writer = AppOsSurfaceWriter(open = { queue }, now = { 0L })
        assertEquals("image", writer.acquire("A"))
        assertFalse(writer.present())
        assertTrue(closed)
        assertFalse(writer.acquired)
    }

    @Test fun transientPresentationFailureRetriesTheSameAttachmentAfterCooldown() {
        var now = 0L
        var opens = 0
        val writer = AppOsSurfaceWriter<String>(
            open = { opens++; if (opens == 1) FailingPresentQueue() else FastQueue() },
            now = { now },
            log = { _, _ -> },
        )
        assertEquals("image", writer.acquire("A"))
        assertFalse(writer.present())
        assertNull(writer.acquire("A"))
        assertEquals(1, opens)
        now = 1_000L
        assertEquals("image", writer.acquire("A"))
        assertEquals(2, opens)
        assertTrue(writer.present())
    }

    @Test(timeout = 3_000) fun detachReleasesWriterBlockedInDequeue() = runBlocking {
        val blocked = BlockingQueue()
        val writer = AppOsSurfaceWriter<String>(
            open = { key -> if (key == "A") blocked else FastQueue() },
            now = { 0L },
            log = { _, _ -> },
        )
        val waiting = async(Dispatchers.IO) { writer.acquire("A") }
        blocked.started.await()
        assertFalse(waiting.isCompleted)
        writer.releaseUnless(null)
        assertTrue(blocked.closed)
        assertNull(waiting.await())
        // The watcher released the blocked writer; a fresh attachment can open again.
        assertEquals("image", writer.acquire("B"))
    }

    private class FastQueue : AppOsImageQueue {
        @Volatile var closed = false
        override fun dequeue(): Any = "image"
        override fun plane(image: Any): ByteBuffer? = ByteBuffer.allocateDirect(16)
        override fun present(image: Any) = Unit
        override fun close() { closed = true }
    }

    private class FailingQueue : AppOsImageQueue {
        override fun dequeue(): Any = throw IllegalStateException("surface lost")
        override fun plane(image: Any): ByteBuffer? = null
        override fun present(image: Any) = Unit
        override fun close() = Unit
    }

    private class FailingPresentQueue : AppOsImageQueue {
        override fun dequeue(): Any = "image"
        override fun plane(image: Any): ByteBuffer? = null
        override fun present(image: Any) = throw IllegalStateException("surface lost")
        override fun close() = Unit
    }

    private class BlockingQueue : AppOsImageQueue {
        val started = CountDownLatch(1)
        private val release = CountDownLatch(1)
        @Volatile var closed = false

        override fun dequeue(): Any {
            started.countDown()
            release.await()
            throw IllegalStateException("closed")
        }

        override fun plane(image: Any): ByteBuffer? = null
        override fun present(image: Any) = Unit

        override fun close() {
            closed = true
            release.countDown()
        }
    }
}
