package org.openavm.userspace

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

private val daemonClaim = Regex("""OPENAVM_APEX pid=([1-9]\d{0,8}) mode=daemon claimed=1""")
private val bootstrapModules = setOf("com.android.runtime", "com.android.i18n", "com.android.tzdata", "com.android.virt")

/**
 * 仅在终止 Guest 后读取。固定镜像的 init 先挂载默认 /apex，再挂载引导 /apex。
 * 只返回原始默认清单，不生成替代文件，也不以清单代替逐包挂载与激活回执。
 */
internal fun verifiedApexManifest(
    root: File, trace: String, uid: Int, catalog: Map<String, ApexPackage>,
): File? {
    if (uid <= 0 || catalog.size != FULL_APEX_COUNT) return null
    val events = trace.lineSequence().filter { it.startsWith("OPENAVM_") }.toList()
    if (TRUNCATED_EVIDENCE in events) return null
    val pid = apexInitPid(events) ?: return null
    val daemon = events.mapNotNull { daemonClaim.matchEntire(it)?.groupValues?.get(1) }.singleOrNull()
        ?: return null
    if (daemon == pid || apexChildLoops(events, daemon, "daemon") == null) return null
    return try {
        findDefaultManifest(root.toPath(), uid, pid, catalog)
    } catch (_: java.io.IOException) {
        // 文件或 XML 读取失败时禁止把清单交给独立进程，其他诊断仍可继续。
        null
    } catch (_: java.nio.file.DirectoryIteratorException) {
        null
    }
}

private fun findDefaultManifest(directory: Path, uid: Int, pid: String, catalog: Map<String, ApexPackage>): File? {
    if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return null
    val prefix = "arm64chroot-tmpfs.$uid."
    var selected: Path? = null
    var bootstrap: Path? = null
    Files.newDirectoryStream(directory, "$prefix*").use { sessions ->
        for (session in sessions) {
            val id = session.fileName.toString().removePrefix(prefix)
            if (id.toUIntOrNull()?.toString() != id) continue
            if (!Files.isDirectory(session, NOFOLLOW_LINKS)) return null
            Files.newDirectoryStream(session, "$pid.*").use { mounts ->
                for (mount in mounts) {
                    val seq = mount.fileName.toString().removePrefix("$pid.")
                    if (seq.toUIntOrNull()?.toString() != seq) continue
                    if (!Files.isDirectory(mount, NOFOLLOW_LINKS)) return null
                    val file = mount.resolve("apex-info-list.xml")
                    val attr = try {
                        Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    } catch (_: NoSuchFileException) {
                        continue
                    }
                    if (!attr.isRegularFile || attr.size() !in 1..16384L) return null
                    val expected = when {
                        seq == "0" && selected == null -> {
                            selected = file
                            catalog
                        }
                        seq == "1" && bootstrap == null -> {
                            bootstrap = file
                            catalog.filterKeys { it in bootstrapModules }.also {
                                if (it.size != bootstrapModules.size) return null
                            }
                        }
                        else -> return null
                    }
                    val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(attr.size().toInt() + 1) }
                    if (bytes.size.toLong() != attr.size() ||
                        !activeRuntimeManifest(bytes.toString(Charsets.UTF_8), expected, requireAll = true)
                    ) return null
                }
            }
        }
    }
    val manifest = selected ?: return null
    if (bootstrap != null && bootstrap.parent.parent != manifest.parent.parent) return null
    return manifest.toFile()
}
