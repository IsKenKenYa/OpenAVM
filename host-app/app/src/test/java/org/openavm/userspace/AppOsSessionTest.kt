// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openavm.R
import org.openavm.userspace.AppOsSession.End

class AppOsSessionTest {
    @Test fun staleActionsCannotCancelTheNextPreparation() {
        val owner = Job()
        val session = AppOsSession(token = "new", preparation = owner)
        assertFalse(session.stopFrom("old"))
        assertTrue(owner.isActive)
        assertTrue(session.stopFrom("new"))
        assertTrue(owner.isCancelled)
        assertThrows(CancellationException::class.java) { session.enterInit() }
    }

    @Test fun cancellationDuringPreparationCannotSpawnInit() {
        val owner = Job()
        val session = AppOsSession(preparation = owner)
        owner.cancel()
        assertThrows(CancellationException::class.java) { session.enterInit() }
    }

    @Test fun stopAfterHandoffUsesGuestShutdownAndDoesNotCancelItsOwner() {
        val owner = Job()
        val session = AppOsSession(preparation = owner)
        session.enterInit()
        session.requestStop()
        assertTrue(owner.isActive)
        assertEquals(End.USER, session.check(0, false))
        owner.complete()
    }

    @Test fun foregroundServiceLossCancelsOnlyAnUnstartedGuest() {
        val preparing = Job()
        val session = AppOsSession(preparation = preparing)
        session.reclaim()
        assertTrue(preparing.isCancelled)
        assertThrows(CancellationException::class.java) { session.enterInit() }
        val running = Job()
        val next = AppOsSession(preparation = running)
        next.enterInit()
        next.reclaim()
        assertTrue(running.isActive)
        assertEquals(End.RECLAIMED, next.check(0, false))
        running.complete()
    }

    @Test fun rememberingRequiresAPostedFrameAndAnIntentionalStop() {
        val session = AppOsSession()
        assertFalse(session.canRememberGpu(false, End.USER))
        assertTrue(session.canRememberGpu(true, End.USER))
        assertFalse(session.canRememberGpu(true, End.USER, cancelled = true))
        assertFalse(session.canRememberGpu(true, null))
        assertFalse(session.canRememberGpu(true, null, cancelled = true))
        session.leavingForeground()
        assertFalse(session.canRememberGpu(false, null, cancelled = true))
        assertTrue(session.canRememberGpu(true, null, cancelled = true))
        assertFalse(session.canRememberGpu(true, null))
        for (failure in End.entries.filterNot { it == End.USER }) {
            assertFalse(session.canRememberGpu(true, failure, cancelled = true))
        }
        session.disconnect()
        assertFalse(session.canRememberGpu(true, End.USER))
        assertFalse(session.canRememberGpu(true, null, cancelled = true))
    }

    @Test fun liveDisplayCanRemainIdleWithoutAFrameDeadline() {
        val session = AppOsSession()
        assertNull(session.check(59_999, false))
        assertEquals(End.NO_DISPLAY, session.check(60_000, false))
        session.streamFrame()
        assertNull(session.check(120_000, false))
        assertNull(session.check(86_400_000, false))
        session.requestStop()
        assertEquals(End.USER, session.check(86_400_001, false))
    }

    @Test fun fallbackRemainsBoundedAndCannotLiftTheLimit() {
        val session = AppOsSession()
        session.fallbackFrame()
        assertNull(session.check(119_999, false))
        assertEquals(End.FALLBACK_LIMIT, session.check(120_000, false))
    }

    @Test fun thermalAndTransportFailureStopEvenALiveSession() {
        val session = AppOsSession()
        session.streamFrame()
        assertEquals(End.THERMAL, session.check(90_000, true))
        session.disconnect()
        assertEquals(End.DISCONNECTED, session.check(91_000, false))
    }

