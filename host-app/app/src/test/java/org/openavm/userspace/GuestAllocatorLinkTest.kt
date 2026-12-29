package org.openavm.userspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GuestAllocatorLinkTest {
    private val output = allocatorDependencies.joinToString("\n", postfix = "\n") { name ->
        val dir = when (name) {
            "libdrm.so", "libminigbm_gralloc.so" -> "/openavm-minigbm/lib64"
            "libminigbm_gralloc4_utils.so", "android.hardware.graphics.allocator-V3-ndk.so" -> "/openavm-allocator"
            "libc.so", "libdl.so", "libm.so" -> "/apex/com.android.runtime/lib64/bionic"
            else -> "/system/lib64"
        }
        "\t$name => $dir/$name (0xabcd000)"
    }
    private val ok = GuestOutput(0, output, false)

    @Test fun completeListFromGuestPathsOnly() {
        assertEquals(20, allocatorLinks(ok)?.size)
        for (bad in listOf(output.repeat(2), output.substringAfter('\n'), output + "not found\n",
            output.replace("/openavm-allocator/", "/vendor/lib64/"),
            output.replace("/system/lib64/libbase", "/data/libbase"),
            output.replace("/openavm-minigbm/lib64/libdrm", "/system/lib64/libdrm"))) {
            assertNull(allocatorLinks(ok.copy(output = bad)))
        }
    }

    @Test fun failedOrIncompleteExecutionNeverCounts() {
        assertNull(allocatorLinks(ok.copy(exitCode = 1)))
        assertNull(allocatorLinks(ok.copy(timedOut = true)))
        assertNull(allocatorLinks(ok.copy(stderr = TRUNCATED_EVIDENCE)))
        assertNull(allocatorLinks(ok.copy(stderr = "CANNOT LINK EXECUTABLE")))
        assertNull(allocatorLinks(ok.copy(graphicsStopped = true)))
    }
}
