// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import android.content.Context
import android.content.pm.ApplicationInfo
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
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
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

private const val MAX_APK_PARTS = 64
private const val MAX_SPLIT_NAME = 100
private val apkSplitName = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,${MAX_SPLIT_NAME - 1}}")

internal fun validApkSplitName(name: String): Boolean =
    name != "base" && ".." !in name && apkSplitName.matches(name)

internal data class GuestApkPart(
    val splitName: String? = null,
    val size: Long = 0,
    val sha256: String = "",
    val token: String = "",
)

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
    val splits: List<GuestApkPart> = emptyList(),
    val launcherCount: Int? = null,
) {
    enum class Change { UPDATE, SAME_VERSION, DOWNGRADE }

    val change: Change? get() = installedVersion?.let { current ->
        when {
            version > current -> Change.UPDATE
            version == current -> Change.SAME_VERSION
            else -> Change.DOWNGRADE
        }
    }

    /** For a split set, size is the total and the base size is derived. */
    val baseSize: Long get() = size - splits.sumOf { it.size }

    val parts: List<GuestApkPart> get() =
        listOf(GuestApkPart(null, baseSize, sha256, token)) + splits

    val totalSize: Long get() = size

    /** Single APKs keep their existing file digest; split sets get a set digest. */
    val setDigest: String get() = if (splits.isEmpty()) sha256 else guestApkSetDigest(parts)
}