    @Test fun briefBackgroundKeepsTheSameRunAndTokenAlive() {
        val session = AppOsSession()
        val token = session.token
        assertTrue(token.isNotBlank())
        session.streamFrame()
        session.leavingForeground()
        assertTrue(session.inBackground)
        assertNull(session.check(86_400_000, false))
        session.returningToForeground()
        assertFalse(session.inBackground)
        assertNull(session.check(86_400_001, false))
        assertEquals(token, session.token)
        session.requestStop()
        assertEquals(End.USER, session.check(86_400_002, false))
    }

    @Test fun notificationStopOnlyAcceptsItsOwnRunToken() {
        val session = AppOsSession(token = "run-a")
        assertFalse(session.stopFrom("run-b"))
        assertNull(session.check(1, false))
        assertTrue(session.stopFrom("run-a"))
        assertEquals(End.USER, session.check(2, false))
        assertTrue(session.stopFrom("run-a"))
        assertEquals(End.USER, session.check(3, false))
    }

    @Test fun returningToForegroundRevokesTheBackgroundCancellationGrace() {
        val session = AppOsSession()
        session.streamFrame()
        session.leavingForeground()
        assertTrue(session.inBackground)
        assertTrue(session.canRememberGpu(true, null, cancelled = true))
        session.returningToForeground()
        assertFalse(session.inBackground)
        assertFalse(session.canRememberGpu(true, null, cancelled = true))
        session.leavingForeground()
        assertTrue(session.canRememberGpu(true, null, cancelled = true))
    }

    @Test fun systemReclamationIsTerminalAndNotACleanGpuStop() {
        val session = AppOsSession(token = "run-a")
        session.streamFrame()
        session.leavingForeground()
        session.disconnect()
        session.reclaim()
        assertEquals(End.RECLAIMED, session.check(1, false))
        assertFalse(session.canRememberGpu(true, End.RECLAIMED))
        assertFalse(session.canRememberGpu(true, null, cancelled = true))
        assertTrue(End.RECLAIMED.message.isEmpty())
        assertEquals(R.string.flow_vm_ended, End.RECLAIMED.messageRes)
        assertEquals("Virtual machine session ended",
            End.RECLAIMED.localizedMessage { if (it == R.string.flow_vm_ended) "Virtual machine session ended" else "?" })
    }

    @Test fun explicitStopTakesPrecedenceOverThermalAndTransportFailures() {
        val session = AppOsSession()
        session.requestStop()
        assertEquals(End.USER, session.check(1, true))
        session.disconnect()
        session.reclaim()
        assertEquals(End.USER, session.check(2, true))
    }

    @Test fun trimIsOffUnlessExplicitlyRequestedForThisBoot() {
        val token = "e".repeat(32)
        assertEquals(token, previewRequestBytes(token, false).decodeToString())
        assertEquals(token + "T", previewRequestBytes(token, true).decodeToString())
        assertThrows(IllegalArgumentException::class.java) { previewRequestBytes(token + "T", false) }
    }

    @Test fun frameCapsUseAnExplicitLayoutAndPreserveDefaultRequests() {
        val token = "0123456789abcdef".repeat(2)
        assertEquals(listOf(0, 10, 20, 30, 60, 90, 120, 144, 165), AppOsFrameCap.entries.map { it.fps })
        val codes = mapOf(0 to "M", 10 to "1", 30 to "3", 60 to "6", 90 to "9", 120 to "A", 144 to "B", 165 to "C")
        for (screen in AppOsScreen.entries) for (trim in listOf(false, true)) {
            val mode = if (trim) "T" else "N"
            val default = previewRequestBytes(token, trim, screen, AppOsFrameCap.DEFAULT)
            assertEquals(previewRequestBytes(token, trim, screen).decodeToString(), default.decodeToString())
            for (cap in AppOsFrameCap.entries.filterNot { it == AppOsFrameCap.DEFAULT }) {
                val code = codes.getValue(cap.fps)
                val marker = previewRequestBytes(token, trim, screen, cap)
                assertEquals(35, marker.size)
                assertEquals(token + mode + screen.code + code, marker.decodeToString())
            }
        }
    }

