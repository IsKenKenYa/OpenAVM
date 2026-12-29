package org.openavm.avf

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ControlSessionTest {
    // OAVM v1，Control / HEARTBEAT，序号 1，空负载。
    private val heartbeat = byteArrayOf(
        0x4f, 0x41, 0x56, 0x4d, 1, 1, 4, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
    )

    private class Stream(reply: ByteArray, val beforeRead: (Int) -> Unit = {}) : ControlStream {
        private val input = ByteArrayInputStream(reply)
        val output = ByteArrayOutputStream()
        var failWrites = false
        var closes = 0

        override fun read(buffer: ByteArray, offset: Int, timeoutMs: Int): Int {
            beforeRead(timeoutMs)
            return input.read(buffer, offset, minOf(3, buffer.size - offset))
        }

        override fun write(buffer: ByteArray, offset: Int, timeoutMs: Int): Int {
            if (failWrites) throw IOException("断开")
            val count = minOf(2, buffer.size - offset)
            output.write(buffer, offset, count)
            return count
        }

        override fun close() {
            closes++
        }
    }

    @Test
    fun staleReplyIsDiscardedBeforePublishingSecondConnection() = runBlocking {
        val stale = Stream(heartbeat.copyOf().apply { this[8]++ })
        val good = Stream(heartbeat)
        val streams = listOf(stale, good).iterator()
        val session = ControlSession(streams::next, { heartbeat }, maxAttempts = 2, retryDelayMs = 0)
        var readyCount = 0
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.run(
                onReady = { readyCount++ },
                onFailure = { error, retry ->
                    assertTrue(error is IOException && retry)
                    assertEquals(1, stale.closes)
                    assertFalse(session.isConnected)
                    assertTrue(session.send(heartbeat).isFailure)
                },
            )
        }
        assertEquals(1, readyCount)
        assertTrue(session.isConnected)
        val command = byteArrayOf(7, 8, 9)
        session.send(command).getOrThrow()
        assertArrayEquals(heartbeat, stale.output.toByteArray())
        assertArrayEquals(heartbeat + command, good.output.toByteArray())
        worker.cancelAndJoin()
        assertFalse(session.isConnected)
        assertEquals(1, good.closes)
    }

    @Test
    fun truncatedReplyExhaustsRetryBudget() = runBlocking {
        val retries = mutableListOf<Boolean>()
        val session = ControlSession(
            { Stream(heartbeat.copyOf(5)) }, { heartbeat }, maxAttempts = 2, retryDelayMs = 0,
        )
        session.run(
            onReady = { fail("截断回包不应就绪") },
            onFailure = { error, retry ->
                assertTrue(error is EOFException)
                retries.add(retry)
            },
        )
        assertEquals(listOf(true, false), retries)
        assertFalse(session.isConnected)
    }

    @Test
    fun cancellationDuringConnectClosesLateHandleWithoutHandshake() = runBlocking {
        val stream = Stream(heartbeat)
        val worker = launch {
            val session = ControlSession(
                connect = {
                    cancel()
                    stream
                },
                newHeartbeat = { heartbeat },
            )
            session.run({ fail("取消后不应就绪") }, { _, _ -> fail("取消后不应重试") })
        }
        worker.join()
        assertTrue(worker.isCancelled)
        assertEquals(0, stream.output.size())
        assertEquals(1, stream.closes)
    }

    @Test
    fun readTimeoutClosesCandidateWithoutPublishingIt() = runBlocking {
        val stream = Stream(heartbeat) { timeoutMs ->
            assertTrue(timeoutMs in 1..2_000)
            throw SocketTimeoutException()
        }
        val session = ControlSession({ stream }, { heartbeat }, maxAttempts = 1)
        session.run(
            onReady = { fail("未收到心跳应答不应就绪") },
            onFailure = { error, retry -> assertTrue(error is SocketTimeoutException && !retry) },
        )
        assertFalse(session.isConnected)
        assertEquals(1, stream.closes)
    }

    @Test(timeout = 5_000)
    fun stalePeriodicHeartbeatRevokesReadiness() = runBlocking {
        val stream = Stream(heartbeat + heartbeat)
        val next = heartbeat.copyOf().apply { this[8]++ }
        val probes = listOf(heartbeat, next).iterator()
        val session = ControlSession({ stream }, probes::next, maxAttempts = 1, heartbeatIntervalMs = 1)
        session.run(
            onReady = { assertTrue(session.isConnected) },
            onFailure = { error, retry ->
                assertTrue(error is IOException && !retry)
                assertFalse(session.isConnected)
            },
        )
        assertArrayEquals(heartbeat + next, stream.output.toByteArray())
        assertEquals(1, stream.closes)
    }

    @Test(timeout = 5_000)
    fun failedSendImmediatelyInvalidatesConnectionAndWakesWorker() = runBlocking {
        val stream = Stream(heartbeat)
        val session = ControlSession({ stream }, { heartbeat }, maxAttempts = 1)
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.run({}, { error, retry -> assertTrue(error is IOException && !retry) })
        }
        stream.failWrites = true
        assertTrue(session.send(heartbeat).exceptionOrNull() is IOException)
        assertFalse(session.isConnected)
        assertTrue(session.send(heartbeat).isFailure)
        worker.join()
        assertEquals(1, stream.closes)
    }
}
