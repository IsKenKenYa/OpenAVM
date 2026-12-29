package org.openavm.userspace

import android.content.Context
import android.content.pm.ApplicationInfo
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 仅在调试 APK 中执行自带测试夹具。无宿主 Binder，也不代表 GSI 服务可用。 */
internal suspend fun runBinderProbe(context: Context, root: File, runId: String): String? = withContext(Dispatchers.IO) {
    check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
    val directory = validateGuestRoot(context.noBackupFilesDir, root)
    if (!copyProbe(context, directory, "openavm-binder-peer")) return@withContext "未打包 Guest Binder 测试程序"
    val executable = context.applicationInfo.runnerPrefix() + "libopenavm_binder_probe.so"
    val builder = ProcessBuilder("/system/bin/linker64", executable, "runners").directory(directory)
    builder.environment().clear()
    val result = collectGuestOutput(builder.start(), 8000L)
    File(context.cacheDir, "guest-BINDER_PROBE.log").writeText(
        "run=$runId exit=${result.exitCode} timeout=${result.timedOut}\n${result.output}\n${result.stderr}",
    )
    verifyBinderProbe(result)
}

internal fun verifyBinderProbe(result: GuestOutput): String? {
    if (result.timedOut) return "跨进程 Binder 自测超时"
    if (result.exitCode != 0) return "跨进程 Binder 自测退出 ${result.exitCode} · ${result.stderr.trim().takeLast(180)}"
    val pattern = Regex(
        """PASS Guest AppOS Binder probe: broker=([1-9]\d*) manager=([1-9]\d*) client=([1-9]\d*) """ +
            """checkService\(openavm\.test\.lookup\) status=0 translated_handle=1 death=1 stale=dead""",
    )
    val ids = pattern.matchEntire(result.output.trimEnd())?.groupValues?.drop(1)
    if (ids == null || ids.toSet().size != 3 || ids.any { it.toIntOrNull() == null }) {
        return "跨进程 Binder 自测缺少独立进程或有效句柄"
    }
    return null
}
