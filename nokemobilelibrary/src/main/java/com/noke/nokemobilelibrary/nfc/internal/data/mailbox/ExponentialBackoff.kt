package com.noke.nokemobilelibrary.nfc.internal.data.mailbox

import kotlinx.coroutines.delay

/**
 * Configurable exponential backoff policy used for NFC lock SRAM mailbox polling.
 *
 * Default delays are tuned to the observed firmware response latency on NFC lock hardware
 * and retained as the starting baseline for NFC lock hardware tuning:
 *   - ACL_RESP arrives ~430ms after the ACL write completes.
 *   - CMD_RESP arrives ~1085ms after the CMD write completes.
 *
 * The ramp keeps initial polls aggressive (short gap between write-complete and
 * first meaningful poll), then settles at 100ms — half the previous 200ms cap.
 * Rationale: each ctrl read takes ~12ms; polling at 100ms costs at most 1–2 extra
 * NFC transactions while reducing the worst-case "blind window" (time between
 * firmware response ready and Android detection) from ~220ms to ~110ms.
 *
 * Polling schedule:
 *   attempt 0 → wait  30 ms  (first re-poll after write; firmware not ready yet)
 *   attempt 1 → wait  60 ms
 *   attempt 2+ → wait 100 ms  (steady-state; reduced from 200ms)
 *
 * All delays are suspend-friendly (uses [kotlinx.coroutines.delay]).
 *
 * @param delaysMs   Ordered list of delay durations in milliseconds.
 *                   Index 0 = delay before the first retry (after the initial attempt).
 * @param maxRetries Maximum number of retries (exclusive).  Default = size of [delaysMs].
 */
internal data class ExponentialBackoff(
    val delaysMs: List<Long> = listOf(30L, 60L, 100L),
    val maxRetries: Int = delaysMs.size
) {
    /** Return the delay (ms) for retry [attempt] (0-based). */
    fun delayFor(attempt: Int): Long = delaysMs.getOrElse(attempt) { delaysMs.last() }

    /**
     * Delay the calling coroutine for the period corresponding to [attempt].
     *
     * @throws IllegalArgumentException if [attempt] is negative.
     */
    suspend fun wait(attempt: Int) {
        require(attempt >= 0) { "attempt must be non-negative" }
        delay(delayFor(attempt))
    }

    /** `true` when [attempt] is within the allowed retry window. */
    fun hasRetry(attempt: Int): Boolean = attempt < maxRetries
}
