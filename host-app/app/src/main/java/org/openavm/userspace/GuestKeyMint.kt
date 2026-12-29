package org.openavm.userspace

import android.content.Context
import android.content.pm.ApplicationInfo
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val KEYMINT_ASSET = "openavm-keymint-probe"
private const val RECEIPT = "OPENAVM_KEYMINT_V1 software=1 local=1 ping=0 version=5\n"

internal fun localKeyMintSucceeded(result: GuestOutput): Boolean =
    result.exitCode == 0 && !result.timedOut && result.output == RECEIPT

// Local object only. Never connect this diagnostic to a service manager or a host device.
internal suspend fun checkLocalKeyMint(context: Context, root: File, runId: String) = withContext(Dispatchers.IO) {
    check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
    val directory = validateGuestRoot(context.noBackupFilesDir, root)
    require(directory.name == "openavm-b-$runId")
    val log = File(context.cacheDir, "guest-KEYMINT.log")
    if (!copyProbe(context, directory, KEYMINT_ASSET)) {
        log.writeText("run=$runId skipped=missing_asset\n")
        return@withContext false
    }
    val command = ProcessBuilder(
        "/system/bin/linker64", context.applicationInfo.runnerPrefix() + "libopenavm_runner.so",
        // Match getprop's virtual ownership view for Bionic property-area checks.
        // This changes only the interpreter's Guest identity. No host privileges.
        "--no-dev", "--no-proc", "--jit", "--fake-id=0:0",
        "--bind", "${directory.path}/openavm-runtime-payload/com.android.i18n:/apex/com.android.i18n:ro",
        "-E", "LD_LIBRARY_PATH=/system/lib64:/apex/com.android.i18n/lib64:/system/lib64/bootstrap",
        directory.path, "/$KEYMINT_ASSET",
    ).directory(directory)
    command.environment().clear()
    command.environment()["TMPDIR"] = directory.path
    val started = kotlin.time.TimeSource.Monotonic.markNow()
    val result = collectGuestOutput(command.start(), 25_000L)
    val valid = localKeyMintSucceeded(result)
    val stages = result.stderr.lineSequence().filter { it.startsWith("KeyMint ") || it.startsWith("OPENAVM_JIT ") }
    log.writeText(
        "run=$runId valid=$valid exit=${result.exitCode} timeout=${result.timedOut} elapsedMs=${started.elapsedNow().inWholeMilliseconds}\n" +
            result.output + "\n" + stages.joinToString("\n") + "\n",
    )
    valid
}
