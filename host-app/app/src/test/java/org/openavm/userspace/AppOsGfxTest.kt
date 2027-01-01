// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import com.jacksonlin.labs.appos.Main
import java.lang.reflect.Modifier
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AppOsGfxTest {
    @Test fun sharedCommandRingIsAutomaticOnlyForTheMeasuredDevice() {
        assertTrue(requestAsg("auto", " V2417A", "pd2417", "MT6989"))
        assertFalse(requestAsg("auto", "V2417A", "PD2417", "unknown"))
        assertFalse(requestAsg("auto", "V2417A", "other", "MT6989"))
        assertFalse(requestAsg("auto", "other", "PD2417", "MT6989"))
        assertFalse(requestAsg("auto", "PPG-AN00", "HNPPG", "SM8750"))
        assertTrue(requestAsg("true", "PPG-AN00", "HNPPG", "SM8750"))
        assertFalse(requestAsg("false", "V2417A", "PD2417", "MT6989"))
    }

    @Test fun vulkanIsExplicitAndFitsTheExistingAppOsSocketLimit() {
        val nonce = UUID.fromString("12345678-90ab-cdef-1234-567890abcdef")
        val display = AppOsGpuDisplay(640, 1136, 280, 144)
        assertFalse(display.vulkan)
        assertTrue(display.copy(vulkan = true).fitWindow(1264, 2800).vulkan)
        assertEquals("openavm.desktop.144.1234567890abcdef1234567890abcdef", desktopHost(144, false, nonce))
        val requested = desktopHost(240, true, nonce)
        assertEquals("openavm.desktop.240.vk.1234567890abcdef1234567890abcdef", requested)
        assertTrue(requested.length <= 64)
        val asg = desktopHost(240, true, nonce, asg = true)
        assertEquals("openavm.desktop.240.vk.asg.1234567890abcdef1234567890abcdef", asg)
        assertTrue(asg.length <= 64)
        assertEquals(desktopHost(144, false, nonce), desktopHost(144, false, nonce, asg = true))
        assertThrows(IllegalArgumentException::class.java) { desktopHost(241, true, nonce) }
    }

    @Test fun immediateVulkanWorksOnBothTransportsAndLeavesGlesUnchanged() {
        val nonce = UUID.fromString("12345678-90ab-cdef-1234-567890abcdef")
        val token = "1234567890abcdef1234567890abcdef"
        val pipe = desktopHost(144, true, nonce, immediate = true)
        val asg = desktopHost(144, true, nonce, asg = true, immediate = true)
        assertEquals("openavm.desktop.144.vk.imm.$token", pipe)
        assertEquals("openavm.desktop.144.vk.asg.imm.$token", asg)
        assertTrue(asg.length <= 64)
        assertEquals(token, desktopNonce(asg))
        assertEquals(desktopHost(144, false, nonce), desktopHost(144, false, nonce, asg = true, immediate = true))
    }

    @Test fun installTicketUsesTheActiveRendererNonceAcrossTransportModes() {
        val nonce = UUID.fromString("12345678-90ab-cdef-1234-567890abcdef")
        val gl = desktopHost(60, false, nonce)
        for (host in listOf(gl, desktopHost(120, true, nonce), desktopHost(144, true, nonce, asg = true))) {
            assertEquals(appOsPreviewToken(nonce.toString()), desktopNonce(host))
        }
        for (bad in listOf(gl.replace("desktop", "gfxprobe"), gl.dropLast(1), gl + "/other", gl.replace("abcd", "ABCD"))) {
            assertThrows(IllegalArgumentException::class.java) { desktopNonce(bad) }
        }
    }

    @Test fun vulkanRequestIsNotEvidenceOfHostOrGuestSupport() {
        val status = JSONObject().put("vulkan_feature", true).put("dl_vulkan", true)
        assertTrue(status.gfxReport(JSONObject(), 144, true).contains("vk_requested=true host_vk=false"))
        status.put("has_vk", true)
        assertTrue(status.gfxReport(JSONObject(), 144, true).contains("vk_requested=true host_vk=true"))
        val before = JSONObject().put("vk_shared", 2).put("vk_to_gl_bytes", 1024)
        status.put("vk_shared", 5).put("vk_to_gl_bytes", 4096)
        val report = status.gfxReport(before, 144, true)
        assertTrue(report.contains("vk_shared=3 "))
        assertTrue(report.contains("vk_to_gl_bytes=3072 "))
        assertTrue(report.contains("gl_to_vk_bytes=unknown"))
    }

    @Test fun commandReadsAreSeparateFromDisplayReads() {
        val start = JSONObject().put("pipe_reads", 17).put("bytes_in", 11L).put("display_reads", 0)
        val end = JSONObject().put("pipe_reads", 20).put("bytes_in", 98_315L).put("display_reads", 0)
        val report = end.gfxReport(start, 144, true)
        assertTrue(report.contains("bytes_in=98304 "))
        assertTrue(report.contains("pipe_reads=3 "))
        assertTrue(report.contains("display_reads=0 "))
        assertTrue(end.gfxReport(JSONObject(), 144).contains("pipe_reads=unknown "))
    }

    @Test fun commandRingCreationIsNotAFrame() {
        val before = JSONObject().put("asg_created", 1).put("asg_errors", 0).put("asg_notifications", 10)
        val after = JSONObject().put("asg_created", 3).put("asg_errors", 0).put("asg_notifications", 20)
        assertFalse(after.newDesktopPost(before))
        val report = after.gfxReport(before, 144, true)
        assertTrue(report.contains("asg_created=2"))
        assertTrue(report.contains("asg_notifications=10"))
        assertTrue(report.contains("asg_errors=0"))
    }

    @Test fun directReplyBytesArePartOfTotalAndOptionalForOlderBackends() {
        val before = JSONObject().put("reply_direct_bytes", 4_300_000_000L).put("bytes_out", 4_300_000_128L)
        val after = JSONObject().put("reply_direct_bytes", 4_300_000_004L).put("bytes_out", 4_300_000_140L)
        val report = after.gfxReport(before, 144)
        assertTrue(report.contains("reply_direct_bytes=4 "))
        assertTrue(report.contains("bytes_out=12 "))
        assertTrue(before.gfxReport(after, 144).contains("reply_direct_bytes=unknown "))
        assertTrue(JSONObject().gfxReport(before, 144).contains("reply_direct_bytes=unknown "))
    }

    @Test fun mappedSnapshotReadsDoNotDisappearWhenGlReadsAreZero() {
        val before = JSONObject().put("gl_read_bytes", 0).put("ahb_read_bytes", 120L)
            .put("ahb_read_us", 30).put("ahb_read_fails", 1)
        val after = JSONObject().put("gl_read_bytes", 0).put("ahb_read_bytes", 1_764_120L)
            .put("ahb_read_us", 605).put("ahb_read_fails", 1)
        val report = after.gfxReport(before, 144, true)
        assertTrue(report.contains("gl_read_bytes=0 "))
        assertTrue(report.contains("ahb_read_bytes=1764000 ahb_read_us=575 ahb_read_fails=0 "))
    }

    @Test fun hwuiCanSubmitImportedColorBuffersWithoutWsiOrReadback() {
        val counters = listOf(
            "vk_submits", "vk_cb_imports", "vk_cb_releases", "vk_cb_wait_us",
            "vk_queue_idle", "vk_queue_idle_us", "vk_native_releases", "gl_read_bytes",
        )
        val before = JSONObject(counters.associateWith { 9L })
        val after = JSONObject(counters.associateWith { 9L })
            .put("vk_submits", 110L).put("vk_cb_imports", 12L)
            .put("vk_cb_releases", 89L).put("vk_cb_wait_us", 6_000_000_009L)
            .put("vk_queue_idle", 59L).put("vk_queue_idle_us", 120L)
        val report = after.gfxReport(before, 144, true)
        assertTrue(report.contains("vk_submits=101 vk_cb_imports=3 vk_cb_releases=80 vk_cb_wait_us=6000000000"))
        assertTrue(report.contains("vk_queue_idle=50 vk_queue_idle_us=111"))
        assertTrue(report.contains("vk_native_releases=0 "))
        assertTrue(report.contains("gl_read_bytes=0 "))
    }

    @Test fun mappedBlobsAndExplicitLinearTransfersAreIndependentOfDisplayReadbacks() {
        val counters = listOf("vk_blocks", "vk_maps", "vk_map_errors", "vk_linear_in", "vk_linear_out",
            "vk_native_releases", "vk_staged_releases", "vk_staged_bytes",
            "display_reads", "gl_read_bytes")
        val before = JSONObject(counters.associateWith { 8L })
        val after = JSONObject(counters.associateWith { 8L })
            .put("vk_blocks", 11).put("vk_maps", 10).put("vk_map_errors", 9)
            .put("vk_linear_out", 5564).put("vk_native_releases", 28)
        val report = after.gfxReport(before, 144, true)
        assertTrue(report.contains("vk_blocks=3 vk_maps=2 vk_map_errors=1 vk_linear_in=0 vk_linear_out=5556"))
        assertTrue(report.contains("vk_native_releases=20 vk_staged_releases=0 vk_staged_bytes=0"))
        assertTrue(report.contains("display_reads=0 "))
        assertTrue(report.contains("gl_read_bytes=0 "))
    }

    private class Window(var valid: Boolean = true)

    @Test(timeout = 3_000) fun skipsDetachedAndSupersededWindowsWhileRebinding() = runBlocking {
        val first = Window()
        val stale = Window()
        val latest = Window()
        val windows = MutableStateFlow<Window?>(first)
        val calls = mutableListOf<Window>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            windows.followAppOsWindows(first, Window::valid) { next ->
                calls.add(next)
                if (next === stale) {
                    windows.value = Window()
                    windows.value = latest
                }
                next !== stale
            }
        }
        windows.value = null
        yield()
        windows.value = Window(valid = false)
        yield()
        windows.value = stale
        yield()
        job.cancelAndJoin()
        assertEquals(listOf(stale, latest), calls)
    }

    @Test(timeout = 3_000) fun invalidatedWindowCanBeReplacedAfterARejectedBind() = runBlocking {
        val lost = Window()
        val next = Window()
        val windows = MutableStateFlow<Window?>(lost)
        val calls = mutableListOf<Window>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            windows.followAppOsWindows(Window(), Window::valid) {
                calls.add(it)
                if (it === lost) it.valid = false
                it.valid
            }
        }
        windows.value = next
        yield()
        job.cancelAndJoin()
        assertEquals(listOf(lost, next), calls)
    }

    @Test(timeout = 3_000) fun rejectedCurrentWindowAndServiceErrorsAreFatal() {
        val current = MutableStateFlow<Window?>(Window())
        assertThrows(IllegalStateException::class.java) {
            runBlocking { current.followAppOsWindows(Window(), Window::valid) { false } }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                current.followAppOsWindows(Window(), Window::valid) {
                    current.value = null
                    throw IllegalArgumentException("service error")
                }
            }
        }
    }

    @Test fun sharedTargetsReportSessionDeltasWithoutImplyingPresentation() {
        val initial = JSONObject().put("ahb_import", 5).put("ahb_fallback", 2)
        val status = JSONObject().put("ahb_import", 8).put("ahb_fallback", 3)
        val report = status.gfxReport(initial, 144)
        assertTrue(report.contains("ahb_import=3 "))
        assertTrue(report.contains("ahb_fallback=1 "))
        assertTrue(report.contains("native_swaps=unknown"))
        assertFalse(status.newDesktopPost(initial))
        assertTrue(status.gfxReport(JSONObject(), 144).contains("ahb_import=unknown"))
        assertTrue(initial.gfxReport(status, 144).contains("ahb_fallback=unknown"))
    }

    @Test fun reportRejectsRawDiagnosticsAndNeverTreatsMissingReadCountersAsZero() {
        val initial = JSONObject().put("buffer_reads", 4).put("sessions", 1)
        val status = JSONObject().put("driver", "Translator (Adreno (TM) 830) /path/private")
            .put("buffer_reads", 6).put("sessions", 2).put("error", "private")
        val summary = status.gfxReport(initial, 144)
        assertTrue(summary.contains("driver=Adreno-830"))
        assertTrue(summary.contains("buffer_reads=2"))
        assertTrue(summary.contains("display_reads=unknown"))
        assertFalse(summary.contains("private"))
    }

    @Test fun rendererEvidenceBelongsToTheNewSession() {
        fun status(session: Int, posts: Int, posted: Boolean) = JSONObject()
            .put("sessions", session).put("posted", posted).put("compose_posts", posts).put("native_swaps", posts)
        val first = status(1, 3, true)
        assertTrue(first.newDesktopPost(status(0, 0, false)))
        assertFalse(status(1, 4, true).newDesktopPost(first))
        assertFalse(status(2, 3, true).newDesktopPost(first))
        assertFalse(status(2, 4, false).newDesktopPost(first))
        assertTrue(status(2, 4, true).newDesktopPost(first))
        assertFalse(status(2, 4, true).put("native_swaps", 3).put("native_swap_fails", 1).newDesktopPost(first))
        val legacy = status(2, 4, true).apply { remove("native_swaps") }.put("egl_swaps", 4)
        assertFalse(legacy.newDesktopPost(first))
        assertFalse(status(2, 4, true).newDesktopPost(legacy))
    }

    @Test fun platformSwapTimingSeparatesLockAcquisitionAndFailedCalls() {
        fun sample(swaps: Int, fails: Int, lock: Long, swap: Long) = JSONObject()
            .put("native_swaps", swaps).put("native_swap_fails", fails)
            .put("egl_lock_us", lock).put("native_swap_us", swap)
        val first = sample(12, 2, 23, 3_000_000_000)
        val report = sample(14, 3, 48, 3_000_004_200).gfxReport(first, 144)
        assertTrue(report.contains("native_swaps=2"))
        assertTrue(report.contains("native_swap_fails=1"))
        assertTrue(report.contains("egl_lock_us=25"))
        assertTrue(report.contains("native_swap_us=4200"))
        assertTrue(sample(0, 0, 0, 0).gfxReport(first, 144).contains("native_swap_us=unknown"))
    }

    @Test fun smallerReadsRemainVisibleAndResetCountersDoNotLookLikeZero() {
        val before = JSONObject().put("read_pixels", 11).put("display_reads", 1)
            .put("buffer_reads", 4).put("surface_fences", 42)
        val after = JSONObject().put("read_pixels", 11 + 2 * 320 * 568).put("display_reads", 1)
            .put("buffer_reads", 6).put("surface_fences", 1)
        val report = after.gfxReport(before, 144)
        assertTrue(report.contains("read_pixels=363520"))
        assertTrue(report.contains("buffer_reads=2"))
        assertTrue(report.contains("display_reads=0"))
        assertTrue(report.contains("surface_fences=unknown"))
    }

    @Test fun glOutputFormatDoesNotUnderestimateScratchReadBytes() {
        // One direct RGB565 read and one converted from an RGBA scratch buffer.
        fun sample(bytes: Long, reads: Int, repacks: Int, us: Int) = JSONObject()
            .put("gl_read_bytes", bytes).put("gl_read_565", reads)
            .put("gl_read_repacks", repacks).put("gl_read_us", us)
        val before = sample(4_000_000_000L, 1, 0, 280)
        val after = sample(4_000_000_000L + 632L * 1400 * (2 + 4), 3, 1, 1120)
        val report = after.gfxReport(before, 144)
        assertTrue(report.contains("gl_read_bytes=5308800"))
        assertTrue(report.contains("gl_read_565=2"))
        assertTrue(report.contains("gl_read_repacks=1"))
        assertTrue(report.contains("gl_read_us=840"))
        assertTrue(before.gfxReport(after, 144).contains("gl_read_bytes=unknown"))
        assertTrue(JSONObject().gfxReport(before, 144).contains("gl_read_bytes=unknown"))
    }

    @Test fun staticBindingsMatchAppOsJniWithoutLoadingNativeLibraries() {
        val cls = Main::class.java
        val int = Int::class.javaPrimitiveType!!
        val ints = IntArray::class.java
        fun binding(name: String, result: Class<*>, vararg args: Class<*>) {
            val method = cls.getDeclaredMethod(name, *args)
            assertEquals(result, method.returnType)
            assertTrue(Modifier.isStatic(method.modifiers))
            assertEquals(name.startsWith("gfx"), Modifier.isNative(method.modifiers))
        }
        binding("gfxStart", int, Any::class.java, int, int, int, String::class.java)
        binding("gfxSetWindow", int, Any::class.java)
        binding("gfxStatus", String::class.java)
        binding("gfxInput", int, ints, int)
        binding("gesture", int, ints)
        binding("readback", ints, ints)
        assertEquals(-1, Main.gesture(IntArray(4)))
        assertArrayEquals(intArrayOf(-1), Main.readback(IntArray(2)))
    }

    @Test fun keyTapKeepsBothGpioReports() {
        val tap = requireNotNull(AppOsInputMotion().keyTap(GuestKey.RECENTS))
        assertArrayEquals(
            intArrayOf(0, 1, 580, 1, 0, 0, 0, 0, 0, 1, 580, 0, 0, 0, 0, 0),
            appOsGfxQuads(tap),
        )
    }

    @Test fun touchKeepsDevicePressureAndSignedTrackingRelease() {
        val motion = AppOsInputMotion()
        val down = requireNotNull(motion.down(9, 0f, 1f, 0.5f))
        val up = requireNotNull(motion.up(9))
        assertArrayEquals(
            intArrayOf(
                1, 3, 0x2f, 0, 1, 3, 0x39, 0, 1, 3, 0x35, 0, 1, 3, 0x36, 32767,
                1, 3, 0x3a, 512, 1, 0, 0, 0, 1, 3, 0x2f, 0, 1, 3, 0x39, -1, 1, 0, 0, 0,
            ),
            appOsGfxQuads(down + up),
        )
    }

    @Test fun malformedRecordFailsBeforeJni() {
        val tap = requireNotNull(AppOsInputMotion().keyTap(GuestKey.HOME))
        assertThrows(IllegalArgumentException::class.java) { appOsGfxQuads(tap.copyOf(tap.size - 1)) }
        for (offset in listOf(0, 4, 12, 20, 24)) {
            val bad = tap.copyOf()
            bad[offset] = 2
            assertThrows(IllegalArgumentException::class.java) { appOsGfxQuads(bad) }
        }
    }
}
