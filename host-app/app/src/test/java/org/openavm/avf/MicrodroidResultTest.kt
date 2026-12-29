package org.openavm.avf

import android.system.virtualmachine.VirtualMachineCallback.STOP_REASON_CRASH
import android.system.virtualmachine.VirtualMachineCallback.STOP_REASON_SHUTDOWN
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicrodroidResultTest {
    private val success = MicrodroidResult(
        started = true,
        exitCode = 42,
        error = null,
        stopReason = STOP_REASON_SHUTDOWN,
        replies = 2,
    )

    @Test
    fun expectedPayloadReturnAndNormalShutdownPass() {
        assertTrue(success.passed)
        val message = success.describe()
        assertTrue(message.contains("Microdroid 验证通过"))
        assertTrue(message.contains("返回码 42"))
        assertTrue(message.contains("停止原因 $STOP_REASON_SHUTDOWN"))
    }

    @Test
    fun missingStartOrFinishCallbackFails() {
        val noStart = success.copy(started = false)
        assertFalse(noStart.passed)
        assertTrue(noStart.describe().contains("未收到负载启动回调"))
        val noFinish = success.copy(exitCode = null)
        assertFalse(noFinish.passed)
        assertTrue(noFinish.describe().contains("返回码 未收到"))
    }

    @Test
    fun incompleteRoundTripsFailEvenWithExpectedReturn() {
        assertFalse(success.copy(replies = 0).passed)
        assertFalse(success.copy(replies = 1).passed)
        assertTrue(success.copy(replies = 3).passed)
    }

    @Test
    fun genericExitZeroDoesNotProveTheExpectedPayloadRan() {
        val result = success.copy(exitCode = 0)
        assertFalse(result.passed)
        assertTrue(result.describe().contains("返回码 0"))
    }

    @Test
    fun errorCallbackOverridesExpectedReturnEvenWithoutAMessage() {
        val result = success.copy(error = "AVF error 12")
        assertFalse(result.passed)
        assertTrue(result.describe().contains("AVF error 12"))
        assertFalse(success.copy(error = "").passed)
    }

    @Test
    fun abnormalOrUnknownStopReasonFailsAndPreservesTheActualCode() {
        for (reason in listOf(STOP_REASON_CRASH, 999)) {
            val result = success.copy(stopReason = reason)
            assertFalse(result.passed)
            assertTrue(result.describe().contains("停止原因 $reason"))
        }
    }
}
