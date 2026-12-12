package com.unshoo.pixelmusic.data.service

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PlaybackContinuityWatchdogTest {
    @Test
    fun `retries once at a frozen position and rearms after playback progresses`() {
        val watchdog = PlaybackContinuityWatchdog(9_000)
        assertFalse(watchdog.shouldRecover("song", 4_000, 0, true))
        assertFalse(watchdog.shouldRecover("song", 4_000, 8_000, true))
        assertTrue(watchdog.shouldRecover("song", 4_000, 10_000, true))
        assertFalse(watchdog.shouldRecover("song", 4_000, 20_000, true))
        assertFalse(watchdog.shouldRecover("song", 7_000, 22_000, true))
        assertTrue(watchdog.shouldRecover("song", 7_000, 32_000, true))
    }

    @Test
    fun `a pause and a track change reset the stall timer`() {
        val watchdog = PlaybackContinuityWatchdog(9_000)
        assertFalse(watchdog.shouldRecover("first", 0, 0, true))
        assertFalse(watchdog.shouldRecover("first", 0, 15_000, false))
        assertFalse(watchdog.shouldRecover("first", 0, 30_000, true))
        assertFalse(watchdog.shouldRecover("second", 0, 40_000, true))
        assertTrue(watchdog.shouldRecover("second", 0, 50_000, true))
    }
}
