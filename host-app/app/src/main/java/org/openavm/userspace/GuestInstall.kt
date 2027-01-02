// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import android.content.Context
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openavm.R

private const val MAX_INSTALL_TICKET = 16 * 1024

internal enum class GuestInstallStatus(val label: String) {
    PENDING("等待虚拟机安装"),
    COMMAND_OK("安装命令成功 · 上滑找应用"),
    OPEN_REQUESTED("已安装 · 已确认前台打开"),
    OPEN_FAILED("已安装 · 未能确认前台打开"),
    REJECTED("虚拟机拒绝安装"),
    UNCONFIRMED("未确认安装结果"),
    VERIFIED("已核对虚拟机包记录和 APK 内容"),
    MISMATCH("安装命令成功，未能核对安装文件"),
}

internal fun guestInstallTicket(apk: GuestApk): ByteArray {
    val base = validateGuestApkSet(apk.parts)
    val splits = apk.splits.sortedBy { it.splitName }
    val open = if (apk.openAfterInstall) {
        require(apk.packageName.length <= 223 && apkName.matches(apk.packageName))
        apk.packageName
    } else null
    val lines = if (splits.isEmpty()) {
        listOf("${base.token} ${base.size} ${base.sha256}" + (open?.let { " open=$it" } ?: ""))
    } else {
        val header = buildList {
            add("set")
            add(base.token)
            add(base.size.toString())
            add(base.sha256)
            add(guestApkSetDigest(apk.parts))
            add(splits.size.toString())
            if (open != null) add("open=$open")
        }.joinToString(" ")
        listOf(header) + splits.map { part ->
            "${requireNotNull(part.splitName)} ${part.token} ${part.size} ${part.sha256}"
        }
    }
    val bytes = lines.joinToString("\n").toByteArray(Charsets.US_ASCII)
    require(bytes.size <= MAX_INSTALL_TICKET) { "安装请求过长" }
    return bytes
}

internal fun guestInstallVerdict(
    receipt: Int?, openAfterInstall: Boolean = false, verified: () -> Boolean,
): GuestInstallStatus = when (receipt) {
    '0'.code -> GuestInstallStatus.REJECTED
    '1'.code -> when {
        !verified() -> GuestInstallStatus.MISMATCH
        openAfterInstall -> GuestInstallStatus.OPEN_FAILED
        else -> GuestInstallStatus.VERIFIED
    }
    'F'.code -> when {
        !verified() -> GuestInstallStatus.MISMATCH
        openAfterInstall -> GuestInstallStatus.OPEN_REQUESTED
        else -> GuestInstallStatus.VERIFIED
    }
    'N'.code -> when {
        !verified() -> GuestInstallStatus.MISMATCH
        openAfterInstall -> GuestInstallStatus.OPEN_FAILED
        else -> GuestInstallStatus.VERIFIED
    }
    else -> GuestInstallStatus.UNCONFIRMED
}

private fun readReceipt(path: String): Int? {
    val flags = OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC
    val fd = try {
        Os.open(path, flags, 0)
    } catch (err: ErrnoException) {
        if (err.errno == OsConstants.ENOENT) return null
        throw err
    }
    try {
        val st = Os.fstat(fd)
        check(st.st_uid == Process.myUid() && st.st_nlink == 1L &&
            st.st_mode == (OsConstants.S_IFREG or OsConstants.S_IRUSR or OsConstants.S_IWUSR))
        if (st.st_size != 1L) return null
        val bytes = ByteArray(2)
        return if (Os.read(fd, bytes, 0, bytes.size) == 1) bytes[0].toInt() else null
    } finally {
        Os.close(fd)
    }
}

// Called on IO only around the actual init process, never during linker checks.
internal suspend fun <T> withGuestInstall(
    context: Context, id: String, requestId: String, apk: GuestApk?, dataRoot: File,
    onState: (GuestInstallStatus) -> Unit, run: suspend () -> T,
): T {
    if (apk == null) return run()
    val prefix = "openavm-install-${requireNotNull(appOsPreviewToken(requestId))}"
    val request = context.cacheDir.resolve("$prefix.request")
    val result = context.cacheDir.resolve("$prefix.result")
    check(Files.notExists(result.toPath(), NOFOLLOW_LINKS))
    val bytes = guestInstallTicket(apk)
    check(guestApkFits(apk.size, context.cacheDir.usableSpace, cached = true)) {
        context.getString(R.string.guest_apk_no_space)
    }
    val flags = OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY or
        OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC
    val fd = Os.open(request.path, flags, OsConstants.S_IRUSR or OsConstants.S_IWUSR)
    var provisional = false
    try {
        try {
            var offset = 0
            while (offset < bytes.size) {
                val count = Os.write(fd, bytes, offset, bytes.size - offset)
                check(count > 0) { "无法写入安装请求" }
                offset += count
            }
        } finally {
            Os.close(fd)
        }
        return coroutineScope {
            val monitor = launch {
                while (true) {
                    delay(500)
                    val state = when (readReceipt(result.path)) {
                        '1'.code -> if (apk.openAfterInstall) GuestInstallStatus.OPEN_FAILED
                            else GuestInstallStatus.COMMAND_OK
                        'F'.code -> if (apk.openAfterInstall) GuestInstallStatus.OPEN_REQUESTED
                            else GuestInstallStatus.COMMAND_OK
                        'N'.code -> if (apk.openAfterInstall) GuestInstallStatus.OPEN_FAILED
                            else GuestInstallStatus.COMMAND_OK
                        '0'.code -> GuestInstallStatus.REJECTED
                        else -> continue
                    }
                    withContext(Dispatchers.Main.immediate) {
                        provisional = state != GuestInstallStatus.REJECTED
                        onState(state)
                    }
                    break
                }
            }
            val output = try {
                run()
            } finally {
                monitor.cancelAndJoin()
            }
            val verdict = guestInstallVerdict(readReceipt(result.path), apk.openAfterInstall) {
                verifyGuestApkInstalled(dataRoot, apk.packageName, apk.baseSize, apk.sha256, apk.splits)
            }
            context.cacheDir.resolve("appos.log").appendText("run=$id install=${verdict.name}\n")
            withContext(Dispatchers.Main.immediate) {
                provisional = false
                onState(verdict)
            }
            output
        }
    } finally {
        try {
            // A cancelled boot or failed verification must not leave the live
            // command receipt on the home screen as the final install verdict.
            if (provisional) withContext(NonCancellable + Dispatchers.Main.immediate) {
                onState(GuestInstallStatus.UNCONFIRMED)
            }
        } finally {
            try {
                Files.deleteIfExists(request.toPath())
            } finally {
                Files.deleteIfExists(result.toPath())
            }
        }
    }
}
