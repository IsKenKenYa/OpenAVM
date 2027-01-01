// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.content.res.Resources
import android.net.Uri
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.util.Log
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.openavm.R
import org.xmlpull.v1.XmlPullParser

internal data class GuestApk(
    val packageName: String,
    val version: Long,
    val size: Long,
    val sha256: String,
    val token: String,
    val source: AppOsSource,
    val label: String? = null,
    val versionName: String? = null,
    val installedVersion: Long? = null,
    val openAfterInstall: Boolean = false,
) {
    enum class Change { UPDATE, SAME_VERSION, DOWNGRADE }

    val change: Change? get() = installedVersion?.let { current ->
        when {
            version > current -> Change.UPDATE
            version == current -> Change.SAME_VERSION
            else -> Change.DOWNGRADE
        }
    }
}

// Plain, single-line metadata only. Never interpolate embedded bidi controls,
// line breaks or unbounded archive strings into the confirmation dialog.
internal fun apkDisplayText(raw: String?): String? = raw?.takeIf { value ->
    value.length in 1..80 && value.none {
        it.isISOControl() || it.category == CharCategory.FORMAT || it == '\u2028' || it == '\u2029'
    }
}?.trim()?.takeIf { it.isNotBlank() }

private const val APK_LIMIT_MIB = 512
internal const val APK_LIMIT = APK_LIMIT_MIB * 1024L * 1024
private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
internal val apkName = Regex("[A-Za-z][A-Za-z0-9_]*(?:[.][A-Za-z][A-Za-z0-9_]*)+")
private val apkToken = Regex("[0-9a-f]{32}")
private val apkMode get() = OsConstants.S_IRUSR or OsConstants.S_IWUSR

internal fun guestApkFileName(token: String): String {
    require(apkToken.matches(token)) { "无效的 APK 导入标识" }
    return "openavm-import-$token.apk"
}

internal fun validateGuestApkInfo(name: String, version: Long, signed: Boolean, split: Boolean) {
    require(name.length <= 223 && apkName.matches(name)) { "APK 包名不符合要求" }
    require(version >= 0) { "无效的 APK 版本号" }
    require(signed) { "无法确认 APK 签名" }
    require(!split) { "请选择完整的独立 APK，不支持分包安装" }
}

// The private cache, Guest vendor staging and PackageInstaller share app storage.
// Recheck after confirmation, when the cache copy is already accounted for.
internal fun guestApkFits(size: Long, availableBytes: Long, cached: Boolean): Boolean =
    size in 1..APK_LIMIT && size <= availableBytes / (if (cached) 2 else 3)

internal suspend fun copyGuestApk(
    input: InputStream,
    declaredSize: Long,
    availableBytes: Long = Long.MAX_VALUE,
    sizeError: String? = null,
    spaceError: String? = null,
    onProgress: (Int) -> Unit = {},
    write: (ByteArray, Int) -> Unit,
): Pair<Long, String> {
    if (declaredSize != -1L && declaredSize !in 1..APK_LIMIT) throw IllegalArgumentException(sizeError)
    if (declaredSize != -1L && !guestApkFits(declaredSize, availableBytes, cached = false)) {
        throw IllegalStateException(spaceError)
    }
    val limit = if (declaredSize == -1L) APK_LIMIT else declaredSize
    val hash = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(128 * 1024)
    var size = 0L
    var previous = 0
    val job = currentCoroutineContext()
    runInterruptible {
        while (true) {
            job.ensureActive()
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), limit - size + 1).toInt())
            if (count == -1) break
            if (count <= 0 || count > buffer.size || count > limit - size) throw IllegalArgumentException(sizeError)
            if (declaredSize == -1L && !guestApkFits(size + count, availableBytes, cached = false)) {
                throw IllegalStateException(spaceError)
            }
            job.ensureActive()
            write(buffer, count)
            hash.update(buffer, 0, count)
            size += count
            if (declaredSize > 0) {
                // Reserve completion for EOF and the exact-length check, including pipe inputs.
                val percent = (size * 100 / declaredSize).toInt()
                if (percent in (previous + 1)..99) {
                    previous = percent
                    onProgress(percent)
                }
            }
        }
    }
    if (size == 0L || (declaredSize != -1L && size != declaredSize)) throw IllegalArgumentException(sizeError)
    onProgress(100)
    return size to hash.digest().toHexString()
}

