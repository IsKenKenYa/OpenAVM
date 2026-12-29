package org.openavm.userspace

import android.content.Context
import android.content.pm.ApplicationInfo
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 两端执行同一份 APK 签名覆盖的 ARM64 测试程序。只比较固定工作量的吞吐量。
internal data class ProbeTimes(val nativeNs: Long, val guestNs: Long, val jitBlocks: Int) {
    val throughputRatio get() = nativeNs.toDouble() / guestNs
    val lossPercent get() = (1.0 - throughputRatio) * 100
    val meetsTarget get() = throughputRatio > 0.70

    fun describe() = String.format(
        Locale.ROOT, "整数滤波中位耗时 · 原生 %.2f ms，Guest %.2f ms\nJIT 吞吐为原生的 %.2f%%（目标 >70%%）",
        nativeNs / 1e6, guestNs / 1e6, throughputRatio * 100,
    )
}

private val timing = Regex("""OPENAVM_PERF_V1 checksum=2446537997223 ns=([1-9]\d*(?:,[1-9]\d*){4})""")
private val jit = Regex("""(?m)^OPENAVM_JIT active=1 blocks=([1-9]\d*)$""")

internal fun compareTimings(native: GuestOutput, guest: GuestOutput): ProbeTimes? {
    fun median(output: GuestOutput): Long? {
        if (output.exitCode != 0 || output.timedOut) return null
        val csv = timing.matchEntire(output.output.removeSuffix("\n"))?.groupValues?.get(1) ?: return null
        val samples = csv.split(',').map { it.toLongOrNull() ?: return null }
        return samples.sorted()[2]
    }
    val blocks = jit.findAll(guest.stderr).singleOrNull()?.groupValues?.get(1)?.toIntOrNull() ?: return null
    return ProbeTimes(median(native) ?: return null, median(guest) ?: return null, blocks)
}

internal suspend fun measureGuest(context: Context, root: File, runId: String): ProbeTimes? =
    withContext(Dispatchers.IO) {
        check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val directory = validateGuestRoot(context.noBackupFilesDir, root)
        val cache = File(context.cacheDir, "guest-PERF.log")
        if (!copyProbe(context, directory, "openavm-perf-probe")) {
            cache.writeText("run=$runId missing debug asset\n")
            return@withContext null
        }
        val prefix = context.applicationInfo.runnerPrefix()
        suspend fun execute(library: String, vararg args: String): GuestOutput {
            val command = ProcessBuilder("/system/bin/linker64", prefix + library, *args).directory(directory)
            command.environment().clear()
            command.environment()["TMPDIR"] = directory.path
            return collectGuestOutput(command.start(), 20_000L)
        }
        val native = execute("libopenavm_perf_probe.so")
        val guest = execute(
            "libopenavm_runner.so", "--no-dev", "--no-proc", "--jit", "-E",
            "LD_LIBRARY_PATH=/system/lib64", directory.path, "/openavm-perf-probe",
        )
        val result = compareTimings(native, guest)
        cache.writeText(buildString {
            appendLine("run=$runId valid=${result != null}")
            for ((name, output) in listOf("native" to native, "guest" to guest)) {
                appendLine("$name exit=${output.exitCode} timeout=${output.timedOut}")
                appendLine(output.output.trimEnd())
                appendLine(output.stderr.trimEnd())
            }
            if (result != null) {
                appendLine("ratio=${result.throughputRatio} lossPercent=${result.lossPercent} meetsTarget=${result.meetsTarget}")
            }
        })
        result
    }
