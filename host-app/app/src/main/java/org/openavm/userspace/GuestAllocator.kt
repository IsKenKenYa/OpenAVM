package org.openavm.userspace

import android.content.Context
import android.content.pm.ApplicationInfo
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val GPU = "u:object_r:gpu_device:s0\u0000"
private const val EXEC = "u:object_r:hal_graphics_allocator_default_exec:s0\u0000"
private const val VENDOR_ASSETS = "probes/allocator-vendor"
private const val MAPPER_ASSETS = "probes/mapper"
private const val MAPPER_HAL = "mapper.minigbm.so"
private const val MAPPER_XML = "mapper.minigbm.xml"
private const val MAPPER_CONTEXT = "mapper/minigbm u:object_r:hal_graphics_mapper_service:s0\n"
private const val MAPPER_CONTEXT_LABEL = "u:object_r:vendor_service_contexts_file:s0\u0000"
private const val ALLOCATOR_V2 = "android.hardware.graphics.allocator-V2-ndk.so"

// Cuttlefish 17174557 native Mapper 5 uses the allocator V2 ABI even though
// the allocator service is V3. sphal cannot resolve V2 from the system namespace.
private val mapperPins = mapOf(
    MAPPER_HAL to (170_344 to "62e492deebb9c99389526ff816eb30bf7a32616de6be73f030ac6591f6a70d3b"),
    MAPPER_XML to (246 to "89ea599e25d05f4316d88982b4ea9aa817add552da1817895d5e104e3a33d4c6"),
)
private val mapperGsiPin = mapOf(
    ALLOCATOR_V2 to (69_152 to "8292932c31f78c1a65603bf48927a7453b69f4e39d76cb57c74a4fbab4291c0e"),
)

internal fun guestMapperBytes(
    root: File, names: Set<String>, open: (String) -> InputStream,
): Map<String, ByteArray> {
    if (names.isEmpty()) return emptyMap()
    return grallocBundleBytes(MAPPER_ASSETS, mapperPins, names, open) + guestMapperV2(root)
}

internal fun guestMapperV2(root: File): Map<String, ByteArray> {
    val system = root.toPath().resolve("system")
    check(root.canonicalFile == root && Files.isDirectory(system, NOFOLLOW_LINKS) &&
        Files.isDirectory(system.resolve("lib64"), NOFOLLOW_LINKS)) { "Guest 系统库目录无效" }
    return grallocBundleBytes("system/lib64", mapperGsiPin, mapperGsiPin.keys) { path ->
        val src = root.toPath().resolve(path)
        check(Files.isRegularFile(src, NOFOLLOW_LINKS)) { "Guest 缺少 Mapper 所需的分配器 V2 库" }
        Files.newInputStream(src, NOFOLLOW_LINKS)
    }
}

// The service enters the vendor namespace. Unlike the private --list probe,
// it cannot rely on the GSI's copies of these non-LLNDK libraries. The three
// identical libbase, libc++ and libcutils files are already pinned by SwiftShader.
internal val allocatorVendorLibraries = mapOf(
    "android.hardware.common-V2-ndk.so" to (51_624 to
        "63f222fa90ea3c1634abe0a345fbcb9605e7ce3fdf6a9f980210b72f2a25e0be"),
    "android.hardware.graphics.common-V7-ndk.so" to (51_992 to
        "2dcdc2e9e3954e7f4861b0b9b303de8f03e9a1e5e68a48e2c5cf64ccf4f1188d"),
    "android.hardware.graphics.common@1.0.so" to (35_296 to
        "43a8d9ea11bd720a258232fd95cf0254f282d561511dfb1b5ae4d931eb71207c"),
    "android.hardware.graphics.common@1.1.so" to (35_312 to
        "71a3867f76b12e5497f7f7e2b507f888a2c7b1484822c039b38724431f551ed8"),
    "android.hardware.graphics.common@1.2.so" to (35_344 to
        "a05a66a04bf1cdcc6cff40feec14c7e248c9c3af4edc5e324ed44fe05580fa77"),
    "android.hardware.graphics.mapper@4.0.so" to (169_432 to
        "484696bd4f6e7f05e569d941bf6f5fba7fbd502c6669c657cdcae06536f494a1"),
    "libdmabufheap.so" to (102_088 to
        "a172306f15c7caa8354d02ef09a2ef99ba0cce72492700ff2eefa0d6d4bf6b39"),
    "libgralloctypes.so" to (101_592 to
        "cd40673618babbaf5057f2f721a51c5b8df5c51eb28ead32306a6a86747ab0ec"),
    "libhidlbase.so" to (728_944 to
        "14df186bf7124279346c41b7699622edc33bdfa5e6e2546068cbd5d957a40230"),
    "libutils.so" to (168_872 to
        "da129255aaf408946173dc5c12ec096d3dc913e3c9c95fd6d47c256b3b5cf35f"),
)

