package com.metrolist.shared.playback

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlaybackProgressWatchdogTest {
    @Test
    fun detectsStartupAndPostSeekStallsWithoutRenderedAudioOrKnownDuration() {
        val watchdog = PlaybackProgressWatchdog()
        assertNull(watchdog.observe(1L, 0L, 0L, expectProgress = true, nowMs = 0L))
        assertNull(watchdog.observe(1L, 0L, 0L, expectProgress = true, nowMs = 6_000L))
        assertEquals(PlaybackStallAction.RECOVER, watchdog.observe(1L, 0L, 0L, expectProgress = true, nowMs = 12_000L))
        assertNull(watchdog.observe(1L, 45_000L, 180_000L, expectProgress = true, nowMs = 13_000L))
        assertNull(watchdog.observe(1L, 45_000L, 180_000L, expectProgress = true, nowMs = 19_000L))
        assertEquals(PlaybackStallAction.RECOVER, watchdog.observe(1L, 45_000L, 180_000L, expectProgress = true, nowMs = 25_000L))
    }

    @Test
    fun pauseSuppressionAndRecoveryDoNotAccumulateStallTime() {
        val watchdog = PlaybackProgressWatchdog()
        assertNull(watchdog.observe(1L, 0L, 180_000L, expectProgress = true, nowMs = 0L))
        assertNull(watchdog.observe(1L, 0L, 180_000L, expectProgress = false, nowMs = 6_000L))
        assertNull(watchdog.observe(1L, 0L, 180_000L, expectProgress = false, nowMs = 11_000L))
        assertNull(watchdog.observe(1L, 0L, 180_000L, expectProgress = true, nowMs = 16_000L))
        assertNull(watchdog.observe(2L, 0L, 180_000L, expectProgress = true, nowMs = 22_000L))
        assertNull(watchdog.observe(0L, 0L, 0L, expectProgress = true, nowMs = 28_000L))
        assertNull(watchdog.observe(0L, 0L, 0L, expectProgress = true, nowMs = 34_000L))
    }

    @Test
    fun reportsPlaybackThatStopsAdvancing() {
        val watchdog = PlaybackProgressWatchdog(timeoutMs = 12_000L)

        assertNull(watchdog.observe(1L, 10_000L, 180_000L, expectProgress = true, nowMs = 1_000L))
        assertNull(watchdog.observe(1L, 10_000L, 180_000L, expectProgress = true, nowMs = 7_000L))
        assertNull(watchdog.observe(1L, 10_000L, 180_000L, expectProgress = true, nowMs = 12_999L))
        assertEquals(PlaybackStallAction.RECOVER, watchdog.observe(1L, 10_000L, 180_000L, expectProgress = true, nowMs = 13_000L))
        assertNull(watchdog.observe(1L, 10_000L, 180_000L, expectProgress = true, nowMs = 18_000L))
    }

    @Test
    fun finishesStalledPlaybackNearNaturalEnd() {
        val watchdog = PlaybackProgressWatchdog(timeoutMs = 12_000L)

        assertNull(watchdog.observe(2L, 179_000L, 180_000L, expectProgress = true, nowMs = 1_000L))
        assertNull(watchdog.observe(2L, 179_000L, 180_000L, expectProgress = true, nowMs = 7_000L))
        assertEquals(PlaybackStallAction.FINISH, watchdog.observe(2L, 179_000L, 180_000L, expectProgress = true, nowMs = 13_000L))
        assertNull(watchdog.observe(2L, 179_000L, 180_000L, expectProgress = true, nowMs = 18_000L))
    }
}
