package org.openavm.userspace

import android.content.Context
import android.content.pm.ApplicationInfo
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import org.json.JSONObject
import org.openavm.nativebridge.OpenAvmNativeBridge

private const val CAPEX_BYTES = 21_704_704L
private const val CAPEX_SHA = "3691c51df3207453a65c5ab8c3b336a8fd9cedfb732b48ab09de9cb9fae4fe80"
private const val ART_BYTES = 46_620_672L
private const val ART_SHA = "a6f5b6c5d14cdb3bfcda946bc19ae485da494cc3b01dd4bcf8597b0ce8a975dc"

/** 在后台准备阶段同步调用，在 Guest 进程启动前完成。失败时由外层清理本轮临时根。 */
internal fun stageGuestArt(context: Context, root: File) {
    check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
    val directory = extractGuestArt(context.noBackupFilesDir, root)
    val response = JSONObject(OpenAvmNativeBridge.nativeStageArtJson(directory.path))
    check(response.opt("ok") == "true") { response.optString("error", "ART APEX 准备失败") }
}

// 只接受固定 GSI 的压缩包。在同一个私有文件描述符上先核对原始包，再解压。
internal fun extractGuestArt(parent: File, root: File): File {
    val dir = validateGuestRoot(parent, root).toPath()
    val source = dir.resolve("openavm-art.capex")
    val system = dir.resolve("system")
    val apex = system.resolve("apex")
    check(Files.isRegularFile(source, NOFOLLOW_LINKS) &&
        Files.isDirectory(system, NOFOLLOW_LINKS) && Files.isDirectory(apex, NOFOLLOW_LINKS)) {
        "ART 暂存目录或 CAPEX 无效"
    }
    Files.newByteChannel(source, READ, NOFOLLOW_LINKS).use { file ->
        check(file.size() == CAPEX_BYTES) { "ART CAPEX 长度不符" }
        val input = Channels.newInputStream(file)
        verifyArtBytes(input, CAPEX_BYTES, CAPEX_SHA)
        file.position(0)
        extractOriginalArt(input, apex.resolve("com.android.art.apex"), ART_BYTES, ART_SHA)
    }
    return dir.toFile()
}

private fun verifyArtBytes(input: InputStream, length: Long, sha: String, out: OutputStream? = null) {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var remaining = length
    while (remaining > 0) {
        val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
        check(count > 0) { "ART 包内容不完整" }
        digest.update(buffer, 0, count)
        out?.write(buffer, 0, count)
        remaining -= count
    }
    check(input.read() == -1 && digest.digest().toHexString() == sha) { "ART 包长度或摘要不符" }
}

/** 仅流式解压 original_apex，不使用归档内的路径创建任何文件。 */
internal fun extractOriginalArt(input: InputStream, target: Path, length: Long, sha: String) {
    require(length in 1..ART_BYTES)
    val output = Files.newOutputStream(target, CREATE_NEW, NOFOLLOW_LINKS)
    var complete = false
    try {
        output.use { out ->
            ZipInputStream(input.buffered(64 * 1024)).use { zip ->
                var found = false
                val metadata = mutableSetOf("AndroidManifest.xml", "apex_build_info.pb", "apex_manifest.pb", "apex_pubkey")
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.name != "original_apex") {
                        check(metadata.remove(entry.name) && entry.method == ZipEntry.STORED && entry.size in 1L..8192L) {
                            "ART CAPEX 元数据不符"
                        }
                        continue
                    }
                    check(!found && entry.method == ZipEntry.DEFLATED) { "ART CAPEX 压缩条目重复或格式不符" }
                    verifyArtBytes(zip, length, sha, out)
                    found = true
                }
                check(found) { "ART CAPEX 缺少 original_apex" }
            }
        }
        check(target.toFile().setReadOnly()) { "无法保护 ART APEX" }
        complete = true
    } finally {
        if (!complete) Files.deleteIfExists(target)
    }
}