// Device fragment from the same Cuttlefish 17174557 allocator.minigbm.xml.
// A stable AIDL server is rejected by servicemanager without this instance.
private const val ALLOCATOR_MANIFEST = """<manifest version="9.0" type="device">
    <hal format="aidl">
        <name>android.hardware.graphics.allocator</name>
        <version>3</version>
        <fqname>IAllocator/default</fqname>
    </hal>
</manifest>
"""

// Cuttlefish 17174557. Start in core ahead of SurfaceFlinger on the private Guest vendor.
private const val ALLOCATOR_RC =
    "service vendor.graphics.allocator /vendor/bin/hw/$ALLOCATOR_SERVICE\n" +
        "    class core animation\n    user system\n    group graphics drmrpc\n" +
        "    capabilities SYS_NICE\n    onrestart restart surfaceflinger\n" +
        "    task_profiles ServiceCapacityLow\n"

private fun allocatorRoot(context: Context, root: File, runId: String): File {
    check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
    return validateGuestRoot(context.noBackupFilesDir, root).also { check(it.name == "openavm-b-$runId") }
}

internal fun installGuestAllocator(root: File, files: Map<String, ByteArray>, protect: (File, String?) -> Unit) {
    val required = grallocLibraries.keys + allocatorFiles.keys + allocatorVendorLibraries.keys
    val mapper = MAPPER_HAL in files
    val expected = if (mapper) required + mapperPins.keys + mapperGsiPin.keys else required
    check(files.keys == expected && files.values.none { it.isEmpty() })
    check(root.canonicalFile == root)
    val base = root.toPath()
    for (path in listOf("vendor", "vendor/lib64", "vendor/etc", "vendor/etc/vintf",
        "system", "system/etc", "system/etc/init", "dev")) {
        check(Files.isDirectory(base.resolve(path), NOFOLLOW_LINKS)) { "Guest 分配器目录已失效 · $path" }
    }
    val bin = base.resolve("vendor/bin")
    val libs = base.resolve("vendor/lib64")
    val dri = base.resolve("dev/dri")
    val rc = base.resolve("system/etc/init/openavm-allocator.rc")
    val manifest = base.resolve("vendor/etc/vintf/manifest")
    check(Files.notExists(manifest, NOFOLLOW_LINKS)) { "Guest Vendor 清单目录已占用" }
    val mapperDir = libs.resolve("hw")
    val selinux = base.resolve("vendor/etc/selinux")
    val contexts = selinux.resolve("vendor_service_contexts")
    if (mapper) check(Files.isDirectory(selinux, NOFOLLOW_LINKS) &&
        Files.notExists(contexts, NOFOLLOW_LINKS)) { "Guest Mapper 服务上下文目录无效或文件已占用" }
    if (mapper) check(Files.isDirectory(mapperDir, NOFOLLOW_LINKS) &&
        Files.notExists(mapperDir.resolve(MAPPER_HAL), NOFOLLOW_LINKS)) { "Guest Mapper 路径无效或已占用" }
    val dependencies = files.keys - ALLOCATOR_SERVICE - mapperPins.keys
    check(Files.notExists(bin, NOFOLLOW_LINKS) && Files.notExists(dri, NOFOLLOW_LINKS) &&
        Files.notExists(rc, NOFOLLOW_LINKS) && dependencies.all { Files.notExists(libs.resolve(it), NOFOLLOW_LINKS) }) {
        "Guest 分配器暂存路径已占用"
    }
    val hw = Files.createDirectory(Files.createDirectory(bin).resolve("hw"))
    val exe = Files.write(hw.resolve(ALLOCATOR_SERVICE), files.getValue(ALLOCATOR_SERVICE), CREATE_NEW)
    protect(exe.toFile(), EXEC)
    for (name in dependencies) {
        val library = Files.write(libs.resolve(name), files.getValue(name), CREATE_NEW)
        protect(library.toFile(), HAL_FILE)
    }
    if (mapper) {
        val hal = Files.write(mapperDir.resolve(MAPPER_HAL), files.getValue(MAPPER_HAL), CREATE_NEW)
        protect(hal.toFile(), HAL_FILE)
        // servicemanager looks up this native HAL in the Vendor map before
        // libbinder opens it. Never give default_android_service find access.
        protect(Files.write(contexts, MAPPER_CONTEXT.toByteArray(), CREATE_NEW).toFile(), MAPPER_CONTEXT_LABEL)
    }
    protect(Files.createDirectory(dri).toFile(), GPU)
    protect(Files.createFile(dri.resolve("card0")).toFile(), GPU)
    // Only publish the fixed device instance after checking the executable,
    // all its private DSOs and the two DRM markers. Keep manifest.xml intact.
    val fragment = Files.createDirectory(manifest).resolve("allocator.minigbm.xml")
    protect(Files.write(fragment, ALLOCATOR_MANIFEST.toByteArray(), CREATE_NEW).toFile(), null)
    if (mapper) {
        val xml = Files.write(manifest.resolve(MAPPER_XML), files.getValue(MAPPER_XML), CREATE_NEW)
        protect(xml.toFile(), null)
    }
    // Publish last. Any failure aborts this run and UserspaceCheck discards its root.
    val prepared = Files.write(base.resolve(".openavm-allocator.rc"), ALLOCATOR_RC.toByteArray(), CREATE_NEW)
    protect(prepared.toFile(), null)
    Files.move(prepared, rc)
}

