// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.apache.commons.io.IOUtils
import org.json.JSONObject

internal enum class GuestFileError { NOT_READY, NO_SPACE, TOO_LARGE, BAD_NAME, CHANGED, IO }

internal class GuestFileException(val reason: GuestFileError) : IOException()

internal data class GuestDownload(val name: String, val bytes: Long, val modified: Long)
internal data class GuestDownloadList(val files: List<GuestDownload>, val more: Boolean)

// Matches appos_proto::fileio::FILE_MAX. File names are never host paths.
private const val MAX_FILE = 2L shl 30
private fun fail(reason: GuestFileError): Nothing = throw GuestFileException(reason)

private fun transferableName(name: String?): String? {
    if (name.isNullOrBlank() || name.startsWith('.') || name.toByteArray().size > 255 ||
        name.any { it == '/' || it == '\\' || it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
    ) return null
    return name
}

internal fun transferName(name: String?): String = transferableName(name) ?: fail(GuestFileError.BAD_NAME)

internal fun guestDownloads(reply: String): GuestDownloadList {
    val header = JSONObject(reply)
    require(header.getBoolean("ok") && header.getLong("id") == 1L && header.getString("path") == "Download")
    val rows = header.getJSONArray("entries")
    val files = (0 until rows.length()).mapNotNull { i ->
        val row = rows.getJSONObject(i)
        require(row.getString("type") == "f")
        val size = row.getLong("size")
        require(size in 0..MAX_FILE)
        // Guest apps can create names the picker should never display or export.
        val name = transferableName(row.getString("name")) ?: return@mapNotNull null
        GuestDownload(name, size, row.getLong("mtime"))
    }
    return GuestDownloadList(files, header.getBoolean("more") || files.size < rows.length())
}

internal fun copySelectedDocument(input: InputStream, output: OutputStream, expected: Long): Long {
    if (expected > MAX_FILE) fail(GuestFileError.TOO_LARGE)
    val limit = if (expected < 0) MAX_FILE else expected
    val size = IOUtils.copyLarge(input, output, 0L, limit + 1, ByteArray(128 * 1024))
    if (size > MAX_FILE) fail(GuestFileError.TOO_LARGE)
    if (expected >= 0 && size != expected) fail(GuestFileError.CHANGED)
    return size
}

internal object GuestFiles {
    private suspend fun <T> stopped(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        try {
            AppOsRuntime.exclusiveSession { block() }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: GuestFileException) {
            throw failure
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if ((failure.cause as? ErrnoException)?.errno == OsConstants.ENOSPC) fail(GuestFileError.NO_SPACE)
            fail(GuestFileError.IO)
        }
    }

    // SAF providers may stream or fail halfway through a document. Give AppOS a
    // complete regular file and never mix the kernel's stderr with an export.
    private suspend inline fun <T> Context.staged(block: (File) -> T): T {
        val temp = File.createTempFile("openavm-transfer-", ".part", cacheDir)
        return try {
            block(temp)
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }

    private suspend fun call(
        context: Context, source: AppOsSource, operation: String, name: String? = null, file: File? = null,
    ): String {
        val kernel = context.applicationInfo.nativeLibraryDir + "/libapposkernel.so"
        val builder = ProcessBuilder(kernel, "--openavm-files", operation).directory(context.dataDir.canonicalFile)
        if (name != null) builder.command().add(transferName(name))
        builder.environment().apply {
            clear()
            putAll(AppOsRuntime.launchEnvironment("files", network = false, source = source))
        }
        when (operation) {
            "import" -> builder.redirectInput(requireNotNull(file))
            "export" -> builder.redirectOutput(requireNotNull(file))
            else -> require(operation == "list")
        }
        val result = collectGuestOutput(builder.start(), if (file == null) 20_000 else 180_000)
        if (result.timedOut || result.pipeIncomplete) fail(GuestFileError.IO)
        if (result.exitCode != 0) {
            val errno = result.stderr.trimEnd().substringAfterLast("openavm-files: errno=", "").toIntOrNull()
            fail(when (errno) {
                OsConstants.ENOSPC -> GuestFileError.NO_SPACE
                OsConstants.EFBIG -> GuestFileError.TOO_LARGE
                OsConstants.ENOENT, OsConstants.ENOTDIR -> GuestFileError.NOT_READY
                OsConstants.EINVAL, OsConstants.ESTALE -> GuestFileError.CHANGED
                else -> GuestFileError.IO
            })
        }
        return result.output
    }

    suspend fun list(context: Context, source: AppOsSource): GuestDownloadList = stopped {
        guestDownloads(call(context, source, "list"))
    }

    suspend fun importFile(context: Context, source: AppOsSource, uri: Uri): GuestDownload = stopped {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        val resolver = context.contentResolver
        val fields = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val (name, expected) = resolver.query(uri, fields, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) fail(GuestFileError.IO)
            val size = cursor.getColumnIndex(OpenableColumns.SIZE)
            transferName(cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))) to
                if (size < 0 || cursor.isNull(size)) -1L else cursor.getLong(size)
        } ?: fail(GuestFileError.IO)
        if (expected > MAX_FILE) fail(GuestFileError.TOO_LARGE)
        if (expected > 0 && context.cacheDir.usableSpace < 2 * expected) fail(GuestFileError.NO_SPACE)
        context.staged { temp ->
            val size = runInterruptible {
                resolver.openInputStream(uri)?.use { input ->
                    temp.outputStream().use { copySelectedDocument(input, it, expected) }
                } ?: fail(GuestFileError.IO)
            }
            currentCoroutineContext().ensureActive()
            val reply = JSONObject(call(context, source, "import", name, temp))
            require(reply.getBoolean("ok") && reply.getLong("id") == 1L && reply.getLong("size") == size)
            GuestDownload(transferName(reply.getString("name")), size, 0L)
        }
    }

    suspend fun exportFile(context: Context, source: AppOsSource, file: GuestDownload, uri: Uri) = stopped {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        // The document picker may have stayed open while the instance changed.
        if (file !in guestDownloads(call(context, source, "list")).files) fail(GuestFileError.CHANGED)
        context.staged { temp ->
            if (temp.usableSpace < file.bytes) fail(GuestFileError.NO_SPACE)
            call(context, source, "export", file.name, temp)
            if (temp.length() != file.bytes) fail(GuestFileError.CHANGED)
            runInterruptible {
                context.contentResolver.openOutputStream(uri, "wt")?.use { output ->
                    temp.inputStream().use { copySelectedDocument(it, output, file.bytes) }
                } ?: fail(GuestFileError.IO)
            }
        }
        Unit
    }
}