    @Test fun autoRequestsExactPanelRateWithoutRoundingOrAssumingTheDevice() {
        for (rate in listOf(59.94f, 120.00001f, 144.00002f, 165f, 240f)) {
            assertEquals(rate, AppOsFrameCap.DISPLAY.windowRate(rate), 0f)
        }
        assertEquals("跟随屏幕 · 144 Hz", AppOsFrameCap.DISPLAY.label(144.00002f))
        assertEquals(0f, AppOsFrameCap.DISPLAY.windowRate(Float.NaN), 0f)
        assertEquals(0f, AppOsFrameCap.HIGH.windowRate(144f), 0f)
        assertEquals(120f, AppOsFrameCap.FPS120.windowRate(165f), 0f)
        assertEquals(90f, AppOsFrameCap.FPS165.windowRate(90f), 0f)
    }

    @Test fun onlyFollowModeCanRetryAHighRateBelowThePeak() {
        val rates = listOf(144.00002f, 60f, 120.00001f, 90f, 144f)
        assertEquals(120.00001f, AppOsFrameCap.DISPLAY.retryRate(144.00002f, rates), 0f)
        assertEquals(144.00002f, AppOsFrameCap.DISPLAY.retryRate(165f, rates), 0f)
        assertEquals(0f, AppOsFrameCap.DISPLAY.retryRate(120f, rates), 0f)
        assertEquals(0f, AppOsFrameCap.DISPLAY.retryRate(144f, listOf(90f, 60f)), 0f)
        for (fixed in AppOsFrameCap.entries.filterNot { it == AppOsFrameCap.DISPLAY }) {
            assertEquals(0f, fixed.retryRate(144f, rates), 0f)
        }
    }

    @Test fun peakVoteGetsTimeAndRequiresSustainedPostsAboveTheAppRate() {
        val trial = PeakRateTrial(0)
        fun busy(i: Long) = DesktopPosts(i * 250, i * 35, i * 36)
        for (i in 0L..23L) assertEquals(false, trial.ready(busy(i), 60))
        assertEquals(true, trial.ready(busy(24), 60))

        for (hz in listOf(0, 60, 120, 144)) {
            val idle = PeakRateTrial(0)
            for (i in 0L..40L) {
                val sample = if (hz == 60) busy(i).copy(posts = i * 25) else busy(i)
                assertEquals(false, idle.ready(sample, hz))
            }
        }
    }

    @Test fun lostSamplesAndCounterResetsBreakTheHighRateStreak() {
        val trial = PeakRateTrial(0)
        fun poll(i: Long, frame: Long) = trial.ready(DesktopPosts(i * 250, frame, frame), 60)
        for (i in 13L..23L) assertEquals(false, poll(i, i * 35))
        assertEquals(false, poll(27, 27 * 35))
        for (i in 28L..39L) assertEquals(false, poll(i, (i - 28) * 35))
        assertEquals(true, poll(40, 12 * 35))
    }

    @Test fun adaptiveScreenCodeAndTrimFlagAreIndependent() {
        val token = "0123456789abcdef".repeat(2)
        for (screen in AppOsScreen.entries.filterNot { it == AppOsScreen.LEGACY }) {
            val standard = previewRequestBytes(token, false, screen)
            val trimmed = previewRequestBytes(token, true, screen)
            assertEquals(34, standard.size)
            assertEquals(34, trimmed.size)
            assertEquals(token + "N" + screen.code, standard.decodeToString())
            assertEquals(token + "T" + screen.code, trimmed.decodeToString())
        }
        assertThrows(IllegalArgumentException::class.java) {
            previewRequestBytes(token + "NP", true, AppOsScreen.PHONE)
        }
    }
}
