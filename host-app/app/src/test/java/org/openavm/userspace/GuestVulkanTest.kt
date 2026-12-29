package org.openavm.userspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestVulkanTest {
    private val empty = GuestOutput(0, "OPENAVM_VULKAN_V1 create=0 enumerate=0 devices=0\n", false)

    @Test
    fun emptyDeviceListIsNotRendering() {
        assertEquals(VulkanReport(0, 0, 0), guestVulkanReport(empty))
        assertTrue("没有可用设备" in guestVulkanReport(empty)!!.description())
        val report = guestVulkanReport(empty.copy(output = empty.output.replace("devices=0", "devices=1")))
        assertEquals(1, report?.devices)
        assertTrue("未验证渲染" in report!!.description())
    }

    @Test
    fun validatesGraphicsQueueReceiptSeparatelyFromEnumeration() {
        val prefix = "OPENAVM_VULKAN_V1 create=0 enumerate=0 devices=1 cpu=1 "
        fun parse(tail: String) = guestVulkanReport(empty.copy(output = prefix + tail))
        val queue = parse("graphics=1 createDevice=0 queue=1")
        assertEquals(VulkanQueue(true, 0, true), queue?.queue)
        assertTrue("已取得图形队列，未验证渲染" in queue!!.description())
        assertEquals(VulkanQueue(true, -3, false), parse("graphics=1 createDevice=-3 queue=0")?.queue)
        assertEquals(VulkanQueue(true, null, false), parse("graphics=0 createDevice=skipped queue=0")?.queue)
        assertEquals(VulkanQueue(true, 0, false), parse("graphics=1 createDevice=0 queue=0")?.queue)
        for (invalid in listOf(
            "graphics=0 createDevice=0 queue=1", "graphics=1 createDevice=skipped queue=0",
            "graphics=1 createDevice=2147483648 queue=0", "graphics=1 createDevice=-1 queue=1",
            "graphics=1 createDevice=0 queue=1 extra",
        )) assertNull(parse(invalid))
        assertNull(guestVulkanReport(empty.copy(output = empty.output.trimEnd() +
            " cpu=1 graphics=1 createDevice=0 queue=1")))
    }

    @Test
    fun verifiedReadbackRequiresOneQueueAndOneMatchingResult() {
        val prefix = "OPENAVM_VULKAN_V1 create=0 enumerate=0 devices=1 cpu=1 graphics=1 createDevice=0 "
        fun parse(tail: String) = guestVulkanReport(empty.copy(output = prefix + tail))
        val ok = parse("queue=1 readback=ok")
        assertEquals(VulkanReadback.OK, ok?.queue?.readback)
        assertTrue("匹配 16 个像素，未验证屏幕显示" in ok!!.description())
        for (result in VulkanReadback.entries.drop(1)) {
            val failure = parse("queue=1 readback=${result.name.lowercase()}")
            assertEquals(result, failure?.queue?.readback)
            assertTrue("匹配 16 个像素" !in failure!!.description())
        }
        assertNull(parse("queue=0 readback=ok"))
        assertNull(parse("queue=1 readback=ok readback=ok"))
        assertNull(parse("queue=1 readback=unknown"))
        assertNull(parse("queue=1 readback=OK"))
    }

    @Test
    fun distinguishesCreationAndEnumerationErrors() {
        val failed = "OPENAVM_VULKAN_V1 create=-9 enumerate=skipped devices=0"
        assertEquals(VulkanReport(-9, null, 0), guestVulkanReport(empty.copy(output = failed)))
        val incomplete = empty.output.replace("enumerate=0", "enumerate=5")
        assertEquals(VulkanReport(0, 5, 0), guestVulkanReport(empty.copy(output = incomplete)))
    }

    @Test
    fun rejectsAmbiguousAndContradictoryResults() {
        val valid = empty.output
        for (text in listOf(
            "", valid + valid, valid + "more", valid.replace("create=0", "create=-1"),
            valid.replace("enumerate=0", "enumerate=skipped"),
            valid.replace("devices=0", "devices=65"),
            valid.replace("enumerate=0 devices=0", "enumerate=-2 devices=1"),
            valid.replace("enumerate=0", "enumerate=4294967295"),
        )) assertNull(guestVulkanReport(empty.copy(output = text)))
        assertNull(guestVulkanReport(empty.copy(timedOut = true)))
        assertNull(guestVulkanReport(empty.copy(exitCode = 1)))
    }
}
