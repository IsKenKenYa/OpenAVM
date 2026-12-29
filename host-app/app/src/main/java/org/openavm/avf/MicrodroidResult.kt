package org.openavm.avf

import android.system.virtualmachine.VirtualMachineCallback.STOP_REASON_SHUTDOWN

// AVmPayload_main 返回的约定值，用来区分实际执行负载和仅启动 VM。
private const val EXPECTED_EXIT_CODE = 42

internal data class MicrodroidResult(
    val started: Boolean,
    val exitCode: Int?,
    val error: String?,
    val stopReason: Int,
    val replies: Int,
) {
    private val failure: String?
        get() = when {
            error != null -> error.ifBlank { "AVF 返回错误但未提供详情" }
            !started -> "未收到负载启动回调"
            exitCode == null -> "未收到负载结束回调"
            exitCode != EXPECTED_EXIT_CODE -> "负载应返回 $EXPECTED_EXIT_CODE"
            replies < 2 -> "未确认两次 Vsock 往返"
            stopReason != STOP_REASON_SHUTDOWN -> "虚拟机未正常关机"
            else -> null
        }

    val passed: Boolean get() = failure == null

    fun describe(): String {
        val status = failure?.let { "验证失败，$it" } ?: "验证通过"
        return "Microdroid $status（Vsock 往返 $replies 次，返回码 ${exitCode ?: "未收到"}，停止原因 $stopReason）"
    }
}
