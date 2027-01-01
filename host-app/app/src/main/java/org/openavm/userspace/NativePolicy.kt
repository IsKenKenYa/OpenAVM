// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The two pinned Android 17 platforms share the virtual Cuttlefish 17174557 vendor. */
internal object NativePolicy {
    private val publish = Mutex()

    private class Pin(val size: Int, val sha256: String)
    private val dp11 = Pin(889_797, "16bf6d878ddb15a939f6de4e9d641c4fdf353b16441f9d783677f60803ebae6e")
    private val cp2a = Pin(1_173_233, "c6c87777f3f5eb88ea195458acc1ffc7fe55e8cf938f2b3641863ff48733f631")

    private fun Pin.verified(path: Path): ByteArray {
        check(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) == size.toLong()) {
            "原生 Guest 策略文件类型或长度不符"
        }
        val bytes = ByteArray(size)
        DataInputStream(Files.newInputStream(path, NOFOLLOW_LINKS)).use {
            it.readFully(bytes)
            check(it.read() == -1) { "原生 Guest 策略长度发生变化" }
        }
        check(MessageDigest.getInstance("SHA-256").digest(bytes).toHexString() == sha256) {
            "原生 Guest 策略摘要不符"
        }
        return bytes
    }

    /** Called after @image has initialized rw/data and the store has been verified.
     * Returns true for a new compilation, false for a verified cache hit. */
    suspend fun prepare(guest: File, compile: suspend (List<String>) -> Unit): Boolean {
        // Mirror the native layout gate. Never select a policy by the output's size or digest.
        check(guest.parentFile?.name == "no_backup") { "原生 Guest 数据目录无效" }
        val pin = when (guest.name) {
            "appos-guest", "appos-ota" -> dp11
            "appos-framework" -> cp2a
            else -> error("原生 Guest 数据目录无效")
        }
        val rw = guest.resolve("rw")
        val data = rw.resolve("data")
        fun checkDirs() {
            check(data.canonicalFile == data && listOf(guest, rw, data).all {
                Files.isDirectory(it.toPath(), NOFOLLOW_LINKS)
            }) { "原生 Guest 数据目录无效" }
        }
        checkDirs()
        // Keep the old cache available for rollback. Never accept it for a new Vendor policy.
        val suffix = if (pin === dp11) "" else "-${pin.sha256.take(8)}"
        val target = rw.toPath().resolve("openavm-v33$suffix.policy")
        if (Files.exists(target, NOFOLLOW_LINKS)) {
            pin.verified(target)
            return false
        }
        val output = Files.createTempFile(data.toPath(), "openavm-", ".policy")
        try {
            // Preserve neverallow checks. No shell, caller paths or extra CIL inputs.
            compile(listOf(
                "@image", "/system/bin/secilc", "/system/etc/selinux/plat_sepolicy.cil",
                "-m", "-M", "true", "-G", "-c", "33", "/system/etc/selinux/mapping/202604.cil",
                "-o", "/data/${output.fileName}", "-f", "/dev/null",
                "/system_ext/etc/selinux/system_ext_sepolicy.cil", "/system_ext/etc/selinux/mapping/202604.cil",
                "/product/etc/selinux/product_sepolicy.cil", "/product/etc/selinux/mapping/202604.cil",
                "/vendor/etc/selinux/plat_pub_versioned.cil", "/vendor/etc/selinux/vendor_sepolicy.cil",
                "/system/etc/selinux/plat_sepolicy_genfs_202604.cil",
            ))
            checkDirs()
            val bytes = pin.verified(output)
            // Publish outside Guest /data. V2417A denies hard links to app files.
            // Serialize the same-directory move and never request replacement.
            val pending = Files.createTempFile(rw.toPath(), ".openavm-", ".pending")
            try {
                Files.write(pending, bytes, WRITE, NOFOLLOW_LINKS)
                publish.withLock {
                    currentCoroutineContext().ensureActive()
                    checkDirs()
                    Files.move(pending, target)
                }
            } finally {
                Files.deleteIfExists(pending)
            }
            return true
        } finally {
            checkDirs()
            Files.deleteIfExists(output)
        }
    }
}
