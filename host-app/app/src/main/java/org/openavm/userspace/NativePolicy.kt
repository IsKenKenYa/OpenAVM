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

/** DP11.261030.003 + Cuttlefish 17174557. Only AppOsRuntime runs this compiler. */
internal object NativePolicy {
    private val publish = Mutex()
    private const val SIZE = 889_797
    private const val SHA256 = "16bf6d878ddb15a939f6de4e9d641c4fdf353b16441f9d783677f60803ebae6e"

    private fun verified(path: Path): ByteArray {
        check(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) == SIZE.toLong()) {
            "原生 Guest 策略文件类型或长度不符"
        }
        val bytes = ByteArray(SIZE)
        DataInputStream(Files.newInputStream(path, NOFOLLOW_LINKS)).use {
            it.readFully(bytes)
            check(it.read() == -1) { "原生 Guest 策略长度发生变化" }
        }
        check(MessageDigest.getInstance("SHA-256").digest(bytes).toHexString() == SHA256) {
            "原生 Guest 策略摘要不符"
        }
        return bytes
    }

    /** Called after @image has initialized rw/data and the store has been verified.
     * Returns true for a new compilation, false for a verified cache hit. */
    suspend fun prepare(guest: File, compile: suspend (List<String>) -> Unit): Boolean {
        val rw = guest.resolve("rw")
        val data = rw.resolve("data")
        fun checkDirs() {
            check(data.canonicalFile == data && listOf(guest, rw, data).all {
                Files.isDirectory(it.toPath(), NOFOLLOW_LINKS)
            }) { "原生 Guest 数据目录无效" }
        }
        checkDirs()
        val target = rw.toPath().resolve("openavm-v33.policy")
        if (Files.exists(target, NOFOLLOW_LINKS)) {
            verified(target)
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
            val bytes = verified(output)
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
