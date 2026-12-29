package org.openavm.userspace

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.util.Log
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.openavm.nativebridge.OpenAvmNativeBridge

private const val INSPECT = 1
private const val RESULT = 2
private const val ENVELOPE = "envelope"
private const val ERROR = "error"
private const val MAX_ENVELOPE_CHARS = 128 * 1024
private const val TIMEOUT_MS = 30_000L

internal data class GuestInspection(
    val pid: Int,
    val uid: Int,
    val isolated: Boolean,
    val envelope: String,
)

/** 仅检查经 SAF 导入的镜像。每次请求独立绑定、独立回复，不共享镜像路径或偏移。 */
internal object UserspaceGuest {
    suspend fun inspect(context: Context, image: File): GuestInspection = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val intent = Intent(app, GuestInspectionService::class.java)
        withTimeoutOrNull(TIMEOUT_MS) {
            val connection = InspectionConnection()
            try {
                check(app.bindService(intent, connection, Context.BIND_AUTO_CREATE)) {
                    "无法绑定 GSI 隔离检查进程"
                }
                val remote = connection.connected.await()
                ParcelFileDescriptor.open(image, ParcelFileDescriptor.MODE_READ_ONLY).use { imageFd ->
                    currentCoroutineContext().ensureActive()
                    remote.send(Message.obtain(null, INSPECT, imageFd).apply { replyTo = connection.reply })
                }
                connection.result.await()
            } finally {
                // 绑定失败、超时、页面销毁或进程异常退出时也释放系统登记的连接。
                app.unbindService(connection)
            }
        } ?: throw IOException("GSI 隔离检查超时")
    }
}

private class InspectionConnection : ServiceConnection {
    val connected = CompletableDeferred<Messenger>()
    val result = CompletableDeferred<GuestInspection>()
    val reply = Messenger(Handler(Looper.getMainLooper()) { message ->
        try {
            val uid = message.sendingUid
            val pid = message.arg1
            val isolated = Process.isIsolatedUid(uid)
            check(message.what == RESULT && isolated && pid > 0 && pid != Process.myPid()) {
                "GSI 检查响应未通过隔离进程校验"
            }
            message.data.getString(ERROR)?.let { throw IOException(it) }
            val envelope = checkNotNull(message.data.getString(ENVELOPE)) { "未收到 GSI 检查结果" }
            result.complete(GuestInspection(pid, uid, isolated, envelope))
        } catch (err: Exception) {
            result.completeExceptionally(err)
        }
        true
    })

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        connected.complete(Messenger(service))
    }

    override fun onBindingDied(name: ComponentName) = fail("GSI 检查服务绑定已失效")
    override fun onNullBinding(name: ComponentName) = fail("GSI 检查服务拒绝绑定")
    override fun onServiceDisconnected(name: ComponentName) = fail("GSI 检查进程意外断开")

    private fun fail(reason: String) {
        val error = IOException(reason)
        connected.completeExceptionally(error)
        result.completeExceptionally(error)
    }
}

/** 系统隔离 UID，仅加载 APK 内置的 JNI 库。检查和句柄回收在同一工作线程串行执行。 */
class GuestInspectionService : Service() {
    private val worker = HandlerThread("OpenAVM-GSI")
    private lateinit var requests: Messenger

    override fun onCreate() {
        super.onCreate()
        worker.start()
        requests = Messenger(Handler(worker.looper, ::handleRequest))
    }

    override fun onBind(intent: Intent): IBinder = requests.binder

    override fun onDestroy() {
        worker.quitSafely()
        super.onDestroy()
    }

    private fun handleRequest(message: Message): Boolean {
        val response = Bundle()
        try {
            val descriptor = requireNotNull(message.obj as? ParcelFileDescriptor) { "缺少只读镜像句柄" }
            val envelope = descriptor.use {
                check(message.what == INSPECT && message.replyTo != null) { "无效的 GSI 检查请求" }
                check(Process.isIsolated()) { "GSI 检查服务未隔离" }
                OpenAvmNativeBridge.ensureLoaded().getOrThrow()
                // getFd() 只借用到 JNI 返回为止，原始句柄始终由 ParcelFileDescriptor 关闭。
                OpenAvmNativeBridge.nativeInspectGsiFdJson(it.fd)
            }
            check(envelope.length <= MAX_ENVELOPE_CHARS) { "GSI 检查结果超出 IPC 上限" }
            response.putString(ENVELOPE, envelope)
        } catch (err: Exception) {
            response.putString(ERROR, "GSI 检查失败 · ${err.javaClass.simpleName} ${err.message.orEmpty().take(512)}")
        } catch (err: LinkageError) {
            response.putString(ERROR, "无法加载隔离进程原生库 · ${err.message.orEmpty().take(512)}")
        }
        try {
            message.replyTo?.send(Message.obtain(null, RESULT, Process.myPid(), 0).apply { data = response })
        } catch (err: RemoteException) {
            Log.w("OpenAVM", "GSI 检查响应无法送达", err)
        }
        return true
    }
}