internal fun guestApkSetDigest(parts: List<GuestApkPart>): String {
    val ordered = parts.sortedWith(
        compareBy<GuestApkPart> { it.splitName != null }.thenBy { it.splitName ?: "" }
    )
    val canonical = ordered.joinToString("") { part ->
        "${part.splitName ?: "base"} ${part.size} ${part.sha256}\n"
    }
    return MessageDigest.getInstance("SHA-256")
        .digest(canonical.toByteArray(Charsets.US_ASCII)).toHexString()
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
private val apkDigest = Regex("[0-9a-f]{64}")
private val apkMode get() = OsConstants.S_IRUSR or OsConstants.S_IWUSR

internal fun guestApkFileName(token: String): String {
    require(apkToken.matches(token)) { "无效的 APK 导入标识" }
    return "openavm-import-$token.apk"
}

internal fun validateGuestApkInfo(name: String, version: Long, signed: Boolean, split: Boolean) {
    require(name.length <= 223 && apkName.matches(name)) { "APK 包名不符合要求" }
    require(version >= 0) { "无效的 APK 版本号" }
    require(signed) { "无法确认 APK 签名" }
    require(!split) { "所选 APK 依赖分包，请同时选择基础 APK 与全部分包" }
}

// Shared by ticket, installed verification and preparation so the base/split
// invariants cannot drift between the three boundaries.
internal fun validateGuestApkSet(parts: List<GuestApkPart>, requireTokens: Boolean = true): GuestApkPart {
    require(parts.size in 1..MAX_APK_PARTS) { "APK 分包数量不符合要求" }
    val bases = parts.filter { it.splitName == null }
    require(bases.size == 1) {
        if (bases.isEmpty()) "缺少基础 APK，请同时选择基础 APK 与分包" else "一次只能选择一个基础 APK"
    }
    val baseIndex = parts.indexOf(bases.single())
    val base = parts[baseIndex]
    require(base.size in 1..APK_LIMIT) { "APK 大小不符合要求" }
    require(apkDigest.matches(base.sha256)) { "无效的 APK 摘要" }
    if (requireTokens) require(apkToken.matches(base.token)) { "无效的 APK 导入标识" }
    val names = mutableSetOf<String>()
    val tokens = mutableSetOf(base.token)
    var total = base.size
    for ((index, part) in parts.withIndex()) {
        if (index == baseIndex) continue
        val name = requireNotNull(part.splitName) { "缺少分包名称" }
        require(validApkSplitName(name)) { "分包名称不符合要求" }
        require(names.add(name)) { "分包名称重复：$name" }
        require(part.size in 1..APK_LIMIT) { "APK 大小不符合要求" }
        require(apkDigest.matches(part.sha256)) { "无效的 APK 摘要" }
        if (requireTokens) require(apkToken.matches(part.token) && tokens.add(part.token)) {
            "无效或重复的 APK 导入标识"
        }
        require(total <= APK_LIMIT - part.size) { "APK 总大小超过上限" }
        total += part.size
    }
    return base
}

// The private cache, Guest vendor staging and PackageInstaller share app storage.
// Recheck after confirmation, when the cache copy is already accounted for.
internal fun guestApkFits(size: Long, availableBytes: Long, cached: Boolean): Boolean =
    size in 1..APK_LIMIT && size <= availableBytes / (if (cached) 2 else 3)

internal fun guestApkTotalFits(usedBytes: Long, size: Long, availableBytes: Long): Boolean {
    if (usedBytes !in 0..APK_LIMIT || size !in 1..APK_LIMIT || usedBytes > APK_LIMIT - size) return false
    return guestApkFits(usedBytes + size, availableBytes, cached = false)
}

internal suspend fun copyGuestApk(
    input: InputStream,
    declaredSize: Long,
    availableBytes: Long = Long.MAX_VALUE,
    sizeError: String? = null,
    spaceError: String? = null,
    onProgress: (Int) -> Unit = {},
    write: (ByteArray, Int) -> Unit,
): Pair<Long, String> = copyGuestApkInternal(
    input, declaredSize, availableBytes, 0L, sizeError, spaceError, onProgress, write,
)

private suspend fun copyGuestApkInternal(
    input: InputStream,
    declaredSize: Long,
    availableBytes: Long,
    usedBytes: Long,
    sizeError: String?,
    spaceError: String?,
    onProgress: (Int) -> Unit,
    write: (ByteArray, Int) -> Unit,
): Pair<Long, String> {
    if (declaredSize != -1L && (declaredSize !in 1..APK_LIMIT ||
            usedBytes !in 0..APK_LIMIT || usedBytes > APK_LIMIT - declaredSize)
    ) {
        throw IllegalArgumentException(sizeError)
    }
    if (declaredSize != -1L && !guestApkTotalFits(usedBytes, declaredSize, availableBytes)) {
        throw IllegalStateException(spaceError)
    }
    val limit = if (declaredSize == -1L) APK_LIMIT - usedBytes else declaredSize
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
            if (count <= 0 || count > buffer.size || count > limit - size) {
                throw IllegalArgumentException(sizeError)
            }
            if (declaredSize == -1L && !guestApkTotalFits(usedBytes, size + count, availableBytes)) {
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
    if (size == 0L || (declaredSize != -1L && size != declaredSize)) {
        throw IllegalArgumentException(sizeError)
    }
    onProgress(100)
    return size to hash.digest().toHexString()
}

internal enum class InspectionFileMove { MOVED, COPIED }

// Same-directory move avoids hard links (rejected by some devices) and never
// overwrites an existing file. If a move is unavailable, fall back to a copy
// while leaving the original cache file untouched.
internal fun stageInspectionFile(
    source: File,
    destination: File,
    move: (File, File) -> Unit = { from, to -> Files.move(from.toPath(), to.toPath()) },
    copy: (File, File) -> Unit = { from, to -> Files.copy(from.toPath(), to.toPath()) },
): InspectionFileMove {
    require(!Files.exists(destination.toPath(), NOFOLLOW_LINKS)) { "检查暂存路径已存在" }
    return try {
        move(source, destination)
        InspectionFileMove.MOVED
    } catch (_: IOException) {
        copy(source, destination)
        InspectionFileMove.COPIED
    }
}

internal fun restoreInspectionFile(original: File, staged: File, mode: InspectionFileMove) {
    if (mode == InspectionFileMove.MOVED) {
        Files.move(staged.toPath(), original.toPath())
    } else {
        Files.deleteIfExists(staged.toPath())
    }
}

// Keep the regular single-APK path on all host versions. Only a cluster needs
// a private directory so PackageManager can verify the complete selection.
internal fun <T> withInspectionArchive(files: List<File>, inspect: (File, List<File>) -> T): T {
    files.singleOrNull()?.let { return inspect(it, files) }
    val dir = Files.createTempDirectory(files.first().toPath().parent, "openavm-inspect-")
    val staged = mutableListOf<Triple<File, File, InspectionFileMove>>()
    val cleanup = Closeable {
        var error: Exception? = null
        fun attempt(block: () -> Unit) {
            try {
                block()
            } catch (failure: Exception) {
                val first = error
                if (first == null) error = failure else first.addSuppressed(failure)
            }
        }
        for ((original, entry, mode) in staged) {
            attempt { restoreInspectionFile(original, entry, mode) }
        }
        // A failed copy or restore can leave a private cache entry behind.
        if (error != null || staged.size != files.size) {
            for (index in files.indices) attempt { Files.deleteIfExists(dir.resolve("$index.apk")) }
        }
        attempt { Files.deleteIfExists(dir) }
        error?.let { throw it }
    }
    return cleanup.use {
        val paths = files.mapIndexed { index, file ->
            val entry = dir.resolve("$index.apk").toFile()
            staged += Triple(file, entry, stageInspectionFile(file, entry))
            entry
        }
        inspect(dir.toFile(), paths)
    }
}

internal data class LauncherComponent(
    val name: String,
    val isAlias: Boolean = false,
    val target: String? = null,
    val enabled: Boolean = true,
    val exported: Boolean = true,
    val hasLauncherFilter: Boolean = false,
)

internal fun countLauncherEntries(components: List<LauncherComponent>): Int {
    val enabledActivities = components.filter { !it.isAlias && it.enabled }.map { it.name }.toSet()
    return components.count { component ->
        if (!component.enabled || !component.exported || !component.hasLauncherFilter) {
            return@count false
        }
        if (!component.isAlias) return@count true
        val target = component.target ?: return@count false
        target in enabledActivities
    }
}

private data class ApkManifest(
    val packageName: String,
    val splitName: String?,
    val configForSplit: String?,
    val usesSplits: List<String>,
    val requiredSplitTypes: String?,
    val isFeatureSplit: Boolean,
    val isSplitRequired: Boolean,
    val launcherEntries: Int,
) {
    val requiresSplits: Boolean get() =
        splitName != null || !configForSplit.isNullOrEmpty() || !requiredSplitTypes.isNullOrEmpty() ||
            isFeatureSplit || isSplitRequired || usesSplits.isNotEmpty()
}

private fun AssetManager.inspectManifest(expectedPackage: String): ApkManifest =
    openXmlResourceParser("AndroidManifest.xml").use { xml ->
        var seenManifest = false
        var packageName = ""
        var splitName: String? = null
        var configForSplit: String? = null
        var requiredSplitTypes: String? = null
        var isFeatureSplit = false
        var isSplitRequired = false
        var applicationEnabled = true
        var activityEnabled = true
        var activityExported = true
        var activityHasLauncher = false
        var activityName = ""
        var activityTarget: String? = null
        var filterMain = false
        var filterLauncher = false
        val usesSplits = mutableListOf<String>()
        val components = mutableListOf<LauncherComponent>()
        fun componentName(raw: String?): String {
            val value = raw.orEmpty()
            return when {
                value.isEmpty() -> ""
                value.startsWith(".") -> packageName + value
                else -> value
            }
        }
        while (true) {
            val event = xml.next()
            if (event == XmlPullParser.END_DOCUMENT) break
            if (event == XmlPullParser.START_TAG) {
                when {
                    xml.depth == 1 && xml.name == "manifest" -> {
                        packageName = xml.getAttributeValue(null, "package").orEmpty()
                        splitName = xml.getAttributeValue(null, "split")?.takeIf { it.isNotEmpty() }
                        configForSplit = (xml.getAttributeValue(null, "configForSplit")
                            ?: xml.getAttributeValue(ANDROID_NS, "configForSplit"))?.takeIf { it.isNotEmpty() }
                        requiredSplitTypes = (xml.getAttributeValue(ANDROID_NS, "requiredSplitTypes")
                            ?: xml.getAttributeValue(null, "requiredSplitTypes"))?.takeIf { it.isNotEmpty() }
                        isFeatureSplit = xml.getAttributeBooleanValue(ANDROID_NS, "isFeatureSplit", false)
                        isSplitRequired = xml.getAttributeBooleanValue(ANDROID_NS, "isSplitRequired", false)
                        require(packageName == expectedPackage) { "APK 清单与包信息不符" }
                        seenManifest = true
                    }
                    xml.depth == 2 && xml.name == "application" -> {
                        applicationEnabled = xml.getAttributeBooleanValue(ANDROID_NS, "enabled", true)
                    }
                    xml.depth == 2 && xml.name == "uses-split" -> {
                        xml.getAttributeValue(ANDROID_NS, "name")?.takeIf { it.isNotEmpty() }?.let { usesSplits += it }
                    }
                    xml.depth == 3 && (xml.name == "activity" || xml.name == "activity-alias") -> {
                        activityName = componentName(xml.getAttributeValue(ANDROID_NS, "name"))
                        activityTarget = if (xml.name == "activity-alias") {
                            componentName(xml.getAttributeValue(ANDROID_NS, "targetActivity"))
                                .takeIf { it.isNotEmpty() }
                        } else null
                        activityEnabled = applicationEnabled &&
                            xml.getAttributeBooleanValue(ANDROID_NS, "enabled", true)
                        activityExported = xml.getAttributeBooleanValue(ANDROID_NS, "exported", true)
                        activityHasLauncher = false
                    }
                    xml.depth == 4 && xml.name == "intent-filter" -> {
                        filterMain = false
                        filterLauncher = false
                    }
                    xml.depth == 5 && xml.name == "action" -> {
                        if (xml.getAttributeValue(ANDROID_NS, "name") == "android.intent.action.MAIN") {
                            filterMain = true
                        }
                    }
                    xml.depth == 5 && xml.name == "category" -> {
                        if (xml.getAttributeValue(ANDROID_NS, "name") == "android.intent.category.LAUNCHER") {
                            filterLauncher = true
                        }
                    }
                }
            } else if (event == XmlPullParser.END_TAG) {
                if (xml.depth == 4 && xml.name == "intent-filter") {
                    if (filterMain && filterLauncher) activityHasLauncher = true
                } else if (xml.depth == 3 && (xml.name == "activity" || xml.name == "activity-alias")) {
                    if (activityName.isNotEmpty()) {
                        components += LauncherComponent(
                            name = activityName,
                            isAlias = xml.name == "activity-alias",
                            target = activityTarget,
                            enabled = activityEnabled,
                            exported = activityExported,
                            hasLauncherFilter = activityHasLauncher,
                        )
                    }
                }
            }
        }
        require(seenManifest) { "APK 清单缺少 manifest 节点" }
        ApkManifest(packageName, splitName, configForSplit, usesSplits, requiredSplitTypes,
            isFeatureSplit, isSplitRequired, countLauncherEntries(components))
    }

private data class InspectedApk(
    val info: PackageInfo,
    val manifest: ApkManifest,
    val signers: List<String>,
)

private data class CopiedApk(
    val token: String,
    val file: File,
    val size: Long,
    val sha256: String,
    val stat: StructStat,
)

private data class InspectedPart(val copied: CopiedApk, val apk: InspectedApk)

private data class InspectedSet(
    val base: InspectedPart,
    val splits: List<InspectedPart>,
    val label: String?,
    val launcherCount: Int,
)

// Hosts may report the archive directory or omit sourceDir. Match the base
// by exclusion, then require its own manifest to identify it as the base.
internal fun selectedBasePath(selected: Set<String>, splits: List<String>): String {
    val paths = splits.toSet()
    require(paths.size == splits.size && selected.size == paths.size + 1 && selected.containsAll(paths)) {
        "APK 清单与所选文件不符"
    }
    return selected.single { it !in paths }
}

private fun Context.inspectGuestApks(copied: List<CopiedApk>): InspectedSet {
    val cache = cacheDir
    check(cache.canonicalFile == dataDir.canonicalFile.resolve("cache") &&
        Os.lstat(cache.path).let { OsConstants.S_ISDIR(it.st_mode) && it.st_uid == Process.myUid() })
    return withInspectionArchive(copied.map { it.file }) { archive, paths ->
        val linkByPath = paths.indices.associate { paths[it].canonicalPath to copied[it] }
        val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        val info = packageManager.getPackageArchiveInfo(archive.path, flags)
            ?: throw IllegalArgumentException(packageManager.archiveSetError(paths.map { it.path }, flags))
        val app = requireNotNull(info.applicationInfo) { "APK 缺少应用信息" }
        val signers = info.signingInfo?.apkContentsSigners
        require(!signers.isNullOrEmpty() && signers.all { it.toByteArray().isNotEmpty() }) {
            "无法确认 APK 签名"
        }
        val fingerprints = signers.map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).toHexString()
        }.sorted()
        val splitPaths = (app.splitSourceDirs ?: app.splitPublicSourceDirs)?.map { File(it).canonicalPath }.orEmpty()
        val splitNames = info.splitNames.orEmpty().ifEmpty { app.splitNames.orEmpty() }.toList()
        require(splitNames.size == splitPaths.size) { "APK 分包清单不一致" }
        val basePath = selectedBasePath(linkByPath.keys, splitPaths)
        val baseCopied = linkByPath.getValue(basePath)
        app.sourceDir = basePath
        app.publicSourceDir = basePath
        app.splitSourceDirs = splitPaths.toTypedArray()
        app.splitPublicSourceDirs = splitPaths.toTypedArray()
        // An unqualified AndroidManifest.xml lookup on merged assets returns
        // the last split's manifest first. Open every part in isolation.
        fun resourcesForPart(path: String) = packageManager.getResourcesForApplication(ApplicationInfo().apply {
            packageName = info.packageName
            sourceDir = path
            publicSourceDir = path
            uid = -1
        })
        val baseResources = try {
            if (splitPaths.isEmpty()) packageManager.getResourcesForApplication(app) else resourcesForPart(basePath)
        } catch (problem: Exception) {
            throw IllegalArgumentException("无法读取 APK 清单", problem)
        }
        val baseManifest = baseResources.assets.inspectManifest(info.packageName)
        require(baseManifest.splitName == null) { "缺少基础 APK，请同时选择基础 APK 与全部分包" }
        val base = InspectedPart(baseCopied, InspectedApk(info, baseManifest, fingerprints))
        val splits = splitNames.indices.map { index ->
            val path = splitPaths[index]
            val part = linkByPath.getValue(path)
            val manifest = try {
                val resources = resourcesForPart(path)
                val parsed = resources.assets.inspectManifest(info.packageName)
                require(parsed.splitName == splitNames[index]) { "分包清单名称不一致" }
                parsed
            } catch (problem: IllegalArgumentException) {
                throw problem
            } catch (_: Exception) {
                // ABI-only/config splits can lack a resource table. The cluster parser
                // already supplied their split names; PackageInstaller revalidates them.
                ApkManifest(info.packageName, splitNames[index], null, emptyList(), null, false, false, 0)
            }
            InspectedPart(part, InspectedApk(info, manifest, emptyList()))
        }
        require(splits.size + 1 == copied.size) { "APK 清单与所选文件不符" }
        val label = app.nonLocalizedLabel?.toString() ?: app.labelRes.takeIf { it != 0 }?.let {
            try {
                // Only display labels may need a locale split.
                val resources = if (splits.isEmpty()) baseResources else packageManager.getResourcesForApplication(app)
                resources.getString(it)
            } catch (_: PackageManager.NameNotFoundException) {
                null
            } catch (_: Resources.NotFoundException) {
                null
            }
        }
        val launcherCount = (listOf(base) + splits).sumOf { it.apk.manifest.launcherEntries }
        InspectedSet(
            base = base,
            splits = splits,
            label = apkDisplayText(label)?.takeUnless { it == info.packageName },
            launcherCount = launcherCount,
        )
    }
}

