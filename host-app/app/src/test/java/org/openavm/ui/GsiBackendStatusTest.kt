package org.openavm.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import org.openavm.R

class GsiBackendStatusTest {
    @Test
    fun fallbackOffersOnlyGsiChecksAndDistinguishesProtectedAvf() {
        val absent = gsiBackendStatus("userspace_fallback", protectedVmSupported = false)
        val protectedOnly = gsiBackendStatus("userspace_fallback", protectedVmSupported = true)
        assertEquals(R.string.flow_backend_unavailable, absent.headline)
        assertEquals(R.string.flow_backend_protected, protectedOnly.headline)
        assertEquals(R.string.flow_backend_b, absent.label)
        assertEquals(absent.label, protectedOnly.label)
    }

    @Test
    fun grantAndHardwareStatesDoNotClaimBootSuccess() {
        assertEquals(
            GsiBackendStatus(R.string.flow_backend_grant, R.string.flow_backend_pending),
            gsiBackendStatus("avf_awaiting_one_time_grant", protectedVmSupported = true),
        )
        assertEquals(
            GsiBackendStatus(R.string.flow_backend_ready, R.string.flow_backend_hardware),
            gsiBackendStatus("avf_hardware", protectedVmSupported = false),
        )
        assertEquals(R.string.flow_backend_unknown, gsiBackendStatus("unsupported", protectedVmSupported = true).label)
    }
}
