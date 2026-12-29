package org.openavm.userspace

import android.content.Context
import android.content.pm.ApplicationInfo
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val PEER = "openavm-binder-peer"
private const val MAX_PEER_BYTES = 128 * 1024
private val bufferReceipt = Regex(
    """PASS Guest AppOS graphics probe: broker=([1-9][0-9]{0,9}) manager=([1-9][0-9]{0,9}) """ +
        """client=([1-9][0-9]{0,9}) fd=1 shared_pixels=16\n""",
)

// The earlier Binder check copied this exact APK asset. Revalidate it after
// Guest init and refuse redirected, replaced or populated device placeholders.
internal fun bufferBinderInputs(root: File, expectedPeer: ByteArray): Boolean {
    val peer = root.resolve(PEER).toPath()
    val dev = root.resolve("dev").toPath()
    val binder = dev.resolve("binder")
    return expectedPeer.size in 1..MAX_PEER_BYTES && root.canonicalFile == root &&
        Files.isDirectory(dev, NOFOLLOW_LINKS) && Files.notExists(dev.resolve("dri"), NOFOLLOW_LINKS) &&
        Files.isRegularFile(binder, NOFOLLOW_LINKS) && Files.size(binder) == 0L &&
        Files.isRegularFile(peer, NOFOLLOW_LINKS) && Files.newInputStream(peer, NOFOLLOW_LINKS).use {
            expectedPeer.contentEquals(it.readNBytes(expectedPeer.size + 1))
        }
}

private fun validInput(file: File, uid: Int, flags: Int): Boolean {
    val st = Os.lstat(file.path)
    return OsConstants.S_ISREG(st.st_mode) && st.st_uid == uid && st.st_nlink == 1L &&
        (st.st_mode and flags) == flags
}

internal fun recordBufferBinder(log: File, runId: String, result: GuestOutput): Boolean {
    val pids = bufferReceipt.matchEntire(result.output)?.groupValues?.drop(1)
    val stage = when {
        result.timedOut -> "timeout"
        result.graphicsStopped -> "stopped"
        TRUNCATED_EVIDENCE in result.stderr -> "truncated"
        result.exitCode != 0 -> "exit"
        pids == null -> "receipt"
        pids.toSet().size != 3 || pids.any { it.toIntOrNull() == null } -> "pid"
        else -> "ok"
    }
    val passed = stage == "ok"
    // Never persist raw traces, exception text, or unrecognized stdout.
    log.writeText(buildString {
        appendLine("run=$runId valid=$passed stage=$stage exit=${result.exitCode} timeout=${result.timedOut}")
        if (passed) append(result.output)
    })
    return passed
}

/** Independent two-peer Guest buffer transfer. No host Binder or graphics device. */
internal suspend fun checkBufferBinder(context: Context, root: File, runId: String): Boolean =
    withContext(Dispatchers.IO) {
        val app = context.applicationInfo
        check(app.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val directory = validateGuestRoot(context.noBackupFilesDir, root)
        check(directory.name == "openavm-b-$runId")
        val log = File(context.cacheDir, "guest-BUFFER_BINDER.log")
        val rw = OsConstants.S_IRUSR or OsConstants.S_IWUSR
        var stage = "inputs"
        fun fail(reason: String): Boolean {
            log.writeText("run=$runId valid=false stage=$stage error=$reason\n")
            return false
        }
        try {
            val expected = context.assets.open("probes/$PEER").use { it.readNBytes(MAX_PEER_BYTES + 1) }
            if (!bufferBinderInputs(directory, expected) ||
                !validInput(directory.resolve(PEER), app.uid, OsConstants.S_IRUSR or OsConstants.S_IXUSR) ||
                !validInput(directory.resolve("dev/binder"), app.uid, rw)) return@withContext fail("invalid")
            val executable = app.runnerPrefix() + "libopenavm_binder_probe.so"
            val builder = ProcessBuilder("/system/bin/linker64", executable, "graphics").directory(directory)
            builder.environment().clear()
            stage = "marker"
            val result = withGrallocCard(directory) { card ->
                Os.chmod(card.path, rw)
                val st = Os.lstat(card.path)
                if (st.st_uid != app.uid || st.st_nlink != 1L || st.st_size != 0L ||
                    st.st_mode != (OsConstants.S_IFREG or rw)) return@withContext fail("invalid")
                currentCoroutineContext().ensureActive()
                stage = "launch"
                val process = builder.start()
                stage = "collect"
                collectGuestOutput(process, 12_000L).also { stage = "cleanup" }
            }
            recordBufferBinder(log, runId, result)
        } catch (error: ErrnoException) {
            fail("errno_${error.errno}")
        } catch (error: IOException) {
            fail("io")
            // A failed reap or cleanup must stop the run.
            if (stage == "collect" || stage == "cleanup") throw error
            false
        }
    }