private fun PackageManager.archiveSetError(paths: List<String>, flags: PackageManager.PackageInfoFlags): String {
    if (paths.size == 1) return "APK 无效、缺少配套分包或当前设备无法验证签名"
    val bases = paths.count { getPackageArchiveInfo(it, flags) != null }
    return when {
        bases == 0 -> "缺少基础 APK，请同时选择基础 APK 与全部分包"
        bases > 1 -> "一次只能选择一个基础 APK"
        else -> "APK 集合无效：包名、版本或签名不一致，或分包重复/损坏"
    }
}

// `getPackageArchiveInfo` on the inspection directory returns only the base
// signingInfo, but its GET_SIGNING_CERTIFICATES path verifies the base and every
// split code path together (AOSP ParsingPackageUtils.getSigningDetails) and
// returns null on mismatch. Comparing per-part fingerprints here would be a
// tautology, so only the base signingInfo is required; Guest PackageInstaller
// performs the final signature check when the session commits.
private fun validateInspectedSet(parts: List<InspectedPart>): Pair<InspectedPart, List<InspectedPart>> {
    require(parts.size in 1..MAX_APK_PARTS) { "APK 分包数量不符合要求" }
    require(parts.sumOf { it.copied.size } <= APK_LIMIT) { "APK 总大小超过上限" }
    val bases = parts.filter {
        it.apk.manifest.splitName == null && it.apk.manifest.configForSplit == null &&
            !it.apk.manifest.isFeatureSplit
    }
    require(bases.size == 1) {
        if (bases.isEmpty()) "缺少基础 APK，请同时选择基础 APK 与全部分包" else "一次只能选择一个基础 APK"
    }
    val base = bases.single()
    val splits = parts.filter { it !== base }
    val baseManifest = base.apk.manifest
    validateGuestApkInfo(
        base.apk.info.packageName, base.apk.info.longVersionCode,
        signed = base.apk.signers.isNotEmpty(),
        split = splits.isEmpty() && baseManifest.requiresSplits,
    )
    val names = mutableSetOf<String>()
    for (part in splits) {
        val manifest = part.apk.manifest
        val name = requireNotNull(manifest.splitName) { "分包缺少名称" }
        require(validApkSplitName(name)) { "分包名称不符合要求" }
        require(names.add(name)) { "分包名称重复：$name" }
        validateGuestApkInfo(
            part.apk.info.packageName, part.apk.info.longVersionCode,
            signed = base.apk.signers.isNotEmpty(), split = false,
        )
        require(part.apk.info.packageName == base.apk.info.packageName) { "分包与基础 APK 的包名不一致" }
        require(part.apk.info.longVersionCode == base.apk.info.longVersionCode) { "分包与基础 APK 的版本不一致" }
    }
    fun checkReferences(manifest: ApkManifest) {
        for (dependency in manifest.usesSplits) {
            require(dependency in names) { "缺少依赖的分包：$dependency" }
        }
        val parent = manifest.configForSplit
        if (!parent.isNullOrEmpty()) {
            require(parent in names) { "缺少父分包：$parent" }
        }
    }
    checkReferences(baseManifest)
    splits.forEach { checkReferences(it.apk.manifest) }
    return base to splits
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
): GuestApk = prepareGuestApks(context, listOf(uri), source, onProgress)

