// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

/** Ordinary boots share a preference per installed system. Diagnostics and installs stay offline. */
internal data class GuestNetworkSettings(val enabled: Boolean = true, val regionalProbe: Boolean = false) {
    val useRegionalProbe: Boolean get() = enabled && regionalProbe

    fun entries(slot: String) = mapOf("internet.$slot" to enabled, "regional.$slot" to regionalProbe)

    companion object {
        fun read(saved: Map<String, *>, slot: String) = GuestNetworkSettings(
            enabled = saved["internet.$slot"] as? Boolean ?: true,
            regionalProbe = saved["regional.$slot"] as? Boolean ?: false,
        )
    }
}
