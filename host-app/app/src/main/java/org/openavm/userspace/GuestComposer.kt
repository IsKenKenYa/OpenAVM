package org.openavm.userspace

import android.content.Context
import android.content.pm.ApplicationInfo
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val CACHE = "openavm-composer-17174557"
private const val SERVICE = "android.hardware.composer.hwc3-service.drm"
private const val FRAGMENT = "drm_hwcomposer_hwc3_apex_vintf"
private const val NOTICE = "NOTICE.html.gz"
private const val EXEC = "u:object_r:hal_graphics_composer_default_exec:s0\u0000"

// Cuttlefish 17174557 com.android.hardware.graphics.composer.drm_hwcomposer.
// This optional private cache is never searched for libraries by the host linker.
internal val composerPins = mapOf(
    SERVICE to (512_392 to "fa84075c507c1561169395862a8857d2324236012e5330fab4397384ee7720cb"),
    FRAGMENT to (394 to "43ad6fb027e5a921bdbd56d2cbe2c80bcee35bc380f5962efc53e0c41f4ea889"),
    NOTICE to (74_896 to "40e4c893ff84ed02fd0165c1852c7b191c949a875da51f30f311ad863e225c97"),
    "android.hardware.graphics.composer3-V5-ndk.so" to (252_440 to
        "29ff941d2e475bc0169bb180f8158b60c0eaceb316b5e9fd1d9deac71748c390"),
    "android.hardware.drm.common-V1-ndk.so" to (51_312 to
        "629fafdf6a042fe1ca4cbfdc30648eeef0b8df5e59aaa624c5f8ddb350fc54bb"),
    "libui.so" to (460_632 to "a313bf5aced174f4809d530d5c65a0855c422fec9711025d3d129ffbbf6fe931"),
    "libaconfig_storage_read_api_cc.so" to (190_760 to
        "85fe2d617a22bccef7993e42a85c7404ff74ca96ce3e758449e924feb533b336"),
    "android.hardware.graphics.mapper@3.0.so" to (135_952 to
        "787a67ad3ca159ae5bc3d89041213c6e2bcff7eba1f1ef749223f8783594800b"),
    "android.hardware.graphics.mapper@2.1.so" to (119_424 to
        "a333c8fa6682b6626ace46e7471c1b43e958ec9a91d76560d8dbcbcfb91ab6b6"),
    "android.hardware.graphics.mapper@2.0.so" to (119_312 to
        "2e105d9fe0c3e9a5cdd3aa28d6254fc31590fb6064b97d962a51616727593ae3"),
    "android.hardware.graphics.allocator@4.0.so" to (118_968 to
        "37227ff397c80eadc40536c46ff1d5bf4482f2af1fdf7c34bffa4e6431fe3924"),
    "android.hardware.graphics.allocator@3.0.so" to (119_096 to
        "7b694b3f3f1bc2676b311cabdcda6792db1f19d6a910f9e5dac73780417b6001"),
    "android.hardware.graphics.allocator@2.0.so" to (119_096 to
        "4dde135b1d9a4d286f7190e4ec643baad036cfc1ae8aaef842afeae0ce3a56e4"),
    "liblz4.so" to (183_640 to "2df3c3e9b75102afb787c580f98a2ca1f949ab5c3b66c69001dc0ec45c691ce4"),
    "drm_hwcomposer_atom_reporter.so" to (35_928 to
        "4b28a55f7a2f2a788b5aef3303c4b0c3e4d35f8a891118a9c119a4bf11c00935"),
)

// Reuse the 14 identical Vendor ELFs and the GSI's already verified Mapper V2
// interface. Never replace it with the APEX's different same-named library.
internal val composerSharedPins = allocatorVendorLibraries - "libdmabufheap.so" + mapOf(
    "libdrm.so" to grallocLibraries.getValue("libdrm.so"),
    "libbase.so" to (251_296 to "53c64e39760533b9046a9679fc138580ce44c9c8845fc740c09fa8f76be55ced"),
    "libc++.so" to (1_154_016 to "c2b72fa9b5c3dd375e331439ce78276836a758a942632f27d766533365fd6f8f"),
    "libcutils.so" to (118_352 to "d1237ed4e41d83b186424f4a0035723de9ecc633034f393bc62a32284cf27fd6"),
    "libhardware.so" to (51_416 to "cb0ecbe525f8383f784598474e8d69b179b68c2e7363b080ef330f1d72e4877d"),
    "android.hardware.graphics.allocator-V2-ndk.so" to (69_152 to
        "8292932c31f78c1a65603bf48927a7453b69f4e39d76cb57c74a4fbab4291c0e"),
)

// Only the checked Guest software compositor uses this RC. Defer shader
// compilation until actual use instead of warming the cache in the interpreter.
private const val RC =
    "on early-init\n    setprop service.sf.prime_shader_cache false\n\n" +
        "service vendor.hwcomposer-3 /vendor/bin/hw/$SERVICE\n" +
        "    class core animation\n" +
        "    interface aidl android.hardware.graphics.composer3.IComposer/default\n" +
        "    user system\n    group graphics drmrpc\n    capabilities SYS_NICE\n" +
        "    onrestart restart surfaceflinger\n    task_profiles ServiceCapacityLow\n"