/** Multi-document entry for a base APK plus its splits, in any selection order. */
internal suspend fun prepareGuestApk(
    context: Context, uris: List<Uri>, source: AppOsSource, onProgress: (Int) -> Unit,
): GuestApk = prepareGuestApks(context, uris, source, onProgress)

private suspend fun prepareGuestApks(
    context: Context, uris: List<Uri>, source: AppOsSource, onProgress: (Int) -> Unit,
): GuestApk {
    require(uris.isNotEmpty()) { "请选择 APK" }
    require(uris.size <= MAX_APK_PARTS) { "APK 分包数量超过上限" }
    uris.forEach { uri ->
        require(uri.scheme == "content" && !uri.authority.isNullOrBlank()) { "请从系统文件选择器选择 APK" }
    }
    val created = mutableListOf<Pair<String, StructStat>>()
    try {
        return withContext(Dispatchers.IO) {
            val copied = mutableListOf<CopiedApk>()
            // Keep the pre-copy free space as the baseline for the whole set so
            // cumulative parts are not charged against a shrinking denominator.
            val initialAvailableBytes = context.cacheDir.usableSpace
            var usedBytes = 0L
            for ((index, uri) in uris.withIndex()) {
                currentCoroutineContext().ensureActive()
                val token = UUID.randomUUID().toString().replace("-", "")
                val file = context.guestApkFile(token)
                val descriptor = requireNotNull(context.contentResolver.openAssetFileDescriptor(uri, "r")) {
                    "无法读取所选 APK"
                }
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
                        created += token to stat
                        check(stat.privateApk())
                        val copiedResult = inputFile.createInputStream().use { input ->
                            copyGuestApkInternal(
                                input, inputFile.length, initialAvailableBytes, usedBytes,
                                context.getString(R.string.guest_apk_invalid_size, APK_LIMIT_MIB),
                                context.getString(R.string.guest_apk_no_space),
                                onProgress = { percent ->
                                    if (uris.size == 1) {
                                        onProgress(percent)
                                    } else {
                                        val mapped = if (index == uris.lastIndex && percent == 100) 100
                                        else ((index * 100 + percent) / uris.size).coerceIn(0, 99)
                                        onProgress(mapped)
                                    }
                                },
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
                        copiedResult
                    } finally {
                        Os.close(fd)
                    }
                }
                usedBytes += size
                copied += CopiedApk(token, file, size, sha256, created.last().second)
            }
            fun verifyFile(part: CopiedApk) {
                val stat = Os.lstat(part.file.path)
                check(stat.privateApk() && stat.st_size == part.size && stat.sameFile(part.stat)) {
                    "APK 缓存文件已变化"
                }
            }
            currentCoroutineContext().ensureActive()
            copied.forEach(::verifyFile)
            val inspectedSet = context.inspectGuestApks(copied)
            currentCoroutineContext().ensureActive()
            val inspected = listOf(inspectedSet.base) + inspectedSet.splits
            val (base, splits) = validateInspectedSet(inspected)
            val installed = context.installedVersion(source, base.apk.info.packageName)
            copied.forEach(::verifyFile)
            val label = inspectedSet.label
            val splitParts = splits.map { part ->
                GuestApkPart(
                    splitName = part.apk.manifest.splitName,
                    size = part.copied.size,
                    sha256 = part.copied.sha256,
                    token = part.copied.token,
                )
            }.sortedBy { it.splitName }
            val launcherCount = inspectedSet.launcherCount
            GuestApk(
                packageName = base.apk.info.packageName,
                version = base.apk.info.longVersionCode,
                size = usedBytes,
                sha256 = base.copied.sha256,
                token = base.copied.token,
                source = source,
                label = label,
                versionName = apkDisplayText(base.apk.info.versionName),
                installedVersion = installed,
                splits = splitParts,
                launcherCount = launcherCount,
            )
        }
    } catch (failure: Throwable) {
        // Also cover cancellation while dispatching a completed copy back to the UI.
        for ((token, stat) in created) {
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
    withContext(NonCancellable + Dispatchers.IO) {
        var first: Throwable? = null
        for (part in apk.parts) {
            try {
                removeGuestApk(context.guestApkFile(part.token))
            } catch (failure: Throwable) {
                if (first == null) first = failure else first.addSuppressed(failure)
            }
        }
        first?.let { throw it }
    }