// Retain both device identities and the two private metadata file identities outside Guest memory.
internal data class GuestAllocatorLease(
    val root: File, val dri: String, val card: String, val driMetadata: String, val cardMetadata: String,
)

internal fun allocatorLease(root: File, identify: (File) -> String): GuestAllocatorLease {
    val dev = root.toPath().resolve("dev")
    val dri = dev.resolve("dri")
    val card = dri.resolve("card0")
    check(root.canonicalFile == root && Files.isDirectory(dev, NOFOLLOW_LINKS) &&
        Files.isDirectory(dri, NOFOLLOW_LINKS) && dri.toFile().list()?.singleOrNull() == "card0" &&
        Files.isRegularFile(card, NOFOLLOW_LINKS) && Files.size(card) == 0L) { "Guest DRM 标记已更改" }
    fun label(name: String): String {
        val path = root.toPath().resolve(name)
        check(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.newInputStream(path, NOFOLLOW_LINKS).use {
            it.readNBytes(GPU.length + 1).contentEquals(GPU.toByteArray())
        }) { "Guest GPU 标签已更改" }
        return identify(path.toFile())
    }
    val dirId = identify(dri.toFile())
    val cardId = identify(card.toFile())
    return GuestAllocatorLease(root, dirId, cardId, label(dirId), label(cardId))
}

private fun checkedLease(root: File, uid: Int) = allocatorLease(root) { file ->
    val st = Os.lstat(file.path)
    val read = OsConstants.S_IRUSR
    val rw = read or OsConstants.S_IWUSR
    val expected = when (file.name) {
        "dri" -> OsConstants.S_IFDIR or rw or OsConstants.S_IXUSR
        "card0" -> OsConstants.S_IFREG or rw
        else -> OsConstants.S_IFREG or read
    }
    check(st.st_uid == uid && st.st_mode == expected && (OsConstants.S_ISDIR(expected) || st.st_nlink == 1L))
    guestLabelName(st.st_dev, st.st_ino)
}

internal suspend fun stageGuestAllocator(context: Context, root: File, runId: String): GuestAllocatorLease? =
    withContext(Dispatchers.IO) {
        val directory = allocatorRoot(context, root, runId)
        val assets = context.assets
        val names = assets.list(ALLOCATOR_ASSETS).orEmpty().toSet()
        val vendor = assets.list(VENDOR_ASSETS).orEmpty().toSet()
        val mapper = assets.list(MAPPER_ASSETS).orEmpty().toSet()
        if (names.isEmpty() && vendor.isEmpty() && mapper.isEmpty()) return@withContext null
        val libs = assets.list(GRALLOC_LIBS).orEmpty().toSet()
        val verified = grallocBundleBytes(ALLOCATOR_ASSETS, allocatorFiles, names) { assets.open(it) } +
            grallocBundleBytes(GRALLOC_LIBS, grallocLibraries, libs) { assets.open(it) } +
            grallocBundleBytes(VENDOR_ASSETS, allocatorVendorLibraries, vendor) { assets.open(it) } +
            guestMapperBytes(directory, mapper) { assets.open(it) }
        val uid = context.applicationInfo.uid
        installGuestAllocator(directory, verified) { file, label ->
            val st = Os.lstat(file.path)
            check(st.st_uid == uid)
            val read = OsConstants.S_IRUSR
            val mode = if (OsConstants.S_ISDIR(st.st_mode)) {
                check(label == GPU)
                read or OsConstants.S_IWUSR or OsConstants.S_IXUSR
            } else {
                check(OsConstants.S_ISREG(st.st_mode) && st.st_nlink == 1L)
                when (label) {
                    EXEC -> read or OsConstants.S_IXUSR or OsConstants.S_IRGRP or OsConstants.S_IXGRP or
                        OsConstants.S_IROTH or OsConstants.S_IXOTH
                    GPU -> read or OsConstants.S_IWUSR
                    else -> read
                }
            }
            Os.chmod(file.path, mode)
            if (label != null) writeGuestLabel(directory, st.st_dev, st.st_ino, label)
        }
        checkedLease(directory, uid)
    }

internal suspend fun finishGuestAllocator(
    context: Context, root: File, runId: String, lease: GuestAllocatorLease,
) = withContext(Dispatchers.IO) {
    val directory = allocatorRoot(context, root, runId)
    val current = checkedLease(directory, context.applicationInfo.uid)
    check(current == lease) { "Guest DRM 标记与启动前身份不符" }
    val base = directory.toPath()
    Files.delete(base.resolve("dev/dri/card0"))
    Files.delete(base.resolve("dev/dri"))
    Files.delete(base.resolve(current.card))
    Files.delete(base.resolve(current.dri))
}
