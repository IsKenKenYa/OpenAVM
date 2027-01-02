// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppOsScreenTest {
    @Test fun fullscreenUsesTheEntireWindowIncludingGestureAndCutoutAreas() {
        val portrait = AppOsGpuDisplay.fitted(AppOsScreen.LONG, 144)
        assertEquals(AppOsGpuDisplay(632, 1400, 277, 144), portrait.fitWindow(1264, 2800))
        val landscape = AppOsGpuDisplay.fitted(AppOsScreen.CINEMA, 120)
        assertEquals(AppOsGpuDisplay(1400, 632, 277, 120), landscape.fitWindow(2800, 1264))
        assertEquals(AppOsGpuDisplay(540, 1200, 236, 120), landscape.fitWindow(1080, 2400))
        assertEquals(portrait, portrait.fitWindow(0, 2800))
        assertEquals(portrait, portrait.fitWindow(1264, -1))
    }

    @Test fun fullscreenKeepsTheGuestModeStableForWindowControlsAndOddDimensions() {
        val preset = AppOsGpuDisplay.fitted(AppOsScreen.HD, 90)
        val mode = preset.fitWindow(1081, 1921)
        assertEquals(AppOsGpuDisplay(540, 960, 236, 90), mode)
        assertEquals(preset, preset.fitWindow(640, 1136))
        assertEquals(AppOsGpuDisplay(640, 1136, 280, 90), preset)
    }

    @Test fun physicalModeFollowsRotationAndKeepsDensity() {
        val phone = AppOsGpuDisplay(1264, 2800, 560, 144)
        for (rotation in 0..3) {
            val expected = if (rotation % 2 == 0) phone else phone.copy(width = 2800, height = 1264)
            assertEquals(expected, AppOsGpuDisplay.physical(1264, 2800, 560, rotation, 144))
        }
        assertEquals(phone, AppOsGpuDisplay.physical(2800, 1264, 560, 1, 144))
    }

    @Test fun unknownPhysicalModeDoesNotOverrideFittedMode() {
        assertEquals(null, AppOsGpuDisplay.physical(0, 2800, 560, 0, 120))
        assertEquals(null, AppOsGpuDisplay.physical(1264, 2800, 0, 0, 120))
        assertEquals(null, AppOsGpuDisplay.physical(1264, 2800, 560, -1, 120))
        assertEquals(AppOsGpuDisplay(640, 1136, 280, 120), AppOsGpuDisplay.fitted(AppOsScreen.HD, 120))
    }

    @Test fun portraitTouchProjectsIntoThePhysicalViewport() {
        val phone = AppOsScreen.PHONE
        assertEquals(304f / 1024, phone.panelX(0f, 640, 1184))
        assertEquals(719f / 1024, phone.panelX(1f, 640, 1184))
        assertEquals(451f, phone.panelX(188f / 1260, 640, 1184) * 1260, 1f)
        assertEquals(0.25f, phone.panelX(0.25f, 1024, 768))
        for (screen in AppOsScreen.entries) {
            val mid = screen.panelX(0.5f, screen.width, screen.height)
            assertEquals(0.5f, mid, 0.001f)
        }
    }

    @Test fun widerScreensOnlyProjectTheVerticalAxis() {
        val wide = AppOsScreen.ULTRAWIDE
        assertEquals(213f / 768, wide.panelY(0f, 1536, 512))
        assertEquals(554f / 768, wide.panelY(1f, 1536, 512))
        assertEquals(0.25f, wide.panelY(0.25f, 1024, 768))
        assertEquals(0.25f, wide.panelX(0.25f, 1536, 512))
        for (screen in AppOsScreen.entries) {
            val mid = screen.panelY(0.5f, screen.width, screen.height)
            assertEquals(0.5f, mid, 0.001f)
        }
    }

    @Test fun layoutCodesAndSizesMatchTheGuest() {
        assertEquals(
            listOf(
                "L1024x768", "P640x1184", "T640x1280", "X640x1376",
                "H640x1136", "C640x1024", "D768x1024", "S768x768",
                "W1136x640", "F1376x640", "U1536x512",
            ),
            AppOsScreen.entries.map { "${it.code}${it.width}x${it.height}" },
        )
        for (screen in AppOsScreen.entries) {
            assertEquals(screen, AppOsScreen.fit(screen.width * 2, screen.height * 2))
        }
    }

    @Test fun fitsTheAvailableGuestAreaRatherThanTheWholePanel() {
        assertEquals(AppOsScreen.PHONE, AppOsScreen.fit(1260, 2324))
        assertEquals(AppOsScreen.LONG, AppOsScreen.fit(1260, 2800))
        assertEquals(AppOsScreen.WIDE, AppOsScreen.fit(2324, 1260))
        assertEquals(AppOsScreen.ULTRAWIDE, AppOsScreen.fit(2660, 924))
        assertEquals(AppOsScreen.HD, AppOsScreen.fit(1080, 1920))
        assertEquals(AppOsScreen.SQUARE, AppOsScreen.fit(Int.MAX_VALUE, Int.MAX_VALUE))
    }

    @Test fun reservesSafeInsetsAndBothPreviewBarsBeforeChoosingALayout() {
        assertEquals(AppOsScreen.PHONE, AppOsScreen.fromWindow(1260, 2800, 0, 140, 0, 0, 168))
        assertEquals(AppOsScreen.HD, AppOsScreen.fromWindow(1260, 2800, 0, 140, 0, 126, 168))
        assertEquals(AppOsScreen.TABLET, AppOsScreen.fromWindow(920, 1160, 24, 20, 128, 20, 48))
        assertEquals(AppOsScreen.LEGACY, AppOsScreen.fromWindow(1260, 300, 0, 0, 0, 0, 168))
        assertEquals(AppOsScreen.LEGACY, AppOsScreen.fromWindow(10, 20, -5, 0, 0, 0, 1))
        assertEquals(AppOsScreen.LEGACY, AppOsScreen.fromWindow(10, 20, 0, 0, 0, 0, Int.MAX_VALUE))
    }

    @Test fun noUsableBoundsSelectTheLegacyLayout() {
        for (edge in listOf(0, -1, Int.MIN_VALUE)) {
            assertEquals(AppOsScreen.LEGACY, AppOsScreen.fit(edge, 1280))
            assertEquals(AppOsScreen.LEGACY, AppOsScreen.fit(720, edge))
        }
    }

    @Test fun everyCornerAndEdgeStaysInsideTheSoftwarePanelProjection() {
        for (screen in AppOsScreen.entries) {
            for (x in listOf(0f, 0.5f, 1f)) for (y in listOf(0f, 0.5f, 1f)) {
                val panelX = screen.panelX(x, screen.width, screen.height)
                val panelY = screen.panelY(y, screen.width, screen.height)
                assertTrue("${screen.name} x=$x", panelX in 0f..1f)
                assertTrue("${screen.name} y=$y", panelY in 0f..1f)
            }
            // A frame with a different aspect ratio is already in panel coordinates.
            for (x in listOf(0f, 0.25f, 1f)) {
                assertEquals(x, screen.panelX(x, 1024, 768), 0f)
                assertEquals(x, screen.panelY(x, 1024, 768), 0f)
            }
        }
    }

    @Test fun rotationSelectsTheMatchingGuestOrientationAndKeepsCornersMapped() {
        val phone = AppOsGpuDisplay(1264, 2800, 560, 144)
        for (rotation in 0..3) {
            val mode = requireNotNull(AppOsGpuDisplay.physical(1264, 2800, 560, rotation, 144))
            assertEquals(if (rotation % 2 == 0) phone else phone.copy(width = 2800, height = 1264), mode)
            val screen = AppOsScreen.fit(mode.width, mode.height)
            assertEquals(rotation % 2 == 1, screen.width > screen.height)
            for (x in listOf(0f, 1f)) for (y in listOf(0f, 1f)) {
                assertTrue(screen.panelX(x, screen.width, screen.height) in 0f..1f)
                assertTrue(screen.panelY(y, screen.width, screen.height) in 0f..1f)
            }
        }
    }
}
