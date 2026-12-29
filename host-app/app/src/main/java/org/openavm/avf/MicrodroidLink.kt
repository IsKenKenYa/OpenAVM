package org.openavm.avf

import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

private const val CONNECT_BUDGET_MS = 8_000L
private const val MAX_CONNECT_ATTEMPTS = 32

/** 在 IO 协程中运行。仅等待 Guest 开始监听时重试，连接建立后的错误必须传给调用方。 */
internal suspend fun runMicrodroidLink(
    connect: () -> ControlStream,
    newHeartbeat: (Int) -> ByteArray,
    stop: Deferred<Unit>,
    onReply: suspend (Int) -> Unit,
    intervalMs: Long = 3_000L,
    retryMs: Long = 250L,
): Int {
    val context = currentCoroutineContext()
    val deadline = System.nanoTime() + CONNECT_BUDGET_MS * 1_000_000L
    var attempts = 0
    while (true) {
        context.ensureActive()
        attempts++
        val stream = try {
            connect()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            context.ensureActive()
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            if (attempts >= MAX_CONNECT_ATTEMPTS || retryMs >= remainingMs) throw error
            delay(retryMs)
            if (System.nanoTime() - deadline >= 0) throw error
            continue
        }
        return stream.use {
            // connectVsock 可能阻塞到取消或超时之后，先接管返回的句柄再检查。
            context.ensureActive()
            if (System.nanoTime() - deadline >= 0) throw SocketTimeoutException("Microdroid 连接超时")

            var replies = 0
            while (true) {
                context.ensureActive()
                stream.probe(newHeartbeat(replies + 1))
                context.ensureActive()
                replies++
                onReply(replies)
                context.ensureActive()
                // 即使用户已请求停止，也完成两次不同序号的握手，排除旧回包。
                if (replies < 2) continue
                if (stop.isCompleted || withTimeoutOrNull(intervalMs) { stop.await() } != null) break
            }
            replies
        }
    }
}
