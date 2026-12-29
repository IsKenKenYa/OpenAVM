package org.openavm.userspace

import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestApexStageTest {
    @Test
    fun graphicsUsesAnExplicitModeAndTheSameRunBoundary() {
        val id = "17ab293f-2dfb-4ac8-8222-a6a8efeda004"
        val root = File("openavm-b-$id")
        val standard = stageApexArguments("base.apk", root, id)
        val graphics = stageApexArguments("base.apk", root, id, includeGraphics = true)
        assertEquals(standard.map { if (it == "--stage-apex") "--stage-apex-graphics" else it }, graphics)
        assertThrows(IllegalArgumentException::class.java) {
            stageApexArguments("base.apk", root, id.dropLast(1) + "5", includeGraphics = true)
        }
    }

    @Test
    fun onlyAcceptsTheCurrentRunAndNoUserControlledPathsInTheCommand() {
        val id = "17ab293f-2dfb-4ac8-8222-a6a8efeda004"
        val root = File("app data/openavm-b-$id")
        val apk = "/app path/base.apk"
        assertEquals(
            listOf("/system/bin/linker64", "$apk!/lib/arm64-v8a/libopenavm_gsi_probe.so", "--stage-apex", id),
            stageApexArguments(apk, root, id),
        )
        for (other in listOf("../../../image", "1-2-3-4-5", id.uppercase(), id.dropLast(1) + "5")) {
            assertThrows(IllegalArgumentException::class.java) { stageApexArguments(apk, root, other) }
        }
    }

    @Test
    fun requiresOneCompleteStoreReceiptAndSuccessfulExit() {
        val line = "OPENAVM_APEX_STAGE_V1 packages=44 added=38"
        val success = GuestOutput(0, "progress\n$line\n", false)
        assertTrue(fullApexStageSucceeded(success))
        assertFalse(fullApexStageSucceeded(success.copy(exitCode = 1)))
        assertFalse(fullApexStageSucceeded(success.copy(timedOut = true)))
        for (bad in listOf("", "$line\n$line", "x$line", "$line extra", line.replace("44", "43"),
            "OPENAVM_STORE_V1 verified=44 cleaned=1", "OPENAVM_INVALID\n$line")) {
            assertFalse(fullApexStageSucceeded(success.copy(output = bad)))
        }
    }

    @Test
    fun readsLongKernelTranscriptAcrossShortReadsAndRejectsOversize() {
        val text = "a".repeat(256 * 1024 - 5) + "end!\n"
        val input = object : ByteArrayInputStream(text.toByteArray()) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 511))
        }
        assertEquals(text, readGuestKernelLog(input))
        assertThrows(IllegalStateException::class.java) { readGuestKernelLog((text + "x").byteInputStream()) }
    }
}
