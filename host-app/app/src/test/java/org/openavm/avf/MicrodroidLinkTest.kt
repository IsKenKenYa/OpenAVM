package org.openavm.avf

import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MicrodroidLinkTest {
    private fun heartbeat(sequence: Int) = byteArrayOf(sequence.toByte())

    private class Echo(private val beforeRead: (ByteArray) -> Unit = {}) : ControlStream {
        val sent = mutableListOf<Int>()
        var closes = 0

        override fun write(buffer: ByteArray, offset: Int, timeoutMs: Int): Int {
            sent.add(buffer[offset].toInt())
            return 1
        }

        override fun read(buffer: ByteArray, offset: Int, timeoutMs: Int): Int {
            assertTrue(timeoutMs in 1..2_000)
            buffer[offset] = sent.last().toByte()
            beforeRead(buffer)
            return 1
        }

        override fun close() {
            closes++
        }
    }

    @Test(timeout = 5_000)
    fun earlyStopStillChecksTwoSequencesAfterTransientConnectFailures() = runBlocking {
        val stream = Echo()
        val replies = mutableListOf<Int>()
        var attempts = 0
        val count = runMicrodroidLink(
            connect = {
                if (++attempts < 3) throw IOException("Guest 尚未监听")
                stream
            },
            newHeartbeat = ::heartbeat,
            stop = CompletableDeferred(Unit),
            onReply = { replies.add(it) },
            intervalMs = 60_000L,
            retryMs = 0L,
        )
        assertEquals(3, attempts)
        assertEquals(2, count)
        assertEquals(listOf(1, 2), stream.sent)
        assertEquals(stream.sent, replies)
        assertEquals(1, stream.closes)
    }

    @Test(timeout = 5_000)
    fun periodicProbeContinuesUntilStopped() = runBlocking {
        val stream = Echo()
        val stop = CompletableDeferred<Unit>()
        val count = runMicrodroidLink(
            { stream }, ::heartbeat, stop, { if (it == 3) stop.complete(Unit) }, intervalMs = 1L,
        )
        assertEquals(3, count)
        assertEquals(listOf(1, 2, 3), stream.sent)
        assertEquals(1, stream.closes)
    }

    @Test(timeout = 5_000)
    fun connectionRetryLimitAndDeadlinePreserveLastFailure() = runBlocking {
        val error = IOException("连接失败")
        for ((retryMs, expectedAttempts) in listOf(0L to 32, 8_500L to 1)) {
            var attempts = 0
            val failure = runCatching {
                runMicrodroidLink(
                    connect = {
                        attempts++
                        throw error
                    },
                    newHeartbeat = ::heartbeat,
                    stop = CompletableDeferred(Unit),
                    onReply = { fail("连接失败时不应收到回复") },
                    retryMs = retryMs,
                )
            }.exceptionOrNull()
            assertSame(error, failure)
            assertEquals(expectedAttempts, attempts)
        }
    }

    @Test
    fun staleSecondReplyIsNotCountedOrRetried() = runBlocking {
        val stream = Echo { it[0] = 1 }
        val replies = mutableListOf<Int>()
        var attempts = 0
        val failure = runCatching {
            runMicrodroidLink(
                connect = {
                    attempts++
                    stream
                },
                newHeartbeat = ::heartbeat,
                stop = CompletableDeferred(Unit),
                onReply = { replies.add(it) },
            )
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(listOf(1), replies)
        assertEquals(1, attempts)
        assertEquals(1, stream.closes)
    }

    @Test
    fun readTimeoutClosesWithoutPublishingOrReconnecting() = runBlocking {
        val timeout = SocketTimeoutException()
        val stream = Echo { throw timeout }
        val failure = runCatching {
            runMicrodroidLink({ stream }, ::heartbeat, CompletableDeferred(Unit), { fail("超时不应计数") })
        }.exceptionOrNull()
        assertSame(timeout, failure)
        assertEquals(listOf(1), stream.sent)
        assertEquals(1, stream.closes)
    }

    @Test
    fun cancellationExceptionFromConnectIsNotRetried() = runBlocking {
        val cancelled = CancellationException()
        var attempts = 0
        val failure = runCatching {
            runMicrodroidLink(
                connect = {
                    attempts++
                    throw cancelled
                },
                newHeartbeat = ::heartbeat,
                stop = CompletableDeferred(Unit),
                onReply = {},
                retryMs = 0,
            )
        }.exceptionOrNull()
        assertSame(cancelled, failure)
        assertEquals(1, attempts)
    }

    @Test
    fun cancellationDuringConnectOrReadClosesLateHandleWithoutPublishing() = runBlocking {
        for (duringConnect in listOf(true, false)) {
            lateinit var stream: Echo
            val worker = launch {
                stream = Echo { cancel() }
                runMicrodroidLink(
                    connect = {
                        if (duringConnect) cancel()
                        stream
                    },
                    newHeartbeat = ::heartbeat,
                    stop = CompletableDeferred(Unit),
                    onReply = { fail("取消后不应发布回复") },
                )
            }
            worker.join()
            assertTrue(worker.isCancelled)
            assertEquals(if (duringConnect) 0 else 1, stream.sent.size)
            assertEquals(1, stream.closes)
        }
    }
}