// A base extracted from a split set can report no splitNames. Check the compiled
// manifest as well, using the platform's resource parser without loading APK code.
private fun AssetManager.requiresSplits(packageName: String): Boolean =
    openXmlResourceParser("AndroidManifest.xml").use { xml ->
        while (xml.eventType != XmlPullParser.START_TAG && xml.eventType != XmlPullParser.END_DOCUMENT) xml.next()
        require(xml.eventType == XmlPullParser.START_TAG && xml.name == "manifest" &&
            xml.getAttributeValue(null, "package") == packageName) { "APK 清单与包信息不符" }
        if (!xml.getAttributeValue(null, "split").isNullOrEmpty() ||
            !xml.getAttributeValue(null, "configForSplit").isNullOrEmpty() ||
            !xml.getAttributeValue(ANDROID_NS, "requiredSplitTypes").isNullOrEmpty() ||
            xml.getAttributeBooleanValue(ANDROID_NS, "isFeatureSplit", false) ||
            xml.getAttributeBooleanValue(ANDROID_NS, "isSplitRequired", false)
        ) return@use true
        while (xml.next() != XmlPullParser.END_DOCUMENT) {
            if (xml.eventType == XmlPullParser.START_TAG && xml.depth == 2 && xml.name == "uses-split") {
                return@use true
            }
        }
        false
    }

private fun PackageManager.inspectGuestApk(file: File): Pair<PackageInfo, String?> {
    val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
    val info = requireNotNull(getPackageArchiveInfo(file.path, flags)) { "APK 无效、不完整或签名检查失败" }
    val app = requireNotNull(info.applicationInfo) { "APK 缺少应用信息" }
    val signers = info.signingInfo?.apkContentsSigners
    validateGuestApkInfo(
        info.packageName, info.longVersionCode,
        signed = !signers.isNullOrEmpty() && signers.all { it.toByteArray().isNotEmpty() },
        split = !info.splitNames.isNullOrEmpty() || !app.splitNames.isNullOrEmpty() ||
            !app.splitSourceDirs.isNullOrEmpty() || !app.splitPublicSourceDirs.isNullOrEmpty(),
    )
    app.sourceDir = file.path
    app.publicSourceDir = file.path
    val resources = getResourcesForApplication(app)
    require(!resources.assets.requiresSplits(info.packageName)) {
        "所选 APK 依赖其他分包，请选择完整的独立 APK"
    }
    // Use the archive's resources, never a same-named host application's label.
    val label = app.nonLocalizedLabel?.toString() ?: app.labelRes.takeIf { it != 0 }?.let {
        try {
            resources.getString(it)
        } catch (_: Resources.NotFoundException) {
            null
        }
    }
    // The user decides whether to trust the source. Guest PackageInstaller
    // still performs its own signing, compatibility and update checks.
    return info to apkDisplayText(label)?.takeUnless { it == info.packageName }
}

