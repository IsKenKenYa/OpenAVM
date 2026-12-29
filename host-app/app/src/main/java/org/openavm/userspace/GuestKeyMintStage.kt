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

// The APK supplies only the service entry point. Its platform DSOs, init,
// service manager and Keystore all come from the verified Android 17 system.
internal const val KEYMINT_RC = """service openavm-keymint /system/bin/openavm-keymint --serve
    class early_hal
    user nobody
    group nobody
    disabled
    oneshot

on early-fs
    start openavm-keymint
"""

// The V6-named stub in this release implements frozen AIDL version 5.
internal const val KEYMINT_MANIFEST = """<manifest version="9.0" type="framework">
    <hal format="aidl">
        <name>android.hardware.security.keymint</name>
        <version>5</version>
        <fqname>IKeyMintDevice/default</fqname>
    </hal>
</manifest>
"""

private const val EXEC_CONTEXT = "u:object_r:hal_keymint_system_exec:s0\u0000"

internal fun checkedKeyMintDestinations(root: File): List<File> {
    require(root.canonicalFile == root && Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
    return listOf(
        "system/bin/openavm-keymint",
        "system/etc/init/openavm-keymint.rc",
        "system/etc/vintf/manifest/openavm-keymint.xml",
    ).map { path ->
        val file = root.resolve(path)
        var parent = file.parentFile
        while (parent != root) {
            check(parent != null && Files.isDirectory(parent.toPath(), NOFOLLOW_LINKS)) { "无效的 Guest KeyMint 目录" }
            parent = parent.parentFile
        }
        check(Files.notExists(file.toPath(), NOFOLLOW_LINKS)) { "Guest KeyMint 暂存冲突" }
        file
    }
}

internal suspend fun stageKeyMintService(context: Context, root: File, runId: String): Boolean =
    withContext(Dispatchers.IO) {
        check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val directory = validateGuestRoot(context.noBackupFilesDir, root)
        require(directory.name == "openavm-b-$runId")
        if (context.assets.list("probes")?.contains(KEYMINT_ASSET) != true) return@withContext false
        val (binary, rc, manifest) = checkedKeyMintDestinations(directory)
        val bytes = context.assets.open("probes/$KEYMINT_ASSET").use { it.readNBytes(65537) }
        check(bytes.size in 64..65536 && bytes[0] == 0x7f.toByte() &&
            bytes[1] == 'E'.code.toByte() && bytes[2] == 'L'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[4] == 2.toByte() && bytes[5] == 1.toByte() &&
            bytes[18] == 183.toByte() && bytes[19] == 0.toByte()) { "Guest KeyMint 需要 ARM64 ELF" }
        Files.write(binary.toPath(), bytes, CREATE_NEW)
        // The enclosing root is app-private. Guest init, SM and the service
        // see distinct UIDs and need the same read/execute modes as stage.rs.
        val readable = OsConstants.S_IRUSR or OsConstants.S_IRGRP or OsConstants.S_IROTH
        Os.chmod(binary.path, readable or OsConstants.S_IXUSR or OsConstants.S_IXGRP or OsConstants.S_IXOTH)
        val st = Os.lstat(binary.path)
        check(OsConstants.S_ISREG(st.st_mode) && st.st_uid == context.applicationInfo.uid &&
            st.st_nlink == 1L && st.st_size == bytes.size.toLong())
        // Same inode-indexed, NUL-terminated metadata used by stage.rs. This is
        // private Guest state, never a request to relabel files on the phone.
        val label = directory.resolve(".label-${st.st_dev.toString(16)}-${st.st_ino.toString(16)}")
        for ((file, text) in listOf(label to EXEC_CONTEXT, rc to KEYMINT_RC, manifest to KEYMINT_MANIFEST)) {
            Files.write(file.toPath(), text.toByteArray(Charsets.UTF_8), CREATE_NEW)
            Os.chmod(file.path, if (file == manifest) readable else OsConstants.S_IRUSR)
        }
        true
    }
