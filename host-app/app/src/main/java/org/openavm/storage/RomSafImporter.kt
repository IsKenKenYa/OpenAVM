package org.openavm.storage

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.openavm.nativebridge.ImageInspectModel
import org.openavm.nativebridge.NativeEnvelopeParser
import org.openavm.nativebridge.OpenAvmNativeBridge

enum class ImageSlot(val fileName: String, val label: String) {
    KERNEL("kernel-6.12", "LTS 6.6 / 6.12 内核"),
    INITRD("initramfs.img", "定制 initramfs"),
    SYSTEM_GSI("system-gsi.img", "AOSP 15–17 GSI"),
    VENDOR_EROFS("vendor-minimal.erofs", "最小 7-HAL Vendor EROFS"),
}

data class ImportedImageResult(
    val slot: ImageSlot,
    val localPath: String,
    val report: ImageInspectModel,
)

/**
 * 纯规则校验器（可在 JVM 单元测试中直接覆盖），确保不支持或损坏格式在发布前即被拒绝。
 */
object RomImportValidator {
    fun validateFinalImageForSlot(slot: ImageSlot, report: ImageInspectModel): Result<Unit> = runCatching {
        require(report.fileSizeBytes > 0L) { "${slot.label} 为空文件" }
        when (slot) {
            ImageSlot.VENDOR_EROFS -> {
                require(report.format == "erofs") {
                    "虚拟 Vendor 槽位仅接受有效 EROFS 镜像，当前格式为 ${report.format}"
                }
            }
            ImageSlot.SYSTEM_GSI -> {
                require(report.format == "erofs" || report.format == "ext4") {
                    "系统 GSI 展开后必须为可挂载的 erofs 或 ext4 分区镜像，当前格式为 ${report.format}"
                }
            }
            ImageSlot.KERNEL, ImageSlot.INITRD -> {
                // 内核 Image 与 cpio/lz4 initramfs 为原始引导二进制
            }
        }
    }
}

// A ZIP or OTA payload may also contain the two-byte ext4 magic at offset 1080.
// Reject the container before staging, including for the raw kernel/initrd slots.
internal fun readImagePrefix(slot: ImageSlot, input: InputStream): ByteArray {
    val prefix = ByteArray(4)
    var used = 0
    while (used < prefix.size) {
        val count = input.read(prefix, used, prefix.size - used)
        require(count in 1..(prefix.size - used)) { "${slot.label} 为空、文件头不完整或读取异常" }
        used += count
    }
    val container = when (ByteBuffer.wrap(prefix).int) {
        0x504b0304, 0x504b0506, 0x504b0708 -> "ZIP 压缩包"
        0x43724155 -> "Android OTA payload.bin"
        else -> return prefix
    }
    throw IllegalArgumentException("检测到${container}，无法直接导入${slot.label}。请使用「检查 ROM 卡刷包」。")
}

internal suspend fun stageImage(slot: ImageSlot, input: InputStream, destination: File) {
    val job = currentCoroutineContext()
    runInterruptible {
        val prefix = readImagePrefix(slot, input)
        job.ensureActive()
        FileOutputStream(destination).use { dst ->
            dst.write(prefix)
            val buffer = ByteArray(128 * 1024)
            while (true) {
                job.ensureActive()
                val read = input.read(buffer)
                if (read == -1) break
                require(read in 1..buffer.size) { "镜像读取长度异常" }
                dst.write(buffer, 0, read)
            }
            dst.fd.sync()
        }
    }
}

/**
 * 仅经系统 SAF（ACTION_OPEN_DOCUMENT）导入用户镜像：
 * 1. 每槽位独立 Mutex 串行化，配合唯一临时文件名避免并发导入互相截断；
 * 2. 先在暂存文件完成 Rust 内存安全检验与 Sparse 展开，校验全部通过后再原子替换目标文件，
 *    失败时绝不破坏已可用的旧镜像并自动清理残留暂存文件。
 */
object RomSafImporter {
    private val slotLocks = ConcurrentHashMap<ImageSlot, Mutex>()

    suspend fun importFromUri(
        context: Context,
        slot: ImageSlot,
        sourceUri: Uri,
    ): Result<ImportedImageResult> = withContext(Dispatchers.IO) {
        val lock = slotLocks.computeIfAbsent(slot) { Mutex() }
        lock.withLock {
            val imagesDir = File(context.filesDir, "images").apply { mkdirs() }
            val nonce = UUID.randomUUID().toString()
            val stagedFile = File(imagesDir, "${slot.fileName}.$nonce.importing")
            val expandedFile = File(imagesDir, "${slot.fileName}.$nonce.raw")
            val targetFile = File(imagesDir, slot.fileName)

            try {
                runCatching {
                    val input = context.contentResolver.openInputStream(sourceUri)
                        ?: error("无法读取所选文件，请确认文件权限有效")

                    input.use { stageImage(slot, it, stagedFile) }

                    OpenAvmNativeBridge.ensureLoaded().getOrThrow()
                    var candidateFile = stagedFile
                    var report = NativeEnvelopeParser.parseImageInspect(
                        OpenAvmNativeBridge.nativeInspectImagePathJson(candidateFile.absolutePath),
                    ).getOrThrow()

                    // 若导入的 GSI 为 Android Sparse 镜像，自动流式展开为原生块镜像并复检格式
                    if (slot == ImageSlot.SYSTEM_GSI && report.format == "android_sparse") {
                        val expandEnvelope = OpenAvmNativeBridge.nativeExpandSparseImageJson(
                            stagedFile.absolutePath,
                            expandedFile.absolutePath,
                        )
                        val expandedBytes = NativeEnvelopeParser.parseExpandedSparseSize(expandEnvelope).getOrThrow()
                        check(expandedBytes > 0L) { "Sparse 镜像展开后体积为零" }
                        expandedFile.inputStream().use { readImagePrefix(slot, it) }
                        candidateFile = expandedFile
                        report = NativeEnvelopeParser.parseImageInspect(
                            OpenAvmNativeBridge.nativeInspectImagePathJson(candidateFile.absolutePath),
                        ).getOrThrow()
                    }

                    RomImportValidator.validateFinalImageForSlot(slot, report).getOrThrow()
                    currentCoroutineContext().ensureActive()

                    // POSIX rename 原子覆盖 targetFile，无需提前 delete，保证失败时旧镜像完好无损
                    check(candidateFile.renameTo(targetFile)) {
                        "原子发布镜像失败: ${targetFile.absolutePath}"
                    }

                    ImportedImageResult(
                        slot = slot,
                        localPath = targetFile.absolutePath,
                        report = report,
                    )
                }.onFailure { if (it is CancellationException) throw it }
            } finally {
                if (stagedFile.exists()) stagedFile.delete()
                if (expandedFile.exists()) expandedFile.delete()
            }
        }
    }
}
