package org.openavm.nativebridge

import android.hardware.HardwareBuffer
import org.json.JSONObject

/**
 * 与 Rust `crates/openavm-jni`（libopenavm_jni.so，16 KiB 页边界）对接的原生桥接入口。
 */
object OpenAvmNativeBridge {
    @Volatile
    private var loaded: Boolean = false

    fun ensureLoaded(): Result<Unit> {
        if (loaded) return Result.success(Unit)
        return runCatching {
            System.loadLibrary("openavm_jni")
            loaded = true
        }
    }

    external fun nativeCoreVersion(): String

    /** 在 IO 线程同步发送句柄。调用方保持缓冲区和 Unix 套接字打开，成功返回 0。 */
    external fun nativeSendHardwareBuffer(buffer: HardwareBuffer, socket: Int): Int

    external fun nativeResolveQuirksJson(capabilitiesJson: String): String
    external fun nativeBuildAvfLaunchSpecJson(requestJson: String, quirksJson: String): String
    external fun nativeInspectImagePathJson(imagePath: String): String
    external fun nativeInspectGsiFdJson(fd: Int): String
    external fun nativePrepareGuestJson(imagePath: String, root: String, apexDiagnostics: Boolean): String
    external fun nativeStageArtJson(root: String): String
    external fun nativeExpandSparseImageJson(srcPath: String, dstPath: String): String
    external fun nativeResolveGpuPolicyJson(gpuVendor: String): String
    external fun nativeEvaluateMemorySlopeJson(
        prevMeminfo: String,
        prevTsMs: Long,
        currMeminfo: String,
        currTsMs: Long,
    ): String
    external fun nativeEncodeVsockFrame(channelId: Int, flags: Int, seq: Int, payload: ByteArray): ByteArray?
    external fun nativeEncodeLmkTrimFrame(seq: Int, minOomAdj: Int): ByteArray?
}

data class QuirkDecisionModel(
    val backend: String,
    val socFamily: String,
    val hypervisor: String,
    val cpuTopology: String,
    val kernelProfile: String,
    val forbidInternalCpuOptionsReflection: Boolean,
    val recommendedGuestRamMib: Long,
    val diagnostics: List<String>,
    val rawDataJson: String,
)

data class ImageInspectModel(
    val format: String,
    val fileSizeBytes: Long,
    val erofsBlockSize: Int?,
    val is16kReady: Boolean?,
    val partitionNames: List<String>,
)

data class MemoryPressureModel(
    val level: String,
    val decayMibPerSec: Double,
    val targetMinOomAdj: Int?,
)

object NativeEnvelopeParser {
    fun parseQuirkDecision(envelopeJson: String): Result<QuirkDecisionModel> = runCatching {
        val root = JSONObject(envelopeJson)
        if (root.optString("ok") != "true") {
            error(root.optString("error", "未知原生错误"))
        }
        val data = root.getJSONObject("data")
        val diagArr = data.optJSONArray("diagnostics")
        val diagnostics = buildList {
            if (diagArr != null) {
                for (i in 0 until diagArr.length()) {
                    add(diagArr.getString(i))
                }
            }
        }
        QuirkDecisionModel(
            backend = data.getString("backend"),
            socFamily = data.getString("soc_family"),
            hypervisor = data.getString("hypervisor"),
            cpuTopology = data.getString("cpu_topology"),
            kernelProfile = data.getString("kernel_profile"),
            forbidInternalCpuOptionsReflection = data.getBoolean("forbid_internal_cpu_options_reflection"),
            recommendedGuestRamMib = data.getLong("recommended_guest_ram_mib"),
            diagnostics = diagnostics,
            rawDataJson = data.toString(),
        )
    }

    fun parseImageInspect(envelopeJson: String): Result<ImageInspectModel> = runCatching {
        val root = JSONObject(envelopeJson)
        if (root.optString("ok") != "true") {
            error(root.optString("error", "镜像检验失败"))
        }
        val data = root.getJSONObject("data")
        val erofs = data.optJSONObject("erofs")
        val superParts = data.optJSONArray("super_partitions")
        val names = buildList {
            if (superParts != null) {
                for (i in 0 until superParts.length()) {
                    add(superParts.getJSONObject(i).getString("name"))
                }
            }
        }
        ImageInspectModel(
            format = data.getString("format"),
            fileSizeBytes = data.getLong("file_size_bytes"),
            erofsBlockSize = erofs?.optInt("block_size"),
            is16kReady = erofs?.optBoolean("is_16k_aligned_ready"),
            partitionNames = names,
        )
    }

    fun parseMemoryDecision(envelopeJson: String): Result<MemoryPressureModel> = runCatching {
        val root = JSONObject(envelopeJson)
        if (root.optString("ok") != "true") {
            error(root.optString("error", "内存斜率评估失败"))
        }
        val data = root.getJSONObject("data")
        val adj = if (data.isNull("target_min_oom_adj")) null else data.getInt("target_min_oom_adj")
        MemoryPressureModel(
            level = data.getString("level"),
            decayMibPerSec = data.getDouble("decay_mib_per_sec"),
            targetMinOomAdj = adj,
        )
    }

    fun parseExpandedSparseSize(envelopeJson: String): Result<Long> = runCatching {
        val root = JSONObject(envelopeJson)
        if (root.optString("ok") != "true") {
            error(root.optString("error", "Sparse 镜像展开失败"))
        }
        root.getJSONObject("data").getLong("expanded_size_bytes")
    }
}
