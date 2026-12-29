package org.openavm.userspace

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/** 停止 Guest 后只读核对生成文件。独立测试与 init 的挂载目录不共用证据。 */
internal object GuestLinkerConfig {
    const val TARGET = "openavm-ld-test"
    private const val MAX_BYTES = 1024L * 1024
    private val pathMapping = Regex("""dir\.[\w.-]+[ \t]*=[ \t]*/\S+""")
    private val searchPath = Regex("""namespace\.default\.search\.paths[ \t]*=[ \t]*/\S+""")
    private val policy = Regex("""(?m)^OPENAVM_POLICY pid=([1-9]\d{0,8}) version=${GuestPolicy.VERSION} generation=1$""")

    data class Evidence(
        val validBase: Boolean,
        val log: String,
        val validRuntime: Boolean = false,
    )

    fun prepare(root: File) {
        Files.createDirectory(root.toPath().resolve(TARGET))
    }

    private fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    private fun size(path: Path): Long? {
        val attr = attributes(path) ?: return null
        if (!attr.isRegularFile || attr.size() !in 0..MAX_BYTES) throw IOException("invalid " + path.fileName)
        return attr.size()
    }

    fun inspect(root: File): Evidence = readEvidence {
        inspectTarget(root.toPath().resolve(TARGET))
    }

    // 上游 path.c 按宿主 UID、会话编号分组，每个 tmpfs 以创建者 PID 和递增序号命名。
    // 只认本轮 init 的 bootstrap 绑定挂载，不回退到原始 /linkerconfig 或 default 的占位文件。
    fun inspectInit(root: File, trace: String, uid: Int): Evidence = readEvidence {
        val identity = policy.findAll(trace).singleOrNull()
            ?: return@readEvidence Evidence(false, "linkerconfig invalid_init_identity")
        val pid = identity.groupValues[1]
        if (uid <= 0 || execRecord.findAll(trace).none {
                it.range.first > identity.range.last && it.groupValues[2] == "linkerconfig" && it.groupValues[1] != pid
            }
        ) return@readEvidence Evidence(false, "linkerconfig missing_init_exec")
        val directory = root.toPath()
        if (attributes(directory)?.isDirectory != true) return@readEvidence Evidence(false, "linkerconfig invalid_root")
        val prefix = "arm64chroot-tmpfs.$uid."
        val candidates = mutableListOf<Path>()
        Files.newDirectoryStream(directory, "$prefix*").use { sessions ->
            for (session in sessions) {
                val id = session.fileName.toString().removePrefix(prefix)
                if (id.toUIntOrNull()?.toString() != id || attributes(session)?.isDirectory != true) continue
                Files.newDirectoryStream(session, "$pid.*").use { mounts ->
                    for (mount in mounts) {
                        val seq = mount.fileName.toString().removePrefix("$pid.")
                        if (seq.toUIntOrNull()?.toString() != seq || attributes(mount)?.isDirectory != true) continue
                        val target = mount.resolve("bootstrap")
                        if (attributes(target)?.isDirectory == true && attributes(target.resolve("ld.config.txt")) != null) {
                            candidates.add(target)
                            if (candidates.size > 1) return@readEvidence Evidence(false, "linkerconfig ambiguous_init_mount")
                        }
                    }
                }
            }
        }
        val target = candidates.singleOrNull() ?: return@readEvidence Evidence(false, "linkerconfig missing_init_mount")
        val result = inspectTarget(target)
        result.copy(log = result.log + "\ninitPid=$pid mount=${directory.relativize(target)}")
    }

    private inline fun readEvidence(block: () -> Evidence): Evidence = try {
        block()
    } catch (error: DirectoryIteratorException) {
        Evidence(false, "linkerconfig directory_error=" + error.cause?.javaClass?.simpleName)
    } catch (error: IOException) {
        Evidence(false, "linkerconfig error=" + error.javaClass.simpleName + " " + error.message.orEmpty().take(128))
    }

    private fun readConfig(path: Path, length: Long): ByteArray {
        val bytes = ByteArray(length.toInt())
        DataInputStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)).use {
            it.readFully(bytes)
            if (it.read() != -1) throw IOException("changed " + path.fileName)
        }
        return bytes
    }

    private fun inspectTarget(target: Path): Evidence {
        if (attributes(target)?.isDirectory != true) return Evidence(false, "linkerconfig invalid_target")
        val base = target.resolve("ld.config.txt")
        val baseSize = size(base)
        val librariesSize = size(target.resolve("apex.libraries.config.txt"))
        val runtime = target.resolve("com.android.runtime")
        val runtimeSize = attributes(runtime)?.let {
            if (!it.isDirectory) return Evidence(false, "linkerconfig invalid_runtime")
            size(runtime.resolve("ld.config.txt"))
        }
        val metadata = "linkerconfig baseBytes=$baseSize apexLibrariesBytes=$librariesSize runtimeBytes=$runtimeSize"
        if (baseSize == null || baseSize == 0L) return Evidence(false, metadata)
        val bytes = readConfig(base, baseSize)
        val text = bytes.toString(Charsets.UTF_8)
        val dir = text.lineSequence().firstOrNull { pathMapping.matches(it.trim()) }
        val search = text.lineSequence().firstOrNull { searchPath.matches(it.trim()) }
        val valid = dir != null && search != null && '\u0000' !in text && '\uFFFD' !in text
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        val module = if (runtimeSize != null && runtimeSize > 0)
            readConfig(runtime.resolve("ld.config.txt"), runtimeSize) else null
        val runtimeHash = module?.let { MessageDigest.getInstance("SHA-256").digest(it).toHexString() }
        val lines = module?.toString(Charsets.UTF_8)?.lines().orEmpty().map { it.trim() }
        val section = lines.indexOf("[com.android.runtime]")
        val runtimeValid = valid && section > 0 &&
            lines.none { '\u0000' in it || '\uFFFD' in it } &&
            "dir.com.android.runtime = /apex/com.android.runtime/bin" in lines.take(section) &&
            "namespace.com_android_runtime.search.paths = /apex/com.android.runtime/\${LIB}" in
                lines.drop(section + 1).takeWhile { !it.startsWith("[") }
        return Evidence(valid, "$metadata validBase=$valid sha256=$hash\n" +
            listOfNotNull(dir, search).joinToString("\n") { it.take(240) } +
            "\nvalidRuntime=$runtimeValid runtimeSha256=$runtimeHash", runtimeValid)
    }
}
