package com.noke.nokemobilelibrary.nfc.internal.config

/**
 * Central compile-time configuration for NFC reliability optimizations.
 *
 * Each flag guards a specific enhancement.  Setting a flag to `false` reverts
 * the corresponding code path to its baseline behavior without requiring any
 * other code changes.  This allows individual features to be evaluated in
 * isolation or combined for the full optimized profile.
 *
 * ## A/B testing workflow
 * 1. Set flags to `false` → compile Baseline APK, run test, collect metrics.
 * 2. Set flags to `true`  → compile Optimized APK, run same test, compare.
 * 3. Use [com.noke.nokemobilelibrary.nfc.internal.abtest.NfcABTestFramework.logSummary]
 *    to emit a side-by-side comparison at the end of each run.
 *
 * ## Timeout values
 * | [NFC_TIMEOUT_MS] | Behavior                                                 |
 * |------------------|----------------------------------------------------------|
 * | 500              | Fast-fail — each stalled command fails quickly; more retries required but lower per-attempt latency |
 * | 1000 (default)   | Balanced — covers typical RF field variation             |
 * | 2000             | Lenient — tolerates weak/intermittent RF coupling (thick cases, unusual form factors) |
 */
internal object NfcConfig {

    // ── Feature flags ─────────────────────────────────────────────────────────

    /**
     * Replace Foreground Dispatch with NFC Reader Mode in [NfcUnlockActivity].
     *
     * Reader Mode polls NFC-V only ([NfcAdapter.FLAG_READER_NFC_V]) and skips
     * the automatic NDEF pre-read ([NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK]),
     * reducing the delay from tag entry to usable [android.nfc.Tag] delivery.
     *
     * **Expected improvement:** 100–300 ms reduction in tag-to-callback latency;
     * eliminates unnecessary NFC-A/B/F polling cycles on the RF field.
     *
     * **Fallback:** Set to `false` to revert to [NfcDispatchManager] (Foreground Dispatch).
     */
    const val ENABLE_READER_MODE_OPTIMIZATION: Boolean = false

    /**
     * Wrap all critical NfcV transceive calls with exponential-backoff retry on [java.io.IOException].
     *
     * Retry count: [TRANSCEIVE_RETRY_COUNT].
     * Backoff schedule: [TRANSCEIVE_BACKOFF_DELAYS_MS].
     * [android.nfc.TagLostException] is never retried.
     *
     * **Expected improvement:** Significantly reduces transient IO failures caused by
     * momentary RF field variations (phone micro-movement, interference) that would
     * otherwise abort the full unlock flow and require a re-tap.
     *
     * **Fallback:** Set to `false` to use direct single-attempt transceive calls.
     */
    const val ENABLE_RETRY_FRAMEWORK: Boolean = true

    /**
     * Replace repeated [READ_SINGLE_BLOCK][android.nfc.tech.NfcV] loops in
     * [com.noke.nokemobilelibrary.nfc.internal.data.NfcReader] with a single
     * ISO 15693 READ_MULTIPLE_BLOCKS command for NDEF data reads.
     *
     * **Expected improvement:** Reduces RF round-trip count from N (one per block) to
     * ceil(N/[BULK_READ_BLOCKS_PER_CMD]) for NDEF data reads.  For a 256-byte NDEF
     * message at 4 bytes/block this drops from 64 RF frames to 2 RF frames.
     *
     * **Fallback:** Set to `false` to revert to the READ_SINGLE_BLOCK loop.
     */
    const val ENABLE_BULK_READS: Boolean = true

    /**
     * Apply a configurable NfcV transceive timeout reference value.
     *
     * **NOTE**: The Android public NFC API does not expose `setTimeout()` on [android.nfc.tech.NfcV]
     * (only [android.nfc.tech.IsoDep], [android.nfc.tech.NfcA], and [android.nfc.tech.NfcF] have it).
     * This flag and [NFC_TIMEOUT_MS] are retained for:
     * 1. Documentation of the intended timeout budget used by mailbox-polling loops.
     * 2. Forward-compatibility if a future Android API exposes `NfcV.setTimeout()`.
     * 3. Use in [com.noke.nokemobilelibrary.nfc.internal.data.mailbox.NfcMailbox] mailbox-wait timeouts.
     *
     * **Fallback:** Setting to `false` has no runtime effect on [android.nfc.tech.NfcV] behavior.
     */
    const val ENABLE_TIMEOUT_TUNING: Boolean = true

