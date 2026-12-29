package org.openavm.userspace

import android.content.Context
import android.content.pm.ApplicationInfo
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal const val ALLOCATOR_DIR = "openavm-allocator"
internal const val ALLOCATOR_SERVICE = "android.hardware.graphics.allocator-service.minigbm"
internal const val ALLOCATOR_ASSETS = "probes/allocator"
private const val AIDL = "android.hardware.graphics.allocator-V3-ndk.so"
private const val UTILS = "libminigbm_gralloc4_utils.so"

// Cuttlefish 17174557. The --list probe stages a private copy after init exits.
internal val allocatorFiles = mapOf(
    ALLOCATOR_SERVICE to (69_072 to "75601b94e8978667e5adcb712fc3216fe8bba58371f61bf6811e6b4dee79f698"),
    UTILS to (68_632 to "6d53aea2045966e7020cf4d0eb45981be412110b8b181fec5ce30dd81ae0d8d1"),
    AIDL to (85_504 to "a164f85076c60f7cd6bb94beb33870e30e0b731c133b3008c602d477ab0abc7a"),
)

// DT_NEEDED of the pinned service plus the two extra dependencies of the AIDL library.
internal val allocatorDependencies = setOf(
    "libcutils.so", "libdmabufheap.so", "libdrm.so", "libnativewindow.so", "libsync.so", AIDL,
    "android.hardware.graphics.mapper@4.0.so", "libbase.so", "libbinder_ndk.so", "libgralloctypes.so",
    "libhidlbase.so", "liblog.so", "libminigbm_gralloc.so", UTILS, "libc++.so", "libc.so", "libm.so",
    "libdl.so", "android.hardware.graphics.common-V7-ndk.so", "android.hardware.common-V2-ndk.so",
)
private val linkLine = Regex("""\s*([a-zA-Z0-9_+.@-]+\.so) => (/[a-zA-Z0-9_+.@/-]+) \(0x[0-9a-f]+\)""")

private fun allowedSource(name: String, path: String): Boolean = when (name) {
    AIDL, UTILS -> path == "/$ALLOCATOR_DIR/$name"
    "libdrm.so", "libminigbm_gralloc.so" -> path == "/openavm-minigbm/lib64/$name"
    "libc.so", "libm.so", "libdl.so" ->
        path == "/apex/com.android.runtime/lib64/bionic/$name" || path == "/system/lib64/$name"
    else -> path == "/system/lib64/$name"
}

internal fun allocatorLinks(result: GuestOutput): Map<String, String>? {
    if (result.exitCode != 0 || result.timedOut || result.graphicsStopped ||
        TRUNCATED_EVIDENCE in result.stderr || "CANNOT LINK EXECUTABLE" in result.stderr) return null
    val found = linkedMapOf<String, String>()
    for (line in result.output.lineSequence()) {
        if (line.isBlank()) continue
        val (name, path) = linkLine.matchEntire(line)?.destructured ?: return null
        if (name in allocatorDependencies && (!allowedSource(name, path) || found.put(name, path) != null)) return null
    }
    return found.takeIf { it.keys == allocatorDependencies }
}

/** Run Bionic's --list only. Neither the allocator's main nor its Binder registration is exercised. */
internal suspend fun checkAllocatorLink(
    context: Context, root: File, runId: String, activated: GuestActivatedApex,
): Boolean? = withContext(Dispatchers.IO) {
    check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
    val directory = validateGuestRoot(context.noBackupFilesDir, root)
    check(directory.name == "openavm-b-$runId")
    val log = File(context.cacheDir, "guest-ALLOCATOR_LINK.log")
    val names = context.assets.list(ALLOCATOR_ASSETS).orEmpty().toSet()
    if (names.isEmpty()) {
        log.writeText("run=$runId skipped=no_bundle\n")
        return@withContext null
    }
    verifyStagedGralloc(directory)
    val bytes = grallocBundleBytes(ALLOCATOR_ASSETS, allocatorFiles, names) { context.assets.open(it) }
    val dest = Files.createDirectory(directory.toPath().resolve(ALLOCATOR_DIR))
    for ((name, data) in bytes) {
        val path = Files.write(dest.resolve(name), data, CREATE_NEW)
        Os.chmod(path.toString(), OsConstants.S_IRUSR)
    }
    val runner = context.applicationInfo.runnerPrefix() + "libopenavm_runner.so"
    val command = ProcessBuilder(listOf("/system/bin/linker64", runner) + activated.allocatorLinkArguments(directory))
        .directory(directory)
    command.environment().clear()
    command.environment()["TMPDIR"] = directory.path
    currentCoroutineContext().ensureActive()
    val result = collectGuestOutput(command.start(), 8_000L)
    val links = allocatorLinks(result)
    log.writeText(buildString {
        appendLine("run=$runId valid=${links != null} exit=${result.exitCode} timeout=${result.timedOut}")
        // Keep only whitelisted paths. Discard raw linker diagnostics and load addresses.
        if (links != null) links.values.forEach { appendLine(it) }
        else {
            for (line in result.output.lineSequence().take(256)) {
                val match = linkLine.matchEntire(line)
                val name = match?.groupValues?.get(1)
                if (name == null) appendLine("unparsed")
                else if (name in allocatorDependencies)
                    appendLine("$name expectedPath=${allowedSource(name, match.groupValues[2])}")
            }
            for (name in allocatorDependencies) if (name in result.stderr) appendLine("diagnostic=$name")
        }
    })
    links != null
}
