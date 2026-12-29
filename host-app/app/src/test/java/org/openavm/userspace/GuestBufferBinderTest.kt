package org.openavm.userspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestBufferBinderTest {
    @get:Rule val temp = TemporaryFolder()

    private val success = GuestOutput(
        0, "PASS Guest AppOS graphics probe: broker=41 manager=42 client=43 fd=1 shared_pixels=16\n", false,
        stderr = "untrusted path data",
    )
    private val log get() = temp.root.resolve("guest-BUFFER_BINDER.log")

    @Test
    fun logsOnlyAnExactReceiptAndFixedMetadata() {
        assertTrue(recordBufferBinder(log, "test", success))
        assertEquals("run=test valid=true stage=ok exit=0 timeout=false\n" + success.output, log.readText())
        val privateText = "private trace"
        assertFalse(recordBufferBinder(log, "test", success.copy(output = privateText)))
        assertEquals("run=test valid=false stage=receipt exit=0 timeout=false\n", log.readText())
    }

    @Test
    fun requiresThreeDistinctPositivePidsOneFdAndAllPixels() {
        val line = success.output
        for (bad in listOf(
            line.replace("42", "41"), line.replace("43", "42"), line.replace("41", "43"),
            line.replace("41", "0"), line.replace("41", "01"), line.replace("41", "-1"),
            line.replace("41", "2147483648"), line.replace("fd=1", "fd=2"),
            line.replace("shared_pixels=16", "shared_pixels=15"), line.replace("graphics", "Binder"),
            "", line.repeat(2), line.dropLast(1), line + "\n", line.replace("\n", "\r\n"), " $line",
        )) {
            assertFalse(bad, recordBufferBinder(log, "test", success.copy(output = bad)))
            assertFalse(log.readText().contains("PASS"))
        }
    }

    @Test
    fun refusesTimeoutFailureAndIncompleteOutputEvenWithAValidReceipt() {
        for ((failed, stage) in listOf(
            success.copy(timedOut = true) to "timeout",
            success.copy(exitCode = 1) to "exit",
            success.copy(graphicsStopped = true) to "stopped",
            success.copy(stderr = "private trace\n$TRUNCATED_EVIDENCE\n") to "truncated",
        )) {
            assertFalse(recordBufferBinder(log, "test", failed))
            val text = log.readText()
            assertTrue("valid=false stage=$stage " in text)
            assertFalse("PASS" in text || "private" in text || "untrusted" in text)
        }
    }

    @Test
    fun checksTheExistingPeerAndEmptyBinderAndRequiresPriorProbeCleanup() {
        val root = temp.root.canonicalFile
        val peer = root.resolve("openavm-binder-peer")
        val expected = byteArrayOf(1, 2, 3)
        val binder = root.resolve("dev/binder")
        assertFalse(bufferBinderInputs(root, expected))
        assertTrue(root.resolve("dev").mkdir())
        assertTrue(binder.createNewFile())
        assertFalse(bufferBinderInputs(root, expected))
        peer.writeBytes(expected)
        assertTrue(bufferBinderInputs(root, expected))
        assertFalse(bufferBinderInputs(root, byteArrayOf()))
        assertFalse(bufferBinderInputs(root, byteArrayOf(1, 2)))
        assertFalse(bufferBinderInputs(root, byteArrayOf(1, 3, 2)))
        withGrallocCard(root) { assertFalse(bufferBinderInputs(root, expected)) }
        assertTrue(bufferBinderInputs(root, expected))
        binder.writeText("occupied")
        assertFalse(bufferBinderInputs(root, expected))
        assertEquals("occupied", binder.readText())
    }
}
