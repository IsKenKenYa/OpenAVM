// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestGpuSettingsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun absentOrInvalidModesStayOffAndDoNotReadFrameCaps() {
        val saved = mapOf("gsi" to "DISPLAY", "gpu.ota" to true, "gpu.old" to "future")
        for (slot in listOf("gsi", "ota", "old")) assertNull(GuestGpuSettings.read(saved, slot))
    }

    @Test fun eachChoiceRoundTripsWithoutStoringDeviceMetrics() {
        for (physical in listOf(false, true)) for (vulkan in listOf(false, true)) {
            val mode = GuestGpuSettings.selected(physical, vulkan)
            val saved = mapOf(GuestGpuSettings.key("gsi") to mode.name)
            val restored = requireNotNull(GuestGpuSettings.read(saved, "gsi"))
            assertEquals(physical, restored.physical)
            assertEquals(vulkan, restored.vulkan)
        }
    }

    @Test fun consumingOrReplacingOneSystemLeavesOtherSystemsAndFrameCapsIntact() {
        val saved = mutableMapOf("gsi" to "FPS120", "gpu.gsi" to "FITTED", "gpu.ota.1" to "PHYSICAL_VK")
        assertEquals(GuestGpuSettings.FITTED, GuestGpuSettings.read(saved, "gsi"))
        saved.remove(GuestGpuSettings.key("gsi"))
        assertNull(GuestGpuSettings.read(saved, "gsi"))
        assertEquals("FPS120", saved["gsi"])
        assertEquals(GuestGpuSettings.PHYSICAL_VK, GuestGpuSettings.read(saved, "ota.1"))
        assertNull(GuestGpuSettings.read(saved, "ota.2"))
    }

    @Test fun onlyTheBaseDriverDirectoryIsRequiredForGlesFallback() {
        folder.newFolder("openavm-goldfish-17096306-vulkan")
        folder.newFile("openavm-goldfish-17096306")
        assertFalse(GuestGpuSettings.hasBaseDriver(folder.root))
        folder.newFolder("gles", "openavm-goldfish-17096306")
        assertTrue(GuestGpuSettings.hasBaseDriver(folder.root.resolve("gles")))
    }

    @Test fun frameworkDefaultRequiresBaseDriverAndHonorsOptOutAndCrashGuard() {
        val slot = "ota.framework"
        val saved = mutableMapOf<String, String>()
        assertNull(GuestGpuSettings.cachedMode(folder.root))
        folder.newFolder("openavm-goldfish-17096306")
        assertEquals(GuestGpuSettings.FITTED, GuestGpuSettings.cachedMode(folder.root))
        folder.newFolder("openavm-goldfish-17096306-vulkan")
        val mode = GuestGpuSettings.cachedMode(folder.root)
        assertEquals(GuestGpuSettings.FITTED_VK, GuestGpuSettings.read(saved, slot, mode))
        assertNull(GuestGpuSettings.read(saved, "gsi"))
        saved[GuestGpuSettings.key(slot)] = GuestGpuSettings.OFF
        assertNull(GuestGpuSettings.read(saved, slot, mode))
        saved[GuestGpuSettings.key(slot)] = GuestGpuSettings.PHYSICAL.name
        assertEquals(GuestGpuSettings.PHYSICAL, GuestGpuSettings.read(saved, slot, mode))
    }
}
