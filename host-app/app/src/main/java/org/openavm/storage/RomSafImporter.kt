package org.openavm.storage

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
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
 * 仅经系统 SAF（ACTION_OPEN_DOCUMENT）导入用户镜像，流式拷贝至应用私有目录并调用 Rust
 * `openavm-storage` 做内存安全头部与校验检验，消除无权限导出 VIEW Intent 攻击面。
 */
object RomSafImporter {
    suspend fun importFromUri(
        context: Context,
        slot: ImageSlot,
        sourceUri: Uri,
    ): Result<ImportedImageResult> = withContext(Dispatchers.IO) {
        runCatching {
            val imagesDir = File(context.filesDir, "images").apply { mkdirs() }
            val tempFile = File(imagesDir, "${slot.fileName}.importing")
            val targetFile = File(imagesDir, slot.fileName)

            val input = context.contentResolver.openInputStream(sourceUri)
                ?: error("无法读取所选文件，请确认文件权限有效")

            input.use { src ->
                FileOutputStream(tempFile).use { dst ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        val read = src.read(buffer)
                        if (read <= 0) break
                        dst.write(buffer, 0, read)
                    }
                    dst.fd.sync()
                }
            }

            if (targetFile.exists()) {
                targetFile.delete()
            }
            check(tempFile.renameTo(targetFile)) { "原子替换镜像文件失败: ${targetFile.absolutePath}" }

            OpenAvmNativeBridge.ensureLoaded().getOrThrow()
            val rawEnvelope = OpenAvmNativeBridge.nativeInspectImagePathJson(targetFile.absolutePath)
            val report = NativeEnvelopeParser.parseImageInspect(rawEnvelope).getOrThrow()

            ImportedImageResult(
                slot = slot,
                localPath = targetFile.absolutePath,
                report = report,
            )
        }
    }
}
