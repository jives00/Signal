package com.signal.app

import com.signal.app.AppController.Companion.DEVICE_BUILD_RETRY_MS
import com.signal.app.AppController.Companion.GUIDE_STALE_MS
import com.signal.app.AppController.Companion.buildGuideHere
import com.signal.app.AppController.GuideCheck
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** When the NAS has no guide to give, which checks build one on the device (PLAN §6; 2026-12-05, Parents Basement). */
class GuideFallbackTest {
    private val now = 10 * GUIDE_STALE_MS
    private val stale = now - GUIDE_STALE_MS - 1
    private val fresh = now - GUIDE_STALE_MS + 60_000

    @Test fun aFreshGuideIsKeptByEveryCheck() {
        for (check in GuideCheck.entries) assertFalse(buildGuideHere(check, fresh, now, 0, background = false), "$check")
    }

    @Test fun aStaleOrMissingGuideIsBuiltByEveryCheck() {
        for (check in GuideCheck.entries) {
            assertTrue(buildGuideHere(check, stale, now, 0, background = false), "$check, stale")
            assertTrue(buildGuideHere(check, null, now, 0, background = false), "$check, none")
        }
    }

    /** The case that left the guide empty: the app stayed open for days, and only the timer ran. */
    @Test fun theTimerBuildsWhileTheAppStaysOpen() {
        assertTrue(buildGuideHere(GuideCheck.TIMER, stale, now, lastTriedAt = 0, background = false))
    }

    @Test fun theTimerAndForegroundWaitAfterATry() {
        val justTried = now - 30 * 60_000
        assertFalse(buildGuideHere(GuideCheck.TIMER, stale, now, justTried, background = false))
        assertFalse(buildGuideHere(GuideCheck.FOREGROUND, stale, now, justTried, background = false))
        assertTrue(buildGuideHere(GuideCheck.TIMER, stale, now, now - DEVICE_BUILD_RETRY_MS, background = false))
        // Launch and a sync that changed the EPG sources don't wait.
        assertTrue(buildGuideHere(GuideCheck.LAUNCH, stale, now, justTried, background = false))
        assertTrue(buildGuideHere(GuideCheck.SYNC, stale, now, justTried, background = false))
    }

    @Test fun theTimerLeavesTheBackgroundToTheReturn() {
        assertFalse(buildGuideHere(GuideCheck.TIMER, stale, now, 0, background = true))
        assertTrue(buildGuideHere(GuideCheck.FOREGROUND, stale, now, 0, background = true))
    }
}