internal fun composerCacheBytes(cache: File, checkOwner: (File) -> Unit): Map<String, ByteArray>? {
    val source = cache.resolve(CACHE)
    if (Files.notExists(source.toPath(), NOFOLLOW_LINKS)) return null
    check(source.canonicalFile == source && Files.isDirectory(source.toPath(), NOFOLLOW_LINKS)) {
        "Guest 合成服务缓存目录无效"
    }
    checkOwner(source)
    val names = checkNotNull(source.list()) { "无法读取 Guest 合成服务缓存目录" }.toSet()
    check(names == composerPins.keys) { "Guest 合成服务缓存不完整或含额外文件" }
    return grallocBundleBytes(CACHE, composerPins, names) { path ->
        val file = cache.resolve(path)
        check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) { "Guest 合成服务缓存文件无效 · $path" }
        checkOwner(file)
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS)
    }
}

internal fun verifyComposerDependencies(root: File, checkLabel: (File) -> Unit) {
    val vendor = root.toPath().resolve("vendor")
    check(root.canonicalFile == root && Files.isDirectory(vendor, NOFOLLOW_LINKS) &&
        Files.isDirectory(vendor.resolve("lib64"), NOFOLLOW_LINKS))
    grallocBundleBytes("vendor/lib64", composerSharedPins, composerSharedPins.keys) { path ->
        val file = root.resolve(path)
        check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) { "Guest 合成服务缺少共享库 · $path" }
        checkLabel(file)
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS)
    }
}

internal fun installGuestComposer(root: File, files: Map<String, ByteArray>, protect: (File, String?) -> Unit) {
    check(files.keys == composerPins.keys && files.values.none { it.isEmpty() })
    check(root.canonicalFile == root)
    val base = root.toPath()
    for (name in listOf("vendor", "vendor/bin", "vendor/bin/hw", "vendor/lib64", "vendor/etc",
        "vendor/etc/vintf", "vendor/etc/vintf/manifest", "system", "system/etc", "system/etc/init")) {
        check(Files.isDirectory(base.resolve(name), NOFOLLOW_LINKS)) { "Guest 合成服务目录无效 · $name" }
    }
    val service = base.resolve("vendor/bin/hw/$SERVICE")
    val libs = base.resolve("vendor/lib64")
    val manifest = base.resolve("vendor/etc/vintf/manifest/composer.drm.xml")
    val prepared = base.resolve(".openavm-composer.rc")
    val rc = base.resolve("system/etc/init/openavm-composer.rc")
    val additions = files.keys - SERVICE - FRAGMENT - NOTICE
    check(listOf(service, manifest, prepared, rc).all { Files.notExists(it, NOFOLLOW_LINKS) } &&
        additions.all { Files.notExists(libs.resolve(it), NOFOLLOW_LINKS) }) { "Guest 合成服务路径已占用" }
    for (name in additions) {
        protect(Files.write(libs.resolve(name), files.getValue(name), CREATE_NEW).toFile(), HAL_FILE)
    }
    protect(Files.write(service, files.getValue(SERVICE), CREATE_NEW).toFile(), EXEC)
    protect(Files.write(manifest, files.getValue(FRAGMENT), CREATE_NEW).toFile(), null)
    // Publish the init entry last. The caller discards the session root on failure.
    protect(Files.write(prepared, RC.toByteArray(), CREATE_NEW).toFile(), null)
    Files.move(prepared, rc)
}

internal suspend fun guestComposerRequested(context: Context): Boolean = withContext(Dispatchers.IO) {
    !Files.notExists(context.cacheDir.resolve(CACHE).toPath(), NOFOLLOW_LINKS)
}

internal suspend fun stageGuestComposer(context: Context, root: File, runId: String): Boolean =
    withContext(Dispatchers.IO) {
        check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val directory = validateGuestRoot(context.noBackupFilesDir, root)
        check(directory.name == "openavm-b-$runId")
        val uid = context.applicationInfo.uid
        val read = OsConstants.S_IRUSR
        val files = composerCacheBytes(context.cacheDir.canonicalFile) { file ->
            val st = Os.lstat(file.path)
            check(st.st_uid == uid)
            if (OsConstants.S_ISDIR(st.st_mode)) {
                check((st.st_mode and (OsConstants.S_IRWXG or OsConstants.S_IRWXO)) == 0)
            } else {
                val ro = OsConstants.S_IFREG or read
                check(st.st_nlink == 1L && (st.st_mode == ro || st.st_mode == (ro or OsConstants.S_IWUSR)))
            }
        } ?: return@withContext false
        verifyComposerDependencies(directory) { file ->
            val st = Os.lstat(file.path)
            check(st.st_uid == uid && st.st_nlink == 1L && st.st_mode == (OsConstants.S_IFREG or read))
            val label = directory.resolve(guestLabelName(st.st_dev, st.st_ino))
            val meta = Os.lstat(label.path)
            check(meta.st_uid == uid && meta.st_nlink == 1L && meta.st_mode == (OsConstants.S_IFREG or read))
            check(Files.newInputStream(label.toPath(), NOFOLLOW_LINKS).use {
                it.readNBytes(HAL_FILE.length + 1).contentEquals(HAL_FILE.toByteArray())
            }) { "Guest 合成服务共享库标签无效 · ${file.name}" }
        }
        installGuestComposer(directory, files) { file, label ->
            val st = Os.lstat(file.path)
            check(st.st_uid == uid && st.st_nlink == 1L && OsConstants.S_ISREG(st.st_mode))
            val mode = if (label == EXEC) {
                read or OsConstants.S_IXUSR or OsConstants.S_IRGRP or OsConstants.S_IXGRP or
                    OsConstants.S_IROTH or OsConstants.S_IXOTH
            } else read
            Os.chmod(file.path, mode)
            if (label != null) writeGuestLabel(directory, st.st_dev, st.st_ino, label)
        }
        true
    }