    /**
     * Collect detailed NFC performance metrics via
     *
     * Tracks tag discovery time, connection time, per-command latency, retry counts,
     * timeout counts, and transaction success/failure totals.  All metrics are emitted
     *
     * **Fallback:** Set to `false` for zero-overhead production builds.
     */
    const val ENABLE_NFC_METRICS: Boolean = true

    // ── Timeout configuration ─────────────────────────────────────────────────

    /**
     * NfcV transceive timeout in milliseconds applied via [android.nfc.tech.NfcV.setTimeout].
     *
     * Configurable values:
     * - `500`  ms — fast-fail; favours retry speed over individual attempt patience.
     * - `1000` ms — **default**; balances throughput with tolerance for transient RF drops.
     * - `2000` ms — lenient; for devices/cases with known weak RF coupling.
     *
     * Change this value to test different timeout regimes without code restructuring.
     */
    const val NFC_TIMEOUT_MS: Int = 1000

    // ── Retry configuration ───────────────────────────────────────────────────

    /**
     * Maximum number of transceive attempts per command, including the first.
     *
     * `3` means: 1 initial attempt + 2 retries.  Adjust together with
     * [TRANSCEIVE_BACKOFF_DELAYS_MS] so that the total retry window
     * ([NFC_TIMEOUT_MS] × [TRANSCEIVE_RETRY_COUNT] + sum of backoff delays)
     * stays below the [com.noke.nokemobilelibrary.nfc.internal.ui.unlock.NfcUnlockViewModel]
     * watchdog ([TOTAL_FLOW_TIMEOUT_MS]).
     */
    const val TRANSCEIVE_RETRY_COUNT: Int = 3

    /**
     * Exponential backoff delay schedule (ms) applied between transceive retries.
     *
     * Index 0 = pause before attempt 2.
     * Index 1 = pause before attempt 3.
     * Index N = pause before attempt N+2.
     *
     * Total worst-case retry overhead per command:
     * 50 + 100 = 150 ms (for TRANSCEIVE_RETRY_COUNT = 3).
     */
    val TRANSCEIVE_BACKOFF_DELAYS_MS: LongArray = longArrayOf(50L, 100L, 200L)

    // ── Maximum blocks per READ_MULTIPLE_BLOCKS command ───────────────────────

    /**
     * Maximum number of ISO 15693 blocks to fetch in a single READ_MULTIPLE_BLOCKS
     * transceive call.
     *
     * The ISO 15693 standard allows up to 256 blocks per command, but Android's
     * [android.nfc.tech.NfcV.maxTransceiveLength] limits the total response size
     * (typically 253 bytes on most chipsets).  At 4 bytes/block: 253 bytes – 1 header
     * byte = 252 bytes → max 63 blocks.  Using 32 blocks is a conservative default
     * that fits on all known Android NFC controllers and NFC lock tag configurations.
     */
    const val BULK_READ_BLOCKS_PER_CMD: Int = 32

    /**
     * Selects the active NFC mailbox implementation.
     *
     * `true`  → [com.noke.nokemobilelibrary.nfc.internal.data.mailbox.Ntp53x2Mailbox] (NXP NTP53x2, NTAG 5 link) — current production hardware.
     * `false` → [com.noke.nokemobilelibrary.nfc.internal.data.mailbox.St25dvMailbox]  (STMicroelectronics ST25DV) — legacy hardware rollback.
     *
     * Change this flag when the hardware team switches chip variants. No other code changes are required.
     */
    const val USE_NXP_MAILBOX: Boolean = true
}
