package org.openavm.userspace

import java.nio.file.FileAlreadyExistsException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestGrallocTest {
    @get:Rule val temp = TemporaryFolder()

    private val libraries = setOf("libminigbm_gralloc.so", "libdrm.so")
    private val success = GuestOutput(0, "OPENAVM_GRALLOC_V1 result=ok\n", false)

    @Test
    fun acceptsOnlyTheExactResultWithItsExitStatus() {
        val ok = guestGrallocReport(success)!!
        assertTrue(ok.passed)
        assertTrue("未验证系统图形服务或显示" in ok.description())
        for (step in listOf("load", "abi", "open", "driver", "backend", "create", "layout", "export",
            "import", "reexport", "map", "mismatch", "cleanup")) {
            val failed = guestGrallocReport(success.copy(output = "OPENAVM_GRALLOC_V1 result=$step\n"))!!
            assertFalse(failed.passed)
            assertFalse("双向像素匹配" in failed.description())
        }
        assertNull(guestGrallocReport(success.copy(exitCode = 1)))
        assertNull(guestGrallocReport(success.copy(timedOut = true)))
        assertNull(guestGrallocReport(success.copy(graphicsStopped = true)))
        assertNull(guestGrallocReport(success.copy(stderr = TRUNCATED_EVIDENCE)))
        for (bad in listOf("", success.output.repeat(2), success.output.trimEnd(), success.output + "\n",
            " " + success.output, success.output.replace("ok", "OK"), success.output.replace("ok", "unknown"),
            success.output.replace("ok", "ok extra"), success.output.replace("V1", "V2"))) {
            assertNull(guestGrallocReport(success.copy(output = bad)))
        }
    }

    @Test
    fun emptyIsOptionalButPartialOrUnexpectedLibrarySetsAreRejectedBeforeOpeningAssets() {
        val root = temp.root.canonicalFile
        assertFalse(installGuestGralloc(root, emptySet()) { throw AssertionError(it) })
        for (bad in listOf(libraries - "libdrm.so", libraries + "libextra.so", libraries + "../libdrm.so")) {
            assertThrows(IllegalStateException::class.java) {
                installGuestGralloc(root, bad) { throw AssertionError(it) }
            }
        }
        assertFalse(root.resolve("openavm-minigbm").exists())
    }

    @Test
    fun checksPinnedBytesBeforePublishingAnyLibraryOrChangingVendor() {
        val root = temp.root.canonicalFile
        val vendor = root.resolve("vendor").also { assertTrue(it.mkdir()) }
        for (size in listOf(1, 135_063, 135_064, 135_065)) {
            assertThrows(IllegalStateException::class.java) {
                installGuestGralloc(root, libraries) { path ->
                    assertEquals("probes/minigbm/lib64/libminigbm_gralloc.so", path)
                    ByteArray(size).inputStream()
                }
            }
            assertFalse(root.resolve("openavm-minigbm").exists())
            assertTrue(vendor.list()!!.isEmpty())
        }
    }

    @Test
    fun rechecksTheStagedTreeAfterInit() {
        val root = temp.root.canonicalFile
        val libs = root.resolve("openavm-minigbm/lib64")
        assertThrows(IllegalStateException::class.java) { verifyStagedGralloc(root) }
        assertTrue(libs.mkdirs())
        for (name in libraries) libs.resolve(name).writeText("changed")
        assertThrows(IllegalStateException::class.java) { verifyStagedGralloc(root) }
        libs.resolve("unexpected").writeText("extra")
        assertThrows(IllegalStateException::class.java) { verifyStagedGralloc(root) }
    }

    @Test
    fun cardIsEmptyAndExistsOnlyForOneProbeEvenOnFailure() {
        val root = temp.root.canonicalFile
        val dev = root.resolve("dev")
        assertThrows(IllegalStateException::class.java) { withGrallocCard(root) { throw AssertionError() } }
        assertTrue(dev.mkdir())
        val expected = dev.resolve("dri/card0")
        withGrallocCard(root) { card ->
            assertEquals(expected, card)
            assertTrue(card.isFile)
            assertEquals(0L, card.length())
        }
        assertFalse(dev.resolve("dri").exists())
        assertThrows(IllegalArgumentException::class.java) {
            withGrallocCard(root) { throw IllegalArgumentException("cancel") }
        }
        assertFalse(dev.resolve("dri").exists())
        assertTrue(dev.resolve("dri").mkdir())
        expected.writeText("occupied")
        assertThrows(FileAlreadyExistsException::class.java) { withGrallocCard(root) { throw AssertionError() } }
        assertEquals("occupied", expected.readText())
    }
}
