package org.openavm.userspace

import android.content.Context
import android.content.pm.ApplicationInfo
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.DigestInputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val HAL = "vulkan.pastel.so"
private const val MANIFEST = "swiftshader.sha256"
private const val DEPENDENCIES = "probes/swiftshader/lib64"
internal const val HAL_FILE = "u:object_r:same_process_hal_file:s0\u0000"
private const val HAL_DIRECTORY = "u:object_r:vendor_hal_file:s0\u0000"

// Cuttlefish 17174557. Only the fixed HAL and its private vendor dependencies
// are eligible. The asset manifest cannot supply a path or select a library.
private data class SoftwareLibrary(val name: String, val bytes: Long, val sha256: String)
private val libraries = listOf(
    SoftwareLibrary(HAL, 28_672_328, "8d19a185aaec32ffe4f9657a08db2652e857718d3a7380a0407f213337ccef35"),
    SoftwareLibrary("libbase.so", 251_296, "53c64e39760533b9046a9679fc138580ce44c9c8845fc740c09fa8f76be55ced"),
    SoftwareLibrary("libc++.so", 1_154_016, "c2b72fa9b5c3dd375e331439ce78276836a758a942632f27d766533365fd6f8f"),
    SoftwareLibrary("libcutils.so", 118_352, "d1237ed4e41d83b186424f4a0035723de9ecc633034f393bc62a32284cf27fd6"),
    SoftwareLibrary("libhardware.so", 51_416, "cb0ecbe525f8383f784598474e8d69b179b68c2e7363b080ef330f1d72e4877d"),
)

/** Called only for the verified graphics run. The disposable root owns every new file. */
internal suspend fun stageGuestSoftwareVulkan(context: Context, root: File, runId: String): Boolean =
    withContext(Dispatchers.IO) {
        check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val directory = validateGuestRoot(context.noBackupFilesDir, root)
        require(directory.name == "openavm-b-$runId")
        val assets = context.assets
        val probes = assets.list("probes").orEmpty().toSet()
        val deps = assets.list(DEPENDENCIES).orEmpty().toSet()
        if (!hasSoftwareVulkan(probes, deps) { assets.open("probes/$MANIFEST") }) return@withContext false
        installGuestSoftwareVulkan(directory, { path ->
            val name = path.fileName.toString()
            val asset = if (name == HAL) "probes/$HAL" else "$DEPENDENCIES/$name"
            assets.open(asset).use { copySoftwareVulkan(it, path) }
        }) { file, label ->
            // The Guest uses the same private inode labels as stage.rs. Never set host xattrs.
            val st = Os.lstat(file.path)
            check(st.st_uid == context.applicationInfo.uid)
            if (label == HAL_DIRECTORY) {
                check(OsConstants.S_ISDIR(st.st_mode))
            } else {
                check(OsConstants.S_ISREG(st.st_mode) && st.st_nlink == 1L && st.st_size > 0)
                Os.chmod(file.path, OsConstants.S_IRUSR)
            }
            if (label != null) writeGuestLabel(directory, st.st_dev, st.st_ino, label)
        }
    }

internal fun guestLabelName(device: Long, inode: Long) =
    ".label-${device.toString(16)}-${inode.toString(16)}"

internal fun writeGuestLabel(root: File, device: Long, inode: Long, label: String) {
    val metadata = root.resolve(guestLabelName(device, inode))
    Files.write(metadata.toPath(), label.toByteArray(), CREATE_NEW)
    Os.chmod(metadata.path, OsConstants.S_IRUSR)
}

internal fun hasSoftwareVulkan(probes: Set<String>, dependencies: Set<String>, manifest: () -> InputStream): Boolean {
    if (HAL !in probes && MANIFEST !in probes && dependencies.isEmpty()) return false
    check(HAL in probes && MANIFEST in probes && dependencies == libraries.drop(1).map { it.name }.toSet()) {
        "SwiftShader 资产缺失或包含额外的依赖库"
    }
    val expected = libraries.joinToString("") { "${it.sha256}  ${it.name}\n" }.toByteArray(Charsets.US_ASCII)
    check(manifest().use { it.readNBytes(expected.size + 1) }.contentEquals(expected)) { "SwiftShader 清单与固定版本不符" }
    return true
}

internal fun copySoftwareVulkan(input: InputStream, target: Path) {
    val library = libraries.single { it.name == target.fileName.toString() }
    val digest = MessageDigest.getInstance("SHA-256")
    val stream = DigestInputStream(input, digest)
    Files.newOutputStream(target, CREATE_NEW, NOFOLLOW_LINKS).use { output ->
        val buffer = ByteArray(64 * 1024)
        var remaining = library.bytes
        while (remaining > 0) {
            val count = stream.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            check(count > 0) { "SwiftShader 动态库不完整 · ${library.name}" }
            output.write(buffer, 0, count)
            remaining -= count
        }
        check(stream.read() == -1 && digest.digest().toHexString() == library.sha256) {
            "SwiftShader 动态库长度或摘要与固定版本不符 · ${library.name}"
        }
    }
}

internal fun installGuestSoftwareVulkan(
    root: File, copyLibrary: (Path) -> Unit, protect: (File, String?) -> Unit,
): Boolean {
    val vendor = root.toPath().resolve("vendor")
    val properties = vendor.resolve("build.prop")
    check(root.canonicalFile == root && Files.isDirectory(vendor, NOFOLLOW_LINKS) &&
        Files.isRegularFile(properties, NOFOLLOW_LINKS) && Files.notExists(vendor.resolve("lib64"), NOFOLLOW_LINKS)) {
        "Guest 虚拟 Vendor 目录无效或已使用"
    }
    val original = Files.newInputStream(properties, NOFOLLOW_LINKS).use { it.readNBytes(4097) }
    val props = original.toString(Charsets.UTF_8)
    check(original.size <= 4096 && props.endsWith('\n') && "ro.hardware.egl=angle" in props.lines() &&
        props.lineSequence().none { it.substringBefore('=').trim() in setOf("ro.hardware.vulkan", "ro.vulkan.apex") }) {
        "Guest Vendor 图形属性与预期不符"
    }
    // Publish the property only after verifying the pinned driver. UserspaceCheck
    // deletes the disposable root on all exits, including a failed copy.
    val libs = Files.createDirectory(vendor.resolve(".swiftshader"))
    val hardware = Files.createDirectory(libs.resolve("hw"))
    protect(hardware.toFile(), HAL_DIRECTORY)
    for (library in libraries) {
        val path = (if (library.name == HAL) hardware else libs).resolve(library.name)
        copyLibrary(path)
        protect(path.toFile(), HAL_FILE)
    }
    val updated = vendor.resolve(".swiftshader.prop")
    Files.write(updated, original + "ro.hardware.vulkan=pastel\n".toByteArray(), CREATE_NEW)
    protect(updated.toFile(), null)
    Files.move(libs, vendor.resolve("lib64"))
    Files.move(updated, properties, ATOMIC_MOVE, REPLACE_EXISTING)
    return true
}
