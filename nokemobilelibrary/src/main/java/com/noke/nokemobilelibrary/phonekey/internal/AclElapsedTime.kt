package com.noke.nokemobilelibrary.phonekey.internal

import android.os.SystemClock
import kotlin.math.abs

/**
 * Seconds elapsed since an ACL was stored, shared by every ACL validity check.
 *
 * Measured on the monotonic clock so wall-clock changes cannot extend an ACL. `elapsedRealtime()` restarts
 * at boot, so the monotonic delta can be negative (reboot detected) or silently too small (reboot happened
 * but uptime has already passed the anchor). Whenever the monotonic and wall-clock deltas diverge by more
 * than [DIVERGENCE_TOLERANCE_MS], the larger value is used: a reboot makes the monotonic delta too small,
 * and a backwards wall-clock change cannot shrink the monotonic delta, so the result never grants extra validity.
 */
internal object AclElapsedTime {
    private const val DIVERGENCE_TOLERANCE_MS = 5_000L

    fun secondsSinceStored(
        storedElapsedRealtimeMs: Long,
        storedAtWallClockMs: Long,
        nowElapsedRealtimeMs: Long = SystemClock.elapsedRealtime(),
        nowWallClockMs: Long = System.currentTimeMillis(),
    ): Long {
        val monotonicMs = nowElapsedRealtimeMs - storedElapsedRealtimeMs
        val wallMs = nowWallClockMs - storedAtWallClockMs
        val elapsedMs = when {
            monotonicMs < 0 -> wallMs.coerceAtLeast(0L)
            abs(monotonicMs - wallMs) > DIVERGENCE_TOLERANCE_MS -> maxOf(monotonicMs, wallMs)
            else -> monotonicMs
        }
        return elapsedMs.coerceAtLeast(0L) / 1000
    }

    /**
     * Monotonic anchor for records persisted before the elapsed-realtime anchor existed. Back-dates the anchor
     * by the wall-clock age of the record so legacy ACLs keep their real age instead of restarting from now.
     */
    fun legacyAnchorFromWallClock(
        storedAtWallClockMs: Long,
        nowElapsedRealtimeMs: Long = SystemClock.elapsedRealtime(),
        nowWallClockMs: Long = System.currentTimeMillis(),
    ): Long = nowElapsedRealtimeMs - (nowWallClockMs - storedAtWallClockMs).coerceAtLeast(0L)
}
