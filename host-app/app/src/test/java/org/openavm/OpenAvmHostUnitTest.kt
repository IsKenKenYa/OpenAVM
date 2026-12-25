package org.openavm

import android.system.virtualmachine.VirtualMachineCallback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openavm.avf.AvfGrantCommands
import org.openavm.avf.AvfRebootRecoveryPolicy
import org.openavm.avf.PERM_MANAGE_VM
import org.openavm.avf.PERM_USE_CUSTOM_VM
import org.openavm.display.SurfaceRebindStateMachine
import org.openavm.nativebridge.NativeEnvelopeParser

class OpenAvmHostUnitTest {
    @Test
    fun oneTimeAdbGrantCommandContainsBothRequiredPermissions() {
        val cmd = AvfGrantCommands.buildOneTimeAdbGrantCommand("org.openavm")
        assertTrue(cmd.contains("adb shell pm grant org.openavm $PERM_MANAGE_VM"))
        assertTrue(cmd.contains("adb shell pm grant org.openavm $PERM_USE_CUSTOM_VM"))
        assertEquals(2, AvfGrantCommands.buildShizukuShellCommands("org.openavm").size)
    }

    @Test
    fun nativeEnvelopeParserDecodesQuirkSuccessAndPropagatesErrors() {
        val okJson = """
            {
              "ok": "true",
              "data": {
                "backend": "avf_hardware",
                "soc_family": "tensor_g5",
                "hypervisor": "pkvm",
                "cpu_topology": "match_host",
                "kernel_profile": "gki6_12_standard",
                "forbid_internal_cpu_options_reflection": true,
                "recommended_guest_ram_mib": 4096,
                "diagnostics": ["Android 17+ 已禁用内部 CpuOptions 反射"]
              }
            }
        """.trimIndent()
        val parsed = NativeEnvelopeParser.parseQuirkDecision(okJson).getOrThrow()
        assertEquals("avf_hardware", parsed.backend)
        assertEquals("match_host", parsed.cpuTopology)
        assertTrue(parsed.forbidInternalCpuOptionsReflection)
        assertEquals(4096L, parsed.recommendedGuestRamMib)
        assertEquals(1, parsed.diagnostics.size)

        val errJson = """{"ok":"false","error":"invalid json"}"""
        assertTrue(NativeEnvelopeParser.parseQuirkDecision(errJson).isFailure)
    }

    @Test
    fun rebootRecoveryDowngradesMultiCoreEarlyCrashOnly() {
        assertTrue(
            AvfRebootRecoveryPolicy.shouldRetrySingleCpu(
                stopReason = VirtualMachineCallback.STOP_REASON_REBOOT,
                payloadEverStarted = false,
                currentTopology = "match_host",
            ),
        )
        assertFalse(
            AvfRebootRecoveryPolicy.shouldRetrySingleCpu(
                stopReason = VirtualMachineCallback.STOP_REASON_REBOOT,
                payloadEverStarted = true,
                currentTopology = "match_host",
            ),
        )
        assertFalse(
            AvfRebootRecoveryPolicy.shouldRetrySingleCpu(
                stopReason = VirtualMachineCallback.STOP_REASON_REBOOT,
                payloadEverStarted = false,
                currentTopology = "one_cpu",
            ),
        )
    }

    @Test
    fun surfaceRebindPreservesSessionAcrossDetachAndDebouncesResize() {
        val sm = SurfaceRebindStateMachine()
        sm.startSession(99L)
        assertTrue(sm.onHostSurfaceAttached(1080, 2400))
        sm.onHostSurfaceDetached()
        // 分离窗口后 VM 会话 ID 不重置，再次挂载时无缝热重绑
        assertEquals(99L, sm.sessionId)
        assertFalse(sm.isAttachedToWindow)
        assertTrue(sm.onHostSurfaceAttached(2400, 1080))
        assertEquals(2, sm.rebindCount)

        assertTrue(sm.shouldEmitResize(2200, 2480, nowMs = 1000L))
        // 80 ms 防抖窗口内忽略抖动事件
        assertFalse(sm.shouldEmitResize(2201, 2480, nowMs = 1040L))
        assertTrue(sm.shouldEmitResize(2204, 2480, nowMs = 1100L))
    }
}
