// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.storage

import android.content.Context
import android.net.Uri
import android.os.RecoverySystem
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import org.apache.commons.io.input.BoundedInputStream

private const val OTA_MAGIC = 0x43724155
private const val HEADER = 24
private const val MAX_MANIFEST = 16 * 1024 * 1024
private const val MAX_PACKAGE = 128L * 1024 * 1024 * 1024

internal enum class RomPackageType { FULL_CANDIDATE, INCREMENTAL, PARTIAL, MISSING_SYSTEM, EMPTY_SYSTEM }

internal data class RomPackageReport(
    val manifest: OtaManifest,
    val device: String?,
    val build: String?,
    val incremental: Boolean,
    val checkedMetadata: Boolean,
    val metadataSha256: String,
    val declaredPayloadHash: String?,
    val payloadSha256: String? = null,
    val checkedPayloadHash: Boolean = false,
    val declaredSdk: Int? = null,
    private val auditBlocked: Boolean = false,
    val embeddedCertificateSha256: String? = null,
    val hasEmbeddedCertificate: Boolean = false,
    val signatureChecked: Boolean = false,
) {
    val type = when {
        incremental -> RomPackageType.INCREMENTAL
        manifest.partialUpdate -> RomPackageType.PARTIAL
        "system" !in manifest.partitions -> RomPackageType.MISSING_SYSTEM
        !manifest.hasSystemPayload -> RomPackageType.EMPTY_SYSTEM
        else -> RomPackageType.FULL_CANDIDATE
    }
    val fullSystemCandidate get() = type == RomPackageType.FULL_CANDIDATE

    // An audit is disposable. Never use this predicate to publish a prepared ROM or allow boot.
    val canAuditIndependently get() = !auditBlocked && (fullSystemCandidate || manifest.independentPartial)
}

private fun Map<String, String>.blocksIndependentAudit() = any { (key, value) ->
    when (key.trim().lowercase().replace('_', '-')) {
        "pre-build", "pre-build-incremental" -> value.isNotBlank()
        "wipe", "ota-wipe", "powerwash", "downgrade", "ota-downgrade", "spl-downgrade",
        "ota-spl-downgrade", "rollback", "is-rollback", "ota-rollback" ->
            value.trim().lowercase() !in listOf("0", "no", "false")
        else -> false
    }
}

// Open the exact document selected by the user. No persistent grant, image slot
// or filesystem path supplied by a document provider is used.
internal suspend fun inspectRomDocument(
    context: Context, uri: Uri, progress: ((OtaProgress) -> Unit)? = null,
): RomPackageReport = withRomDocument(context, uri) { file ->
    if (progress == null) return@withRomDocument inspectRomPackage(file)
    readRomPackage(file, { progress(OtaProgress.Payload(it)) }, verifyZip = { certificate ->
        verifyOtaZip(context.cacheDir, certificate) { certs ->
            RecoverySystem.verifyPackage(file, { progress(OtaProgress.Signature(it)) }, certs)
        }
    })
}

internal class OtaSignatureFailure(cause: Exception) : Exception(cause)

// A package may carry its own public certificate. Check consistency only.
// Never use the host's OTA trust store or grant this certificate installation rights.
internal fun verifyOtaZip(cache: File, certificate: ByteArray, verify: (File) -> Unit): String {
    val der = CertificateFactory.getInstance("X.509").generateCertificate(certificate.inputStream()).encoded
    val list = File.createTempFile("openavm-otacert-", ".zip", cache)
    try {
        ZipOutputStream(list.outputStream()).use {
            it.putNextEntry(ZipEntry("embedded.x509"))
            it.write(der)
        }
        verify(list)
        return MessageDigest.getInstance("SHA-256").digest(der).toHexString()
    } finally {
        Files.deleteIfExists(list.toPath())
    }
}

internal suspend fun <T> withRomDocument(context: Context, uri: Uri, read: (File) -> T): T =
    runRomIo {
        require(uri.scheme == "content") { "请从系统文件选择器打开卡刷包" }
        val fd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalArgumentException("无法打开卡刷包")
        fd.use {
            require(it.statSize > 0) { "请先将卡刷包保存到本机存储" }
            read(File("/proc/self/fd/${it.fd}"))
        }
    }

