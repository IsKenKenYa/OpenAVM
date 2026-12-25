package org.openavm.nativebridge

import org.json.JSONObject

/**
 * 与 Rust `crates/openavm-jni`（libopenavm_jni.so，16 KiB 页边界）对接的原生桥接入口。
 * 所有业务逻辑均在 Rust 核心内执行，Kotlin 层仅负责结构化数据映射。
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
    external fun nativeResolveQuirksJson(capabilitiesJson: String): String
    external fun nativeBuildAvfLaunchSpecJson(requestJson: String, quirksJson: String): String
    external fun nativeInspectImagePathJson(imagePath: String): String
    external fun nativeResolveGpuPolicyJson(gpuVendor: String): String
    external fun nativeEvaluateMemorySlopeJson(
        prevMeminfo: String,
        prevTsMs: Long,
        currMeminfo: String,
        currTsMs: Long,
    ): String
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

/**
 * 纯 Kotlin 信封解包器（可在 JVM 单元测试中直接校验，不依赖 Android 框架或 Mock）。
 */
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
}
