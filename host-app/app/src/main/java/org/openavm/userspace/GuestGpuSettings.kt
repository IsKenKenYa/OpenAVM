// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** One key per system. Remember the requested mode, never a device's dimensions or refresh rate. */
internal enum class GuestGpuSettings(val physical: Boolean, val vulkan: Boolean) {
    FITTED(false, false), PHYSICAL(true, false), FITTED_VK(false, true), PHYSICAL_VK(true, true);

    companion object {
        const val PREFIX = "gpu."
        // Distinguish a new framework profile from an opt-out or an interrupted boot.
        const val OFF = "off"
        fun key(slot: String) = PREFIX + slot

        fun selected(physical: Boolean, vulkan: Boolean) =
            entries.single { it.physical == physical && it.vulkan == vulkan }

        fun read(
            saved: Map<String, *>, slot: String, defaultMode: GuestGpuSettings? = null,
        ): GuestGpuSettings? {
            if (key(slot) !in saved) return defaultMode
            val name = saved[key(slot)] as? String ?: return null
            return entries.firstOrNull { it.name == name }
        }

        // Vulkan is optional. The runtime still authenticates the driver files on every launch.
        fun hasBaseDriver(cache: File) =
            Files.isDirectory(cache.resolve("openavm-goldfish-17096306").toPath(), NOFOLLOW_LINKS)

        fun cachedMode(cache: File): GuestGpuSettings? = when {
            !hasBaseDriver(cache) -> null
            Files.isDirectory(cache.resolve("openavm-goldfish-17096306-vulkan").toPath(), NOFOLLOW_LINKS) -> FITTED_VK
            else -> FITTED
        }
    }
}