// A cancelled read can surface as InterruptedIOException, a closed channel
// or a decoder error, not just the InterruptedException runInterruptible maps.
internal suspend fun <T> runRomIo(block: () -> T): T =
    try {
        runInterruptible(Dispatchers.IO, block)
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        throw failure
    }

internal fun inspectRomPackage(file: File, verifyPayload: ((Int) -> Unit)? = null): RomPackageReport =
    readRomPackage(file, verifyPayload)

// Extraction consumes the same verified stream as the inventory. A consumer
// writes to staging only, until the trailing CRC and payload hash also pass.
internal fun readRomPackage(
    file: File, verifyPayload: ((Int) -> Unit)?,
    verifyZip: ((ByteArray) -> String)? = null,
    consume: ((RomPackageReport, InputStream) -> Unit)? = null,
): RomPackageReport {
    require(verifyPayload != null || (consume == null && verifyZip == null))
    val size = file.length()
    require(size in HEADER.toLong()..MAX_PACKAGE) { "卡刷包大小异常，检查上限为 128 GiB" }
    file.inputStream().use { stream ->
        if (DataInputStream(stream).readInt() == OTA_MAGIC) {
            stream.channel.position(0)
            return readOta(stream, size, emptyMap(), emptyMap(), verifyPayload, consume)
        }
    }
    return ZipFile(file).use { zip ->
        require(zip.size() in 1..8192) { "卡刷包条目数量异常" }
        val entries = mutableMapOf<String, ZipEntry>()
        for (entry in zip.entries()) {
            require(entry.name.length <= 512 && entries.put(entry.name, entry) == null) {
                "ZIP 条目名称过长或重复"
            }
        }
        val payload = entries["payload.bin"] ?: throw IllegalArgumentException(when {
            "system.new.dat.br" in entries || "system.new.dat" in entries ->
                "旧式分块卡刷包，暂不支持转换"
            "super.img" in entries || "images/super.img" in entries ->
                "这是 super 镜像包，不能直接当作系统 GSI"
            else -> "缺少根目录下的 payload.bin，暂不支持此压缩包"
        })
        require(payload.method == ZipEntry.STORED && payload.size == payload.compressedSize &&
            payload.size in HEADER.toLong()..size) { "payload.bin 长度异常或采用了不支持的压缩方式" }
        val props = zip.properties(entries["payload_properties.txt"])
        val ota = zip.properties(entries["META-INF/com/android/metadata"])
        val result = zip.getInputStream(payload).use {
            readOta(it, payload.size, props, ota, verifyPayload, consume, payload.crc)
        }
        val certificate = entries["META-INF/com/android/otacert"]
        val withCertificate = if (certificate != null) result.copy(hasEmbeddedCertificate = true) else result
        if (verifyZip == null || certificate == null) return@use withCertificate
        checkRomCancellation()
        try {
            withCertificate.copy(
                embeddedCertificateSha256 = verifyZip(zip.smallEntry(certificate)),
                signatureChecked = true,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw OtaSignatureFailure(failure)
        }
    }
}

private fun ZipFile.smallEntry(entry: ZipEntry): ByteArray {
    require(entry.size in 1..65536 && entry.compressedSize in 1..131072) { "OTA 属性文件大小异常" }
    val bytes = getInputStream(entry).use { it.readNBytes(entry.size.toInt() + 1) }
    require(bytes.size.toLong() == entry.size && CRC32().apply { update(bytes) }.value == entry.crc) {
        "OTA 属性文件不完整"
    }
    return bytes
}

private fun ZipFile.properties(entry: ZipEntry?): Map<String, String> {
    if (entry == null) return emptyMap()
    val bytes = smallEntry(entry)
    val fields = mutableMapOf<String, String>()
    for (line in bytes.toString(Charsets.UTF_8).lineSequence()) {
        if (line.isBlank() || line.startsWith('#')) continue
        val key = line.substringBefore('=')
        require('=' in line && key.isNotEmpty() && fields.put(key, line.substringAfter('=')) == null) {
            "OTA 属性重复或格式异常"
        }
    }
    return fields
}

// AOSP update_engine v2. The metadata hash includes the header and manifest,
// excluding the signature that precedes the data section.
private fun readOta(
    input: InputStream, size: Long, properties: Map<String, String>, ota: Map<String, String>,
    verifyPayload: ((Int) -> Unit)?, consume: ((RomPackageReport, InputStream) -> Unit)?, zipCrc: Long? = null,
): RomPackageReport {
    val header = ByteArray(HEADER)
    val crc = CRC32()
    val stream = DataInputStream(if (verifyPayload != null && zipCrc != null) CheckedInputStream(input, crc) else input)
    stream.readFully(header)
    val buffer = ByteBuffer.wrap(header)
    require(buffer.int == OTA_MAGIC && buffer.long == 2L) { "仅支持 Android OTA payload v2" }
    val length = buffer.long
    val signature = buffer.int
    require(length in 1..MAX_MANIFEST.toLong() && signature in 0..1048576 &&
        HEADER + length + signature <= size) { "OTA 清单长度或签名区异常" }
    val bytes = ByteArray(length.toInt())
    stream.readFully(bytes)
    properties["FILE_SIZE"]?.let { require(it.toLongOrNull() == size) { "payload 文件大小不符" } }
    properties["METADATA_SIZE"]?.let {
        require(it.toLongOrNull() == HEADER + length) { "OTA 清单大小不符" }
    }
    val actual = MessageDigest.getInstance("SHA-256").apply { update(header) }.digest(bytes)
    properties["METADATA_HASH"]?.let { encoded ->
        require(Base64.getEncoder().encodeToString(actual) == encoded) { "OTA 清单摘要不符" }
    }
    val manifest = inspectOtaManifest(bytes, size - HEADER - length - signature, capturePlan = consume != null)
    fun label(key: String) = ota[key]?.takeIf { it.matches(Regex("[A-Za-z0-9_.,|+/()-]{1,128}")) }
    val report = RomPackageReport(
        manifest, label("pre-device"), label("post-build-incremental"),
        incremental = manifest.hasSource || !ota["pre-build"].isNullOrBlank() ||
            !ota["pre-build-incremental"].isNullOrBlank(),
        checkedMetadata = "METADATA_HASH" in properties,
        metadataSha256 = actual.toHexString(),
        declaredPayloadHash = properties["FILE_HASH"],
        // Optional display hint only. A vendor fingerprint may refer to an older platform.
        declaredSdk = ota["post-sdk-level"]?.let { raw ->
            raw.toIntOrNull()?.takeIf { it > 0 && it.toString() == raw }
        },
        auditBlocked = ota.blocksIndependentAudit() || properties.blocksIndependentAudit(),
    )
    if (verifyPayload == null) return report

    // Continue on the same stream so the selected document cannot be swapped
    // between the quick check and the full pass. Include both signature regions.
    val sha = MessageDigest.getInstance("SHA-256")
    sha.update(header)
    sha.update(bytes)
    var read = HEADER + length
    if (consume != null) {
        val body = BoundedInputStream.builder().setInputStream(DigestInputStream(stream, sha))
            .setMaxCount(size - read).setPropagateClose(false).get()
        require(body.readNBytes(signature).size == signature) { "OTA 清单签名被截断" }
        consume(report, body)
        read += body.count
    }
    var percent = -1
    val chunk = ByteArray(256 * 1024)
    while (read < size) {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        val next = (100 * read / size).toInt()
        if (percent != next) {
            percent = next
            verifyPayload(next)
        }
        val n = stream.read(chunk, 0, minOf(chunk.size.toLong(), size - read).toInt())
        require(n > 0) { "payload 数据被截断" }
        sha.update(chunk, 0, n)
        read += n
    }
    require(stream.read() == -1 && (zipCrc == null || crc.value == zipCrc)) { "payload 长度或 ZIP 校验值不符" }
    val digest = sha.digest()
    properties["FILE_HASH"]?.let { declared ->
        require(Base64.getEncoder().encodeToString(digest) == declared) { "payload 全文摘要不符" }
    }
    verifyPayload(100)
    return report.copy(payloadSha256 = digest.toHexString(), checkedPayloadHash = "FILE_HASH" in properties)
}
