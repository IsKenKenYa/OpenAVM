package org.openavm.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class GsiBackendStatusTest {
    @Test
    fun fallbackOffersOnlyGsiChecksAndDistinguishesProtectedAvf() {
        val absent = gsiBackendStatus("userspace_fallback", protectedVmSupported = false)
        val protectedOnly = gsiBackendStatus("userspace_fallback", protectedVmSupported = true)
        assertEquals("可用后端 B 检查 GSI · 未检测到可用的 AVF", absent.headline)
        assertEquals("可用后端 B 检查 GSI · AVF 仅支持受保护虚拟机", protectedOnly.headline)
        assertEquals("后端 B · 启动检查", absent.label)
        assertEquals(absent.label, protectedOnly.label)
    }

    @Test
    fun grantAndHardwareStatesDoNotClaimBootSuccess() {
        assertEquals(
            GsiBackendStatus("AVF 等待一次性 ADB 授权 · 可用后端 B 检查 GSI", "AVF · 待授权"),
            gsiBackendStatus("avf_awaiting_one_time_grant", protectedVmSupported = true),
        )
        assertEquals(
            GsiBackendStatus("AVF 硬件与权限检查通过", "AVF · 硬件虚拟化"),
            gsiBackendStatus("avf_hardware", protectedVmSupported = false),
        )
        assertEquals("未知", gsiBackendStatus("unsupported", protectedVmSupported = true).label)
    }
}
