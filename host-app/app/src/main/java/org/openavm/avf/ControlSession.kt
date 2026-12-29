package org.openavm.avf

import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** 每个操作使用剩余时间，短读、短写不会重置整帧的截止时间。 */
internal interface ControlStream : Closeable {
    fun read(buffer: ByteArray, offset: Int, timeoutMs: Int): Int
    fun write(buffer: ByteArray, offset: Int, timeoutMs: Int): Int
}

private const val IO_TIMEOUT_MS = 2_000L

private fun transfer(
    bytes: ByteArray,
    operation: (ByteArray, Int, Int) -> Int,
) {
    val deadline = System.nanoTime() + IO_TIMEOUT_MS * 1_000_000
    var offset = 0
    while (offset < bytes.size) {
        val remainingNs = deadline - System.nanoTime()
        if (remainingNs <= 0) throw SocketTimeoutException("Vsock 收发超时")
        val count = operation(bytes, offset, ((remainingNs + 999_999) / 1_000_000).toInt())
        if (count <= 0) throw EOFException("Vsock 在帧传输中断开")
        offset += count
    }
}

internal fun ControlStream.probe(heartbeat: ByteArray) {
    require(heartbeat.isNotEmpty())
    transfer(heartbeat, ::write)
    // 直接比对 JNI 编码的空心跳，涵盖版本、通道、标志、序号、长度及 CRC。
    val reply = ByteArray(heartbeat.size)
    transfer(reply, ::read)
    if (!reply.contentEquals(heartbeat)) throw IOException("Guest 心跳应答不匹配")
}

/** 一个 VM 代际独占一个会话。工作协程拥有句柄，写锁只用于当前连接，不阻塞 VM 生命周期。 */
internal class ControlSession(
    private val connect: () -> ControlStream,
    private val newHeartbeat: () -> ByteArray,
    private val maxAttempts: Int = 12,
    private val retryDelayMs: Long = 250L,
    private val heartbeatIntervalMs: Long = 15_000L,
) {
    private class Connection(val stream: ControlStream) {
        val failed = CompletableDeferred<Exception>()
    }

    @Volatile
    private var ready: Connection? = null

    val isConnected: Boolean get() = ready != null

    fun send(frame: ByteArray): Result<Unit> = runCatching {
        val connection = ready ?: error("控制通道尚未建立")
        connection.withStream { transfer(frame, it::write) }
    }

    // 业务写入和周期心跳共享同一把锁，失败时先撤销就绪状态，再唤醒等待写入的调用方。
    private fun Connection.withStream(operation: (ControlStream) -> Unit) {
        synchronized(this) {
            check(ready === this) { "控制连接已失效" }
            try {
                operation(stream)
            } catch (err: Exception) {
                ready = null
                failed.complete(err)
                throw err
            }
        }
    }

    suspend fun run(onReady: () -> Unit, onFailure: (Exception, Boolean) -> Unit) {
        val context = currentCoroutineContext()
        var attempts = 0
        while (true) {
            context.ensureActive()
            try {
                connect().use { stream ->
                    // connectVsock 是阻塞系统调用，返回时当前 VM 可能已经停止。
                    context.ensureActive()
                    stream.probe(newHeartbeat())
                    context.ensureActive()
                    val connection = Connection(stream)
                    ready = connection
                    try {
                        attempts = 0
                        onReady()
                        while (true) {
                            val failure = withTimeoutOrNull(heartbeatIntervalMs) { connection.failed.await() }
                            if (failure != null) throw failure
                            connection.withStream { it.probe(newHeartbeat()) }
                        }
                    } finally {
                        synchronized(connection) { ready = null }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                context.ensureActive()
                attempts++
                val retry = attempts < maxAttempts
                onFailure(err, retry)
                if (!retry) return
                delay((retryDelayMs shl minOf(attempts - 1, 4)).coerceAtMost(4_000L))
            }
        }
    }
}
