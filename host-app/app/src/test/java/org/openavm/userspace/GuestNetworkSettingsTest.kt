// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestNetworkSettingsTest {
    @Test fun ordinaryBootDefaultsToInternetWithSystemProbe() {
        val defaults = GuestNetworkSettings.read(emptyMap<String, Boolean>(), "gsi")
        assertTrue(defaults.enabled)
        assertFalse(defaults.useRegionalProbe)
    }

    @Test fun rememberedChoicesAreIsolatedPerSystem() {
        val offline = GuestNetworkSettings(enabled = false, regionalProbe = true)
        val saved = offline.entries("gsi") + GuestNetworkSettings(regionalProbe = true).entries("ota.1")
        val restored = GuestNetworkSettings.read(saved, "gsi")
        assertEquals(offline, restored)
        assertFalse(restored.useRegionalProbe)
        assertTrue(restored.copy(enabled = true).useRegionalProbe)
        assertTrue(GuestNetworkSettings.read(saved, "ota.1").useRegionalProbe)
        assertEquals(GuestNetworkSettings(), GuestNetworkSettings.read(saved, "ota.2"))
    }
}
