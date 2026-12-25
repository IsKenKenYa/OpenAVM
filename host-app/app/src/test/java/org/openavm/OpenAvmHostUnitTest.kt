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
import org.openavm.nativebridge.ImageInspectModel
import org.openavm.nativebridge.NativeEnvelopeParser
import org.openavm.storage.ImageSlot
import org.openavm.storage.RomImportValidator

class OpenAvmHostUnitTest {
    @Test
    fun oneTimeAdbGrantCommandContainsBothRequiredPermissions() {
        val cmd = AvfGrantCommands.buildOneTimeAdbGrantCommand("org.openavm")
        assertTrue(cmd.contains("adb shell pm grant org.openavm $PERM_MANAGE_VM"))
        assertTrue(cmd.contains("adb shell pm grant org.openavm $PERM_USE_CUSTOM_VM"))
        assertEquals(2, AvfGrantCommands.buildShizukuShellCommands("org.openavm").size)
    }

    @Test
    fun aospStopReasonConstantsMatchAndroid16And17Runtime() {
        assertEquals(-1, VirtualMachineCallback.STOP_REASON_VIRTUALIZATION_SERVICE_DIED)
        assertEquals(3, VirtualMachineCallback.STOP_REASON_SHUTDOWN)
        assertEquals(5, VirtualMachineCallback.STOP_REASON_REBOOT)
    }

    @Test
    fun nativeEnvelopeParserDecodesQuirkMemoryAndErrors() {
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

        val memJson = """
            {"ok":"true","data":{"level":"critical","decay_mib_per_sec":-320.5,"target_min_oom_adj":500}}
        """.trimIndent()
        val mem = NativeEnvelopeParser.parseMemoryDecision(memJson).getOrThrow()
        assertEquals("critical", mem.level)
        assertEquals(500, mem.targetMinOomAdj)

        val errJson = """{"ok":"false","error":"invalid json"}"""
        assertTrue(NativeEnvelopeParser.parseQuirkDecision(errJson).isFailure)
    }

    @Test
    fun romImportValidatorAcceptsValidGsiAndRejectsUnexpandedSparseOrCorruptVendor() {
        val validExt4 = ImageInspectModel("ext4", 2_000_000_000L, null, null, emptyList())
        val validErofs = ImageInspectModel("erofs", 120_000_000L, 16384, true, emptyList())
        val unexpandedSparse = ImageInspectModel("android_sparse", 800_000_000L, null, null, emptyList())
        val unknownImg = ImageInspectModel("unknown", 4096L, null, null, emptyList())

        assertTrue(RomImportValidator.validateFinalImageForSlot(ImageSlot.SYSTEM_GSI, validExt4).isSuccess)
        assertTrue(RomImportValidator.validateFinalImageForSlot(ImageSlot.SYSTEM_GSI, validErofs).isSuccess)
        assertTrue(RomImportValidator.validateFinalImageForSlot(ImageSlot.SYSTEM_GSI, unexpandedSparse).isFailure)
        assertTrue(RomImportValidator.validateFinalImageForSlot(ImageSlot.VENDOR_EROFS, validErofs).isSuccess)
        assertTrue(RomImportValidator.validateFinalImageForSlot(ImageSlot.VENDOR_EROFS, unknownImg).isFailure)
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
        assertEquals(99L, sm.sessionId)
        assertFalse(sm.isAttachedToWindow)
        assertTrue(sm.onHostSurfaceAttached(2400, 1080))
        assertEquals(2, sm.rebindCount)

        assertTrue(sm.shouldEmitResize(2200, 2480, nowMs = 1000L))
        assertFalse(sm.shouldEmitResize(2201, 2480, nowMs = 1040L))
        assertTrue(sm.shouldEmitResize(2204, 2480, nowMs = 1100L))
    }
}
