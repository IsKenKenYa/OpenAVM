package org.openavm.userspace

import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/** 仅供已通过原生镜像摘要校验的 GSI。平台策略缓存用于调试查询，不代表 Vendor 匹配或策略已加载。 */
internal object GuestPolicy {
    const val MAX_MINUTES = 12
    const val VERSION = 33
    const val FILE = "openavm-platform.policy"
    private const val HEADER_SIZE = 20
    // 由受限 Android 17 样本的 secilc 完成全部 neverallow 检查后生成。
    // 只接受这份平台策略。Vendor 输入改变后需要重新构建和审查。
    private const val PLATFORM_SIZE = 721_079L
    private val platformSha256 = "4f1095256f49c1f93023bb3fa8c290cb6f9f34825d9be370c1dac2b5dc22b34e".hexToByteArray()

    // GSI secilc with the additional, pinned allocator domain.
    const val ALLOCATOR_HASH = "dad7db1b20dedacc4e2178bb66a0423cab6cb443c2ebfe8821930bbb865eec82"
    const val ALLOCATOR_CACHE = "openavm-allocator-$ALLOCATOR_HASH.policy"
    const val ALLOCATOR_CIL = "openavm-allocator.cil"
    private const val CIL_HASH = "b7f810a5dcb858db9a4d6e3955b4465335157f1d81437374ede695af700d5da9"
    private const val ALLOCATOR_SIZE = 725_548L
    const val COMPOSER_HASH = "32e37896182f281eb0f56d72e701f65715a0fe0742af0fe5639bfd946c042c85"
    const val COMPOSER_CACHE = "openavm-composer-$COMPOSER_HASH.policy"
    const val COMPOSER_CIL = "openavm-composer.cil"
    private const val COMPOSER_CIL_HASH = "08b37e3953975a161171572fbab4494035ab333be809be2f5a83c6c171f1e809"
    private const val COMPOSER_SIZE = 727_539L

    fun composerSource(input: java.io.InputStream): ByteArray {
        val bytes = input.readNBytes(2345)
        check(bytes.size == 2344 && MessageDigest.getInstance("SHA-256").digest(bytes).toHexString() == COMPOSER_CIL_HASH) {
            "Guest 图形合成策略源文件已变更"
        }
        return bytes
    }

    fun allocatorSource(input: java.io.InputStream): ByteArray {
        val bytes = input.readNBytes(2081)
        check(bytes.size == 2080 && MessageDigest.getInstance("SHA-256").digest(bytes).toHexString() == CIL_HASH) {
            "Guest 图形分配器策略源文件已变更"
        }
        return bytes
    }

    /** 恢复后仍需逐项检查访问决策。缓存不存在、被清理或内容变化时不创建目标文件。 */
    fun restoreVerified(cache: File, root: File, allocator: Boolean = false, composer: Boolean = false): Boolean =
        copyVerified(cache, root, replace = false, allocator = allocator, composer = composer)

    /** 仅在新编译的策略通过访问决策检查后调用。 */
    fun saveVerified(root: File, cache: File, allocator: Boolean = false, composer: Boolean = false): Boolean =
        copyVerified(root, cache, replace = true, allocator = allocator, composer = composer)

    private fun copyVerified(from: File, to: File, replace: Boolean, allocator: Boolean, composer: Boolean): Boolean {
        require(!composer || allocator)
        val (name, size, hash) = when {
            composer -> Triple(COMPOSER_CACHE, COMPOSER_SIZE, COMPOSER_HASH.hexToByteArray())
            allocator -> Triple(ALLOCATOR_CACHE, ALLOCATOR_SIZE, ALLOCATOR_HASH.hexToByteArray())
            else -> Triple(FILE, PLATFORM_SIZE, platformSha256)
        }
        val source = File(from, if (replace) FILE else name).toPath()
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) return false
        val bytes = try {
            if (Files.size(source) != size) return false
            DataInputStream(Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)).use { input ->
                val content = ByteArray(size.toInt())
                input.readFully(content)
                if (input.read() != -1) return false
                content
            }
        } catch (_: NoSuchFileException) {
            return false
        } catch (_: EOFException) {
            return false
        }
        if (!MessageDigest.isEqual(hash, MessageDigest.getInstance("SHA-256").digest(bytes))) return false

        // 只发布已校验的那一份字节。先在目标目录写完，避免读到中途失败的副本。
        val target = File(to, if (replace) name else FILE).toPath()
        val temp = Files.createTempFile(to.toPath(), FILE, ".tmp")
        try {
            Files.write(temp, bytes, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
            if (replace) Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            else Files.move(temp, target)
        } finally {
            Files.deleteIfExists(temp)
        }
        return true
    }

    /** 仅检查编译产物的长度范围与 policydb 文件头，不可据此信任文件内容。 */
    fun readSize(root: File, sample: Boolean = false): Long? {
        val filename = if (sample) "${GuestTask.POLICY_SAMPLE.name}.policy" else FILE
        val policy = File(root, filename).toPath()
        if (!Files.isRegularFile(policy, LinkOption.NOFOLLOW_LINKS)) return null
        val size = Files.size(policy)
        val min = if (sample) HEADER_SIZE.toLong() else 1024L
        if (size !in min..(32L * 1024 * 1024)) return null
        val header = ByteArray(HEADER_SIZE)
        DataInputStream(Files.newInputStream(policy, LinkOption.NOFOLLOW_LINKS)).use { it.readFully(header) }
        val data = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        if (data.int != 0xf97cff8c.toInt() || data.int != 8) return null
        val name = ByteArray(8)
        data.get(name)
        if (!name.contentEquals("SE Linux".toByteArray()) || data.int != VERSION) return null
        return size
    }
}
