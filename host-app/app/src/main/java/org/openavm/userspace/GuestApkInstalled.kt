// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

private const val MAX_PACKAGE_LIST = 2 * 1024 * 1024L
private const val MAX_APP_ENTRIES = 4096
private val pathToken = Regex("[a-zA-Z0-9_-]+={0,2}")
private val apkDigest = Regex("[0-9a-fA-F]{64}")

/**
 * Read a stopped Guest's rw/data tree on an IO thread. A matching package may
 * predate this boot. The caller must check this run's install receipt separately.
 * [size] is the base APK size; [splits] must be the exact split set selected.
 */
internal fun verifyGuestApkInstalled(
    dataRoot: File, packageName: String, size: Long, sha256: String,
    splits: List<GuestApkPart> = emptyList(),
): Boolean {
    if (size !in 1L..APK_LIMIT || !apkDigest.matches(sha256)) return false
    val normalized = sha256.lowercase()
    val normalizedSplits = splits.map { it.copy(sha256 = it.sha256.lowercase()) }
    val parts = listOf(GuestApkPart(null, size, normalized, "0".repeat(32))) + normalizedSplits
    try {
        validateGuestApkSet(parts, requireTokens = false)
    } catch (_: IllegalArgumentException) {
        return false
    }
    val expected = normalizedSplits.associate { part ->
        "split_${requireNotNull(part.splitName)}.apk" to part
    }
    return withRegisteredPackage(dataRoot, packageName) { dir ->
        if (!regularFileMatches(dir.resolve("base.apk"), size..size) { input, bytes ->
                digestMatches(input, bytes, normalized)
            }
        ) return@withRegisteredPackage false
        val seen = mutableSetOf<String>()
        var budget = MAX_APP_ENTRIES
        Files.newDirectoryStream(dir).use { entries ->
            for (entry in entries) {
                if (--budget < 0) return@withRegisteredPackage false
                val name = entry.fileName.toString()
                // Only the selected APKs may remain in the package directory.
                // Android also writes non-APK artifacts such as .dm and .idsig.
                if (name == "base.apk" || !name.endsWith(".apk")) continue
                val part = expected[name] ?: return@withRegisteredPackage false
                if (!seen.add(name)) return@withRegisteredPackage false
                val matches = regularFileMatches(entry, part.size..part.size) { input, bytes ->
                    digestMatches(input, bytes, part.sha256)
                }
                if (!matches) return@withRegisteredPackage false
            }
        }
        seen.size == expected.size
    }
}

private fun digestMatches(input: InputStream, bytes: Long, sha256: String): Boolean {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var remaining = bytes
    while (remaining > 0) {
        val read = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
        if (read <= 0) return false
        digest.update(buffer, 0, read)
        remaining -= read
    }
    return digest.digest().toHexString().equals(sha256, ignoreCase = true)
}

// Optional hint only. Read the installed manifest without hashing a second
// APK. Android's PackageInstaller still decides update and signing policy.
internal fun installedGuestVersion(
    dataRoot: File, packageName: String, readManifest: (File) -> Pair<String, Long>?,
): Long? {
    var version: Long? = null
    val known = withRegisteredPackage(dataRoot, packageName) { dir ->
        val base = dir.resolve("base.apk")
        stableRegularFile(base, 1L..APK_LIMIT) {
            val (name, code) = readManifest(base.toFile()) ?: return@stableRegularFile false
            version = code
            name == packageName && code >= 0
        }
    }
    return if (known) version else null
}

private inline fun withRegisteredPackage(dataRoot: File, packageName: String, check: (Path) -> Boolean): Boolean {
    if (packageName.length !in 3..223 || !apkName.matches(packageName)) return false
    return try {
        val root = dataRoot.toPath()
        if (!root.isAbsolute || root != root.normalize()) return false
        // NOFOLLOW_LINKS on a leaf alone doesn't protect its parent directories.
        var current = root.root ?: return false
        for (part in root) {
            current = current.resolve(part)
            if (!Files.isDirectory(current, NOFOLLOW_LINKS)) return false
        }
        val system = root.resolve("system")
        val app = root.resolve("app")
        if (!Files.isDirectory(system, NOFOLLOW_LINKS) || !Files.isDirectory(app, NOFOLLOW_LINKS)) return false
        val registered = regularFileMatches(system.resolve("packages.list"), 1L..MAX_PACKAGE_LIST) { input, bytes ->
            val raw = input.readNBytes(bytes.toInt())
            if (raw.size.toLong() != bytes || raw.last() != '\n'.code.toByte() ||
                raw.any { it.toInt() !in 32..126 && it != '\n'.code.toByte() }
            ) {
                return@regularFileMatches false
            }
            val record = raw.toString(Charsets.US_ASCII).lineSequence().singleOrNull {
                it.substringBefore(' ') == packageName
            } ?: return@regularFileMatches false
            val uid = record.substringAfter(' ', "").substringBefore(' ')
            uid.all { it in '0'..'9' } && uid.toIntOrNull() != null
        }
        if (!registered) return false
        check(installedDir(app, packageName) ?: return false)
    } catch (_: IOException) {
        false
    } catch (_: InvalidPathException) {
        false
    } catch (_: DirectoryIteratorException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

// Only the two levels Android 17 uses. Reject ambiguous old/new copies, even
// when one of them still matches the requested digest.
private fun installedDir(app: Path, packageName: String): Path? {
    var budget = MAX_APP_ENTRIES
    var selected: Path? = null
    val prefix = "$packageName-"
    Files.newDirectoryStream(app).use { groups ->
        for (group in groups) {
            if (--budget < 0) return null
            val name = group.fileName.toString()
            if (!name.startsWith("~~")) continue
            if (!pathToken.matches(name.drop(2)) || !Files.isDirectory(group, NOFOLLOW_LINKS)) return null
            Files.newDirectoryStream(group).use { packages ->
                for (dir in packages) {
                    if (--budget < 0) return null
                    val candidate = dir.fileName.toString()
                    if (!candidate.startsWith(prefix)) continue
                    if (selected != null || !pathToken.matches(candidate.removePrefix(prefix)) ||
                        !Files.isDirectory(dir, NOFOLLOW_LINKS)
                    ) return null
                    selected = dir
                }
            }
        }
    }
    return selected
}

private inline fun stableRegularFile(path: Path, sizes: LongRange, check: (Long) -> Boolean): Boolean {
    val before = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    if (!before.isRegularFile || before.size() !in sizes || !check(before.size())) return false
    val after = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    return after.isRegularFile && after.size() == before.size() && after.fileKey() == before.fileKey() &&
        after.lastModifiedTime() == before.lastModifiedTime()
}

private inline fun regularFileMatches(path: Path, sizes: LongRange, verify: (InputStream, Long) -> Boolean): Boolean =
    stableRegularFile(path, sizes) { bytes ->
        Files.newByteChannel(path, READ, NOFOLLOW_LINKS).use { file ->
            if (file.size() != bytes) return false
            val input = Channels.newInputStream(file)
            verify(input, bytes) && input.read() == -1
        }
    }