private fun Context.installedVersion(source: AppOsSource, packageName: String): Long? = try {
    AppOsRuntime.exclusiveSession {
        val root = dataDir.canonicalFile.resolve(source.guest)
        if (root.parentFile != noBackupFilesDir.canonicalFile) return@exclusiveSession null
        installedGuestVersion(root.resolve("rw/data"), packageName) { file ->
            packageManager.getPackageArchiveInfo(file.path, PackageManager.PackageInfoFlags.of(0))
                ?.let { it.packageName to it.longVersionCode }
        }
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (problem: Exception) {
    // An unavailable or invalid prior install must not block the normal installer.
    Log.w("OpenAVM", "Guest APK version unavailable (${problem.javaClass.simpleName})")
    null
}

private fun Context.guestApkFile(token: String): File {
    val cache = cacheDir
    check(cache.canonicalFile == dataDir.canonicalFile.resolve("cache") &&
        Os.lstat(cache.path).let { OsConstants.S_ISDIR(it.st_mode) && it.st_uid == Process.myUid() })
    return cache.resolve(guestApkFileName(token))
}

private fun StructStat.privateApk() = st_uid == Process.myUid() && st_nlink == 1L &&
    st_mode == (OsConstants.S_IFREG or apkMode)

private fun StructStat.sameFile(other: StructStat) = st_dev == other.st_dev && st_ino == other.st_ino

private fun removeGuestApk(file: File, created: StructStat? = null) {
    val stat = try {
        Os.lstat(file.path)
    } catch (e: ErrnoException) {
        if (e.errno == OsConstants.ENOENT) return
        throw e
    }
    check(stat.privateApk() && (created == null || created.sameFile(stat))) { "APK 缓存文件已变化" }
    Files.deleteIfExists(file.toPath())
}

/** Only call for the URI returned by the user's OpenDocument selection. */
internal suspend fun prepareGuestApk(
    context: Context, uri: Uri, source: AppOsSource, onProgress: (Int) -> Unit,
): GuestApk {
    require(uri.scheme == "content" && !uri.authority.isNullOrBlank()) { "请从系统文件选择器选择 APK" }
    var created: Pair<String, StructStat>? = null
    try {
        return withContext(Dispatchers.IO) {
            val token = UUID.randomUUID().toString().replace("-", "")
            val file = context.guestApkFile(token)
            val descriptor = requireNotNull(context.contentResolver.openAssetFileDescriptor(uri, "r")) { "无法读取所选 APK" }
            val (size, sha256) = descriptor.use { inputFile ->
                // A SAF provider can also return a pipe or an unlinked temporary file.
                val sourceStat = Os.fstat(inputFile.fileDescriptor)
                require(!OsConstants.S_ISLNK(sourceStat.st_mode) &&
                    (!OsConstants.S_ISREG(sourceStat.st_mode) || sourceStat.st_nlink <= 1L)) {
                    "不支持链接的 APK 文件"
                }
                val flags = OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or
                    OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC
                val fd = Os.open(file.path, flags, apkMode)
                try {
                    val stat = Os.fstat(fd)
                    created = token to stat
                    check(stat.privateApk())
                    val copied = inputFile.createInputStream().use { input ->
                        copyGuestApk(
                            input, inputFile.length, context.cacheDir.usableSpace,
                            context.getString(R.string.guest_apk_invalid_size, APK_LIMIT_MIB),
                            context.getString(R.string.guest_apk_no_space),
                            onProgress,
                        ) { bytes, count ->
                            var offset = 0
                            while (offset < count) {
                                val n = Os.write(fd, bytes, offset, count - offset)
                                check(n > 0) { "无法写入 APK 缓存" }
                                offset += n
                            }
                        }
                    }
                    Os.fsync(fd)
                    copied
                } finally {
                    Os.close(fd)
                }
            }
            fun verifyFile() {
                val stat = Os.lstat(file.path)
                check(stat.privateApk() && stat.st_size == size && stat.sameFile(checkNotNull(created).second)) {
                    "APK 缓存文件已变化"
                }
            }
            currentCoroutineContext().ensureActive()
            verifyFile()
            val (info, label) = context.packageManager.inspectGuestApk(file)
            currentCoroutineContext().ensureActive()
            val installed = context.installedVersion(source, info.packageName)
            verifyFile()
            GuestApk(info.packageName, info.longVersionCode, size, sha256, token, source, label,
                apkDisplayText(info.versionName), installed)
        }
    } catch (failure: Throwable) {
        // Also cover cancellation while dispatching a completed copy back to the UI.
        created?.let { (token, stat) ->
            try {
                withContext(NonCancellable + Dispatchers.IO) { removeGuestApk(context.guestApkFile(token), stat) }
            } catch (cleanup: Exception) {
                failure.addSuppressed(cleanup)
            }
        }
        throw failure
    }
}

internal suspend fun discardGuestApk(context: Context, apk: GuestApk) =
    withContext(NonCancellable + Dispatchers.IO) { removeGuestApk(context.guestApkFile(apk.token)) }
