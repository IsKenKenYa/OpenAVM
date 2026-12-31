// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import org.openavm.userspace.AppOsFrameCap

class HomeNavigationTest {
    @Test fun checksOnlyBuildKeepsDiagnosticsReachableAndOmitsRuntimeControls() {
        assertEquals(listOf(HomePage.HOME, HomePage.IMAGES, HomePage.DIAGNOSTICS), homeDestinations(false))
    }

    @Test fun runtimeHasOneDestinationForEachDailyTask() {
        assertEquals(listOf(HomePage.HOME, HomePage.IMAGES, HomePage.OPTIONS), homeDestinations(true))
    }

    @Test fun invalidModeStillOffersAutomaticRefreshOnly() {
        for (peak in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertEquals(listOf(AppOsFrameCap.DISPLAY), AppOsFrameCap.entries.filter { it.availableAt(peak) })
        }
    }

    @Test fun fractionalPanelIncludesItsNominalRateWithoutInventingFasterModes() {
        assertEquals(AppOsFrameCap.FPS120, AppOsFrameCap.entries.last { it.availableAt(119.88f) })
        assertEquals(AppOsFrameCap.FPS144, AppOsFrameCap.entries.last { it.availableAt(143.94f) })
        assertEquals(AppOsFrameCap.FPS165, AppOsFrameCap.entries.last { it.availableAt(165f) })
    }

    @Test fun peakVotePreservesLowerCapsAndFractionalPanelRates() {
        assertEquals(3, peakDisplayVote(144f, 144.00002f, 3))
        assertEquals(5, peakDisplayVote(119.88f, 119.88f, 5))
        assertEquals(0, peakDisplayVote(120f, 144f, 3))
        assertEquals(0, peakDisplayVote(60f, 60f, 4))
        assertEquals(0, peakDisplayVote(144f, Float.NaN, 3))
        assertEquals(0, peakDisplayVote(165f, 165f, 0))
    }

    @Test fun liveRateReflectsTheSystemReportEvenOnAFasterPanel() {
        assertEquals(60, reportedHz(59.94f))
        assertEquals(144, reportedHz(144.00002f))
        for (missing in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertEquals(0, reportedHz(missing))
        }
    }
}
