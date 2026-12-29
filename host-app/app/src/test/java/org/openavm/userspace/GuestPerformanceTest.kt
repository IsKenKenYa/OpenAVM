package org.openavm.userspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestPerformanceTest {
    private val native = GuestOutput(0, "OPENAVM_PERF_V1 checksum=2446537997223 ns=1000,30,60,70,90\n", false)
    private val guest = GuestOutput(
        0, "OPENAVM_PERF_V1 checksum=2446537997223 ns=80,110,90,123,100\n", false,
        "linker warning\nOPENAVM_JIT active=1 blocks=542\n",
    )

    @Test
    fun requiresLossStrictlyBelowThirtyPercent() {
        val result = requireNotNull(compareTimings(native, guest))
        assertEquals(ProbeTimes(70, 100, 542), result)
        assertEquals(30.0, result.lossPercent, 1e-8)
        assertFalse(result.meetsTarget)
        assertTrue(result.copy(guestNs = 99).meetsTarget)
        assertFalse(result.copy(guestNs = 101).meetsTarget)
    }

    @Test
    fun rejectsFallbackOrMissingJitEvidence() {
        for (stderr in listOf("", "OPENAVM_JIT active=0 blocks=0", "OPENAVM_JIT active=1 blocks=0",
            guest.stderr.repeat(2), "OPENAVM_JIT active=1 blocks=4294967296")) {
            assertNull(compareTimings(native, guest.copy(stderr = stderr)))
        }
    }

    @Test
    fun refusesCorruptedMismatchingAndPartialSamples() {
        for (output in listOf(
            native.output.replace("2446537997223", "1"), native.output.replace(",90", ""),
            native.output.replace(",70", ",0"), native.output.replace(",70", ",-70"),
            native.output.replace("1000", "999999999999999999999"), native.output.repeat(2),
        )) {
            assertNull(compareTimings(native.copy(output = output), guest))
            assertNull(compareTimings(native, guest.copy(output = output)))
        }
        assertNull(compareTimings(native, guest.copy(exitCode = 1)))
        assertNull(compareTimings(native.copy(timedOut = true), guest))
    }
}
