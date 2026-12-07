package com.noke.nokemobilelibrary.phonekey.internal

import org.junit.Assert.assertEquals
import org.junit.Test

class AclElapsedTimeTest {

    @Test
    fun usesMonotonicDeltaWhenAnchorIsInThePast() {
        assertEquals(
            90L,
            AclElapsedTime.secondsSinceStored(
                storedElapsedRealtimeMs = 10_000, storedAtWallClockMs = 0,
                nowElapsedRealtimeMs = 100_500, nowWallClockMs = 90_500,
            ),
        )
    }

    @Test
    fun detectsRebootEvenWhenNewUptimePassedTheAnchor() {
        // Stored at uptime 1h (wall 1,000,000 ms); rebooted; now uptime 2.5h but 3h of wall time has passed.
        assertEquals(
            10_800L,
            AclElapsedTime.secondsSinceStored(
                storedElapsedRealtimeMs = 3_600_000, storedAtWallClockMs = 1_000_000,
                nowElapsedRealtimeMs = 9_000_000, nowWallClockMs = 1_000_000 + 10_800_000,
            ),
        )
    }

    @Test
    fun backwardWallClockChangeCannotShrinkElapsedTime() {
        // Wall clock moved back 500s without a reboot; monotonic delta (90s) must still win.
        assertEquals(
            90L,
            AclElapsedTime.secondsSinceStored(
                storedElapsedRealtimeMs = 10_000, storedAtWallClockMs = 1_000_000,
                nowElapsedRealtimeMs = 100_000, nowWallClockMs = 500_000,
            ),
        )
    }

    @Test
    fun fallsBackToWallClockAfterReboot() {
        // Anchor is larger than the current uptime: the device rebooted since the ACL was stored.
        assertEquals(
            3_600L,
            AclElapsedTime.secondsSinceStored(
                storedElapsedRealtimeMs = 5_000_000, storedAtWallClockMs = 1_000_000,
                nowElapsedRealtimeMs = 20_000, nowWallClockMs = 1_000_000 + 3_600_000,
            ),
        )
    }

    @Test
    fun neverReturnsNegativeWhenWallClockMovedBackAfterReboot() {
        assertEquals(
            0L,
            AclElapsedTime.secondsSinceStored(
                storedElapsedRealtimeMs = 5_000_000, storedAtWallClockMs = 2_000_000,
                nowElapsedRealtimeMs = 20_000, nowWallClockMs = 1_000_000,
            ),
        )
    }

    @Test
    fun legacyAnchorKeepsRecordAgeInsteadOfRestartingFromNow() {
        // Record stored 2h ago by wall clock: its back-dated anchor must yield ~2h elapsed, not 0.
        val anchor = AclElapsedTime.legacyAnchorFromWallClock(
            storedAtWallClockMs = 0, nowElapsedRealtimeMs = 50_000_000, nowWallClockMs = 7_200_000,
        )
        assertEquals(
            7_200L,
            AclElapsedTime.secondsSinceStored(
                storedElapsedRealtimeMs = anchor, storedAtWallClockMs = 0,
                nowElapsedRealtimeMs = 50_000_000, nowWallClockMs = 7_200_000,
            ),
        )
    }
}
