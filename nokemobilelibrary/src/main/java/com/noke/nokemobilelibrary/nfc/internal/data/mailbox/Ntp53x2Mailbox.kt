package com.noke.nokemobilelibrary.nfc.internal.data.mailbox

import android.nfc.TagLostException
import android.nfc.tech.NfcV
import android.os.SystemClock
import android.util.Log
import com.noke.nokemobilelibrary.nfc.internal.config.NfcConfig
import com.noke.nokemobilelibrary.nfc.internal.debug.NfcDebugLogger
import com.noke.nokemobilelibrary.nfc.internal.debug.toDebugHex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * NXP NTP53x2 (NTAG 5 link) SRAM mailbox communication layer over NFC-V (ISO 15693).
 *
 * Provides [writeChunk] and [readResponse] primitives used by the unlock orchestrator
 * to exchange ACL chunks and command frames with the lock firmware.
 *
 * ## NXP NTP53x2 Mode Overview
 * The tag operates in two **exclusive** modes; which mode is active determines what can be reached:
 *
 * | ARBITER_MODE | User memory / NDEF | SRAM mailbox |
 * |---|---|---|
 * | 00b normal | readable / writable | **unreachable** |
 * | 10b pass-through | unreachable | readable / writable |
 *
 * Only the lock's own controller can change modes — the phone cannot switch modes directly.
 * Session registers (block A0h STATUS0, block A1h CONFIG_1) are **always** reachable and
 * are used for handshaking.
 *
 * ## Exchange sequence (strict order)
 * 1. **Ring doorbell**: Write 4 bytes to user block 0x20 (Write Single Block 0x21).
 * 2. **Wait for pass-through**: Poll CONFIG_1 (Read Config 0xC0, block A1h) until ARBITER_MODE = 10b.
 * 3. **Write to SRAM**: Write SRAM (0xD3) with 16 blocks per frame. ALWAYS pad payload to exactly
 *    256 bytes. Block 3Fh is the transfer terminator — writing it signals message complete.
 * 4. **Wait for response**: Poll STATUS0 (Read Config 0xC0, block A0h) until SRAM_DATA_READY (bit 5)
 *    is set AND PT_TRANSFER_DIR (bit 2) is clear.
 * 5. **Read from SRAM**: Read SRAM (0xD2) with 16 blocks per frame, 4 frames total.
 * 6. **Wait for write turn**: Poll STATUS0 until PT_TRANSFER_DIR (bit 2) is set before the next write.
 *    Reading SRAM does NOT release the buffer — the lock releases it deliberately.
 *
 * Steps 1-2 run automatically on the first [writeChunk] call (session opening).
 * Step 6 runs automatically inside [writeChunk] after a [readResponse] has been seen.
 *
 * @param nfcV    Connected [NfcV] technology interface for the target NXP NTP53x2 tag.
 * @param backoff Retry/delay policy for STATUS0 and CONFIG_1 polling.
 */
internal class Ntp53x2Mailbox(
    private val nfcV: NfcV,
    private val backoff: ExponentialBackoff = ExponentialBackoff()
) : NfcMailbox {

    /** True after the doorbell has been rung and the lock confirmed pass-through mode. */
    @Volatile private var sessionOpened = false

    /**
     * True after the first [readResponse] call (ACL response).
     * Triggers the mandatory PT_TRANSFER_DIR wait (Step 6) before the command write.
     */
    @Volatile private var responseWasRead = false

    /** Counter for [readResponse] mock path to sequence synthetic responses. */

    /** Most recent CONFIG_1 read failure, retained even if a later poll succeeds. */
    private var lastConfigReadFailure: String? = null

    /**
     * Effective maximum bytes per message frame.
     *
     * Always 256 for the NXP NTP53x2 — the SRAM mailbox is exactly 64 blocks x 4 bytes.
     * Exposed so the orchestrator can pass this as the [mailboxMaxBytes] limit to
     * [com.noke.nokemobilelibrary.nfc.internal.protocol.AclChunker.chunk].
     */
    override val effectiveMailboxMaxBytes: Int get() = SRAM_BYTES

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Write a single chunk [frame] to the NXP SRAM mailbox.
     *
     * **First call**: opens the session by ringing the doorbell (Write Single Block 0x21 to block
     * 0x20) and waiting for the lock to switch to pass-through mode (ARBITER_MODE = 10b in CONFIG_1).
     *
     * **After [readResponse]**: waits for PT_TRANSFER_DIR to be set in STATUS0, confirming the lock
     * has returned write ownership to the phone (Step 6). This is critical — skipping it causes
     * the write to be silently discarded with no error.
     *
     * [frame] is zero-padded to exactly [SRAM_BYTES] bytes before transmission.
     * Writing the final SRAM block (3Fh) acts as the transfer terminator.
     *
     * For multi-chunk ACL transfers, write all chunks back-to-back; the lock stays silent through
     * intermediate chunks and only responds after the final chunk.
     *
     * @param frame          Message payload (max [SRAM_BYTES] = 256 bytes).
     * @param readyTimeoutMs Maximum time to wait for PT_TRANSFER_DIR (Step 6). Default 3 s.
     * @throws MailboxException.TagLost         if the tag leaves the RF field.
     * @throws MailboxException.MailboxDisabled  if the lock does not enter pass-through mode.
     * @throws MailboxException.WriteError       if a SRAM Write command fails.
     */
    override suspend fun writeChunk(frame: ByteArray, readyTimeoutMs: Long) {
        require(frame.size <= SRAM_BYTES) {
            "Frame ${frame.size} bytes exceeds SRAM mailbox size ($SRAM_BYTES bytes)"
        }
        NfcDebugLogger.log(TAG, "writeChunk ${frame.size}B: ${frame.toDebugHex().take(32)}...")


        withContext(Dispatchers.IO) {
            if (!sessionOpened) {
                openSession()
            } else if (responseWasRead) {
                // Step 6: wait for lock to return write ownership before the command write.
                waitForTurn(readyTimeoutMs)
            }
            writeSramPadded(frame)
            NfcDebugLogger.log(TAG, "writeChunk OK")
        }
    }

    /**
     * Read the firmware's response from the NXP SRAM mailbox.
     *
     * Polls STATUS0 until SRAM_DATA_READY (bit 5) is set and PT_TRANSFER_DIR (bit 2) is clear.
     * Then reads all 64 SRAM blocks (256 bytes) via Read SRAM (0xD2). The firmware response
     * begins at byte 0 of the SRAM; the remainder is zero padding ignored by the parsers.
     *
     * @param timeoutMs Maximum time to wait for the firmware response (default 3 s).
     * @return Raw 256-byte SRAM contents (response message at bytes 0+; rest is padding).
     * @throws MailboxException.TagLost       if the tag leaves the RF field.
     * @throws MailboxException.MailboxTimeout if no response arrives within [timeoutMs].
     * @throws MailboxException.ReadError      if a SRAM Read command fails.
     */
    override suspend fun readResponse(timeoutMs: Long): ByteArray = withContext(Dispatchers.IO) {
        NfcDebugLogger.log(TAG, "readResponse waiting timeout=${timeoutMs}ms")


        waitForSramDataReady(timeoutMs)
        val bytes = readSram()
        responseWasRead = true
        NfcDebugLogger.log(TAG, "readResponse got ${bytes.size}B; first 16B: ${bytes.copyOfRange(0, minOf(16, bytes.size)).toDebugHex()}")
        bytes
    }

    /**
     * Check whether the NXP SRAM mailbox is available for use.
     *
     * Reads CONFIG_1 from block A1h and returns `true` when SRAM_ENABLED (bit 1) = 1.
     */
    fun isMailboxEnabled(): Boolean {
        val config1 = readConfig1() ?: return false
        return (config1 and BIT_SRAM_ENABLED) != 0
    }

    /**
     * NXP NTP53x2 diagnostic — reads STATUS0, CONFIG_1, and Get System Information.
     *
     * Only runs when [com.noke.nokemobilelibrary.nfc.internal.debug.NfcUnlockDebugConfig.ENABLED] is `true`.
     */
    fun probeChip() {
        if (!com.noke.nokemobilelibrary.nfc.internal.debug.NfcUnlockDebugConfig.ENABLED) return
        NfcDebugLogger.log(TAG, "=== NXP NTP53x2 probe ===")
        try {
            val resp = nfcV.transceive(byteArrayOf(FLAGS_NON_ADDRESSED, GET_SYSTEM_INFO_CMD))
            NfcDebugLogger.log(TAG, "GetSysInfo: ${resp.toDebugHex()}")
            if (resp.size >= 10 && (resp[0].toInt() and 0x01) == 0) {
                val uid = resp.copyOfRange(2, 10)
                val icMfg = uid[6].toInt() and 0xFF
                NfcDebugLogger.log(TAG, "UID: ${uid.toDebugHex()} IC_MFG=0x${"%02X".format(icMfg)} (expect 0x04=NXP)")
                Log.i(TAG, "NXP probe: IC_MFG=0x${"%02X".format(icMfg)} UID=${uid.toDebugHex()}")
            }
        } catch (e: Exception) {
            NfcDebugLogger.log(TAG, "GetSysInfo exception: ${e.message}")
        }
        val status0 = readStatus0()
        val config1 = readConfig1()
        NfcDebugLogger.log(TAG, "STATUS0=0x${status0?.let { "%02X".format(it) } ?: "null"}" +
            " NFC_FIELD=${status0?.let { (it and BIT_NFC_FIELD_OK) != 0 }}" +
            " VCC=${status0?.let { (it and BIT_VCC_SUPPLY_OK) != 0 }}" +
            " PT_DIR=${status0?.let { (it and BIT_PT_TRANSFER_DIR) != 0 }}" +
            " DATA_READY=${status0?.let { (it and BIT_SRAM_DATA_READY) != 0 }}")
        NfcDebugLogger.log(TAG, "CONFIG_1=0x${config1?.let { "%02X".format(it) } ?: "null"}" +
            " SRAM_EN=${config1?.let { (it and BIT_SRAM_ENABLED) != 0 }}" +
            " ARBITER=0x${config1?.let { "%X".format((it and ARBITER_MODE_MASK) shr 2) } ?: "?"}" +
            " (2=pass-through, 0=normal)")
        Log.i(TAG, "NXP probe: STATUS0=0x${status0?.let { "%02X".format(it) } ?: "null"} CONFIG_1=0x${config1?.let { "%02X".format(it) } ?: "null"}")
        NfcDebugLogger.log(TAG, "=== NXP probe complete ===")
    }

    // ── Session management ────────────────────────────────────────────────────

    /**
     * Open a session: ring the doorbell then wait for pass-through mode.
     *
     * If the lock is energy-harvesting (dead battery, MCU booting from the phone's RF field),
     * the CONFIG_1 poll is extended by [ENERGY_HARVEST_TIMEOUT_MS] beyond the normal 2 s window.
     * The combined 8 s session-open budget allows additional capacitor charging time while
     * retaining 7 s of the product's fixed 15 s flow watchdog for the ACL/CMD exchange.
     */
    private suspend fun openSession() {
        val sessionOpenStartMs = SystemClock.elapsedRealtime()
        Log.i(TAG, "NXP: opening session — ringing doorbell")
        NfcDebugLogger.log(TAG, "openSession: ringing doorbell (Write block 0x20)")
        ringDoorbell()

        NfcDebugLogger.log(TAG, "openSession: polling CONFIG_1 for pass-through (${DOORBELL_WAIT_TIMEOUT_MS}ms)")
        val initialPoll = waitForPassThrough(DOORBELL_WAIT_TIMEOUT_MS)
        if (!initialPoll.ready) {
            Log.w(TAG, "NXP: not in pass-through after ${DOORBELL_WAIT_TIMEOUT_MS}ms — " +
                "energy-harvest path (${initialPoll.summary()})")
            NfcDebugLogger.log(TAG, "openSession: extending poll for energy-harvest (${ENERGY_HARVEST_TIMEOUT_MS}ms)")
            val harvestedPoll = waitForPassThrough(
                timeoutMs = ENERGY_HARVEST_TIMEOUT_MS,
                ringDoorbellWhenPowered = true
            )
            // Total elapsed since the doorbell was first rung — the phase summaries above only
            // cover their own poll window, which understates real elapsed time in hardware logs.
            val totalElapsedMs = SystemClock.elapsedRealtime() - sessionOpenStartMs
            if (!harvestedPoll.ready) {
                Log.w(TAG, "NXP: lock unresponsive after ${totalElapsedMs}ms total " +
                    "(${harvestedPoll.summary()})")
                NfcDebugLogger.log(TAG, "openSession: energy-harvest timeout -> MailboxDisabled")
                throw MailboxException.MailboxDisabled()
            }
            Log.i(TAG, "NXP: lock entered pass-through after energy-harvest boot; " +
                "totalElapsed=${totalElapsedMs}ms (${harvestedPoll.summary()})")
        }
        sessionOpened = true
        NfcDebugLogger.log(TAG, "openSession: pass-through confirmed")
    }

    /**
     * Write 4 "NOKE" bytes to user block 0x20 as the session doorbell signal.
     * Retries once with the Option flag (0x42) if the initial write fails.
     */
    private fun ringDoorbell(): Boolean {
        val cmd = byteArrayOf(FLAGS_NON_ADDRESSED, CMD_WRITE_SINGLE_BLOCK, DOORBELL_BLOCK,
            DOORBELL_PAYLOAD[0], DOORBELL_PAYLOAD[1], DOORBELL_PAYLOAD[2], DOORBELL_PAYLOAD[3])
        try {
            val response = transceiveWithRetry(cmd, "DOORBELL")
            val ok = response.isNotEmpty() && (response[0].toInt() and 0x01) == 0
            NfcDebugLogger.log(TAG, "ringDoorbell resp=${response.toDebugHex()} ok=$ok")
            if (ok) return true

            val cmdOpt = byteArrayOf(FLAGS_WITH_OPTION, CMD_WRITE_SINGLE_BLOCK, DOORBELL_BLOCK,
                DOORBELL_PAYLOAD[0], DOORBELL_PAYLOAD[1], DOORBELL_PAYLOAD[2], DOORBELL_PAYLOAD[3])
            val optionResponse = transceiveWithRetry(cmdOpt, "DOORBELL_OPT")
            val optionOk = optionResponse.isNotEmpty() &&
                (optionResponse[0].toInt() and 0x01) == 0
            NfcDebugLogger.log(TAG, "ringDoorbell OPT resp=${optionResponse.toDebugHex()} ok=$optionOk")
            return optionOk
        } catch (e: TagLostException) {
            throw MailboxException.TagLost()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isTagHandleStale(e)) throw MailboxException.TagLost()
            NfcDebugLogger.log(TAG, "ringDoorbell exception (non-fatal): ${e.message}")
            return false
        }
    }

    /**
     * Poll CONFIG_1 until ARBITER_MODE = 10b (pass-through active).
     *
     * Runs for the full [timeoutMs] — SRAM_ENABLED may be transiently 0 during
     * energy-harvest boot while the MCU initialises; early-exit on that bit would
     * produce false MailboxDisabled before the lock has time to boot.
     *
     * When [ringDoorbellWhenPowered] is set, the doorbell is re-rung on every
     * power-check interval ([ENERGY_HARVEST_POWER_CHECK_INTERVAL_MS]) for as long as VCC
     * stays up and pass-through hasn't been reached — not just once. A single re-ring can
     * race the lock MCU's own interrupt-controller init right after power-on and be missed
     * silently, leaving the lock stuck in normal mode for the rest of the budget.
     */
    private suspend fun waitForPassThrough(
        timeoutMs: Long,
        ringDoorbellWhenPowered: Boolean = false
    ): PassThroughPollResult {
        var successfulReads = 0
        var nullReads = 0
        var lastConfig1: Int? = null
        var statusReads = 0
        var statusNullReads = 0
        var lastStatus0: Int? = null
        var wakeDoorbellAttempts = 0
        var wakeDoorbellLastAccepted = false
        var nextPowerCheckAtMs = 0L
        var vccReadySinceMs: Long? = null
        lastConfigReadFailure = null
        val startMs = SystemClock.elapsedRealtime()
        val ready = withTimeoutOrNull(timeoutMs) {
            var pollCount = 0
            while (true) {
                val config1 = readConfig1()
                NfcDebugLogger.log(TAG, "waitPassThrough[$pollCount] config1=${config1?.let { "0x%02X".format(it) } ?: "null"}")
                if (config1 != null) {
                    successfulReads++
                    if (config1 != lastConfig1) {
                        Log.i(TAG, "NXP: CONFIG_1 changed 0x${lastConfig1?.let { "%02X".format(it) } ?: "??"} " +
                            "-> 0x${"%02X".format(config1)} at +${SystemClock.elapsedRealtime() - startMs}ms " +
                            "(wakeRingAttempts=$wakeDoorbellAttempts)")
                    }
                    lastConfig1 = config1
                    if (isPassThroughReady(config1)) {
                        NfcDebugLogger.log(TAG, "waitPassThrough: SRAM enabled and ARBITER_MODE=10b confirmed")
                        return@withTimeoutOrNull true
                    }
                } else {
                    nullReads++
                }

                val elapsedMs = SystemClock.elapsedRealtime() - startMs
                if (ringDoorbellWhenPowered && elapsedMs >= nextPowerCheckAtMs) {
                    val status0 = readStatus0WithoutRetry()
                    // Timestamp AFTER the read returns — a slow transceive must not be credited
                    // as time during which VCC was already confirmed stable.
                    val observedAtMs = SystemClock.elapsedRealtime() - startMs
                    if (status0 != null) {
                        statusReads++
                        lastStatus0 = status0
                        if ((status0 and BIT_VCC_SUPPLY_OK) != 0) {
                            val stableSinceMs = vccReadySinceMs ?: observedAtMs.also {
                                vccReadySinceMs = it
                            }
                            if (observedAtMs - stableSinceMs >= MCU_POWER_STABILIZATION_MS) {
                                val latestConfig1 = readConfig1()
                                if (latestConfig1 != null) {
                                    successfulReads++
                                    lastConfig1 = latestConfig1
                                    if (isPassThroughReady(latestConfig1)) {
                                        NfcDebugLogger.log(TAG,
                                            "waitPassThrough: ready before wake re-ring")
                                        return@withTimeoutOrNull true
                                    }
                                } else {
                                    nullReads++
                                }
                                // Re-ring on every stable-VCC check (not just once) — a single re-ring can
                                // race the MCU's own interrupt-controller init and be silently missed, which
                                // previously left the lock stuck in normal mode for the rest of the budget.
                                wakeDoorbellAttempts++
                                NfcDebugLogger.log(TAG,
                                    "waitPassThrough: VCC stable for ${observedAtMs - stableSinceMs}ms; " +
                                        "re-ringing doorbell (attempt $wakeDoorbellAttempts)")
                                wakeDoorbellLastAccepted = ringDoorbell()
                            }
                        } else {
                            vccReadySinceMs = null
                        }
                    } else {
                        statusNullReads++
                        vccReadySinceMs = null
                    }
                    nextPowerCheckAtMs = observedAtMs + ENERGY_HARVEST_POWER_CHECK_INTERVAL_MS
                }
                backoff.wait(pollCount.coerceAtMost(backoff.delaysMs.size - 1))
                pollCount++
            }
            @Suppress("UNREACHABLE_CODE") false
        }
        return PassThroughPollResult(
            ready = ready == true,
            elapsedMs = SystemClock.elapsedRealtime() - startMs,
            successfulReads = successfulReads,
            nullReads = nullReads,
            lastConfig1 = lastConfig1,
            lastReadFailure = lastConfigReadFailure,
            statusReads = statusReads,
            statusNullReads = statusNullReads,
            lastStatus0 = lastStatus0,
            wakeDoorbellAttempts = wakeDoorbellAttempts,
            wakeDoorbellLastAccepted = wakeDoorbellLastAccepted
        )
    }

    private fun isPassThroughReady(config1: Int): Boolean =
        (config1 and BIT_SRAM_ENABLED) != 0 &&
            (config1 and ARBITER_MODE_MASK) shr 2 == ARBITER_PASS_THROUGH

    private data class PassThroughPollResult(
        val ready: Boolean,
        val elapsedMs: Long,
        val successfulReads: Int,
        val nullReads: Int,
        val lastConfig1: Int?,
        val lastReadFailure: String?,
        val statusReads: Int,
        val statusNullReads: Int,
        val lastStatus0: Int?,
        val wakeDoorbellAttempts: Int,
        val wakeDoorbellLastAccepted: Boolean
    ) {
        fun summary(): String =
            "elapsed=${elapsedMs}ms, CONFIG_1=${lastConfig1?.let { "0x%02X".format(it) } ?: "unreadable"}, " +
                "reads=$successfulReads, nullReads=$nullReads, " +
                "STATUS0=${lastStatus0?.let { "0x%02X".format(it) } ?: "unreadable"}, " +
                "statusReads=$statusReads, statusNullReads=$statusNullReads, " +
                "wakeRing=${if (wakeDoorbellAttempts == 0) "not-attempted" else "$wakeDoorbellAttempts attempts, last=${if (wakeDoorbellLastAccepted) "accepted" else "failed"}"}, " +
                "lastReadFailure=${lastReadFailure ?: "none"}"
    }

    /**
     * Poll STATUS0 until PT_TRANSFER_DIR (bit 2) is set.
     * The lock has returned write ownership to the phone (Step 6 of the NXP protocol).
     * This is mandatory before the command write — skipping silently discards the command.
     */
    private suspend fun waitForTurn(timeoutMs: Long) {
        NfcDebugLogger.log(TAG, "waitForTurn: polling STATUS0 for PT_TRANSFER_DIR (timeout=${timeoutMs}ms)")
        val result = withTimeoutOrNull(timeoutMs) {
            var pollCount = 0
            while (true) {
                val status = readStatus0()
                NfcDebugLogger.log(TAG, "waitForTurn[$pollCount] status0=${status?.let { "0x%02X".format(it) } ?: "null"}")
                if (status != null && (status and BIT_PT_TRANSFER_DIR) != 0) {
                    NfcDebugLogger.log(TAG, "waitForTurn: PT_TRANSFER_DIR set")
                    return@withTimeoutOrNull true
                }
                backoff.wait(pollCount.coerceAtMost(backoff.delaysMs.size - 1))
                pollCount++
            }
            @Suppress("UNREACHABLE_CODE") true
        }
        if (result == null) {
            NfcDebugLogger.log(TAG, "waitForTurn: timed out after ${timeoutMs}ms")
            throw MailboxException.MailboxTimeout(timeoutMs)
        }
    }

    /**
     * Poll STATUS0 until SRAM_DATA_READY (bit 5) is set AND PT_TRANSFER_DIR (bit 2) is clear
     * (Step 4: lock has written a response and the buffer belongs to the phone).
     */
    private suspend fun waitForSramDataReady(timeoutMs: Long) {
        var consecutiveNullReads = 0
        var prevStatus: Int? = null
        val startMs = System.currentTimeMillis()

        val result = withTimeoutOrNull(timeoutMs) {
            var pollCount = 0
            while (true) {
                val status = readStatus0()
                NfcDebugLogger.log(TAG, "waitDataReady[$pollCount] status0=${status?.let { "0x%02X".format(it) } ?: "null"}")
                if (status != null) {
                    consecutiveNullReads = 0
                    if (prevStatus != null && status != prevStatus) {
                        NfcDebugLogger.log(TAG, "waitDataReady: status 0x${"%02X".format(prevStatus!!)} -> 0x${"%02X".format(status)}" +
                            " (+${System.currentTimeMillis() - startMs}ms)")
                    }
                    prevStatus = status
                    if ((status and BIT_SRAM_DATA_READY) != 0 && (status and BIT_PT_TRANSFER_DIR) == 0) {
                        return@withTimeoutOrNull true
                    }
                } else {
                    consecutiveNullReads++
                    if (consecutiveNullReads >= MAX_CONSECUTIVE_NULL_READS) {
                        // STATUS0 consistently unreadable — proceed to read SRAM regardless.
                        NfcDebugLogger.log(TAG, "waitDataReady: STATUS0 unreadable $consecutiveNullReads times — proceeding")
                        return@withTimeoutOrNull true
                    }
                }
                backoff.wait(pollCount.coerceAtMost(backoff.delaysMs.size - 1))
                pollCount++
            }
            @Suppress("UNREACHABLE_CODE") true
        }
        if (result == null) {
            NfcDebugLogger.log(TAG, "waitDataReady: timed out after ${timeoutMs}ms")
            throw MailboxException.MailboxTimeout(timeoutMs)
        }
    }

    // ── SRAM I/O ──────────────────────────────────────────────────────────────

    /**
     * Pad [frame] to [SRAM_BYTES] and write all 256 bytes via 4 x Write SRAM (0xD3) frames.
     *
     * Each frame writes 16 blocks (64 bytes). The 4th frame writes block 0x3F — the SRAM
     * terminator — signalling the lock that a complete message is ready to process.
     */
    private fun writeSramPadded(frame: ByteArray) {
        val padded = ByteArray(SRAM_BYTES)
        frame.copyInto(padded)
        for (frameIdx in 0 until WRITE_FRAMES) {
            val startBlock = frameIdx * BLOCKS_PER_FRAME
            writeSramFrame(startBlock, padded, startBlock * BLOCK_SIZE)
        }
    }

    private fun writeSramFrame(startBlock: Int, data: ByteArray, dataOffset: Int) {
        val payload = data.copyOfRange(dataOffset, dataOffset + BLOCKS_PER_FRAME * BLOCK_SIZE)
        val cmd = byteArrayOf(FLAGS_NON_ADDRESSED, CMD_WRITE_SRAM, IC_MFG_CODE_NXP,
            startBlock.toByte(), (BLOCKS_PER_FRAME - 1).toByte()) + payload
        try {
            val response = transceiveWithRetry(cmd, "WRITE_SRAM[0x${"%02X".format(startBlock)}]")
            val ok = response.isNotEmpty() && (response[0].toInt() and 0x01) == 0
            NfcDebugLogger.log(TAG, "writeSramFrame blk=0x${"%02X".format(startBlock)} ok=$ok resp=${response.toDebugHex()}")
            if (!ok) {
                val cmdOpt = byteArrayOf(FLAGS_WITH_OPTION, CMD_WRITE_SRAM, IC_MFG_CODE_NXP,
                    startBlock.toByte(), (BLOCKS_PER_FRAME - 1).toByte()) + payload
                val resp2 = transceiveWithRetry(cmdOpt, "WRITE_SRAM_OPT[0x${"%02X".format(startBlock)}]")
                val ok2 = resp2.isNotEmpty() && (resp2[0].toInt() and 0x01) == 0
                NfcDebugLogger.log(TAG, "writeSramFrame OPT resp=${resp2.toDebugHex()} ok=$ok2")
                if (!ok2) throw MailboxException.WriteError(
                    "WRITE_SRAM block 0x${"%02X".format(startBlock)}: ${resp2.toDebugHex()}")
            }
        } catch (e: TagLostException) {
            throw MailboxException.TagLost()
        } catch (e: CancellationException) {
            throw e
        } catch (me: MailboxException) {
            throw me
        } catch (e: Exception) {
            if (isTagHandleStale(e)) throw MailboxException.TagLost()
            throw MailboxException.WriteError(e.message ?: "transceive error")
        }
    }

    /**
     * Read all 64 SRAM blocks via 4 x Read SRAM (0xD2) frames of 16 blocks each.
     *
     * @return 256-byte SRAM contents.
     */
    private fun readSram(): ByteArray {
        val result = ByteArray(SRAM_BYTES)
        for (frameIdx in 0 until READ_FRAMES) {
            val startBlock = frameIdx * BLOCKS_PER_FRAME
            val dataOffset = startBlock * BLOCK_SIZE
            try {
                val cmd = byteArrayOf(FLAGS_NON_ADDRESSED, CMD_READ_SRAM, IC_MFG_CODE_NXP,
                    startBlock.toByte(), (BLOCKS_PER_FRAME - 1).toByte())
                val response = transceiveWithRetry(cmd, "READ_SRAM[0x${"%02X".format(startBlock)}]")
                NfcDebugLogger.log(TAG, "readSram blk=0x${"%02X".format(startBlock)} ${response.size}B")
                if (response.isEmpty() || (response[0].toInt() and 0x01) != 0) {
                    throw MailboxException.ReadError(
                        "READ_SRAM block 0x${"%02X".format(startBlock)}: ${response.toDebugHex()}")
                }
                val expectedSize = 1 + BLOCKS_PER_FRAME * BLOCK_SIZE
                if (response.size < expectedSize) throw MailboxException.ReadError(
                    "READ_SRAM block 0x${"%02X".format(startBlock)} too short: ${response.size}B (expected $expectedSize)")
                response.copyInto(result, destinationOffset = dataOffset,
                    startIndex = 1, endIndex = expectedSize)
            } catch (e: TagLostException) {
                throw MailboxException.TagLost()
            } catch (e: CancellationException) {
                throw e
            } catch (me: MailboxException) {
                throw me
            } catch (e: Exception) {
                if (isTagHandleStale(e)) throw MailboxException.TagLost()
                throw MailboxException.ReadError(e.message ?: "transceive error")
            }
        }
        return result
    }

    // ── Session register reads ────────────────────────────────────────────────

    /**
     * Read STATUS0 (byte 0 of block A0h) via Read Configuration (0xC0).
     * Uses [transceiveWithRetry] — polled very frequently during response polling.
     */
    private fun readStatus0(): Int? = readSessionRegisterByte(STATUS0_BLOCK, byteIndex = 0, useRetry = true)

    /** Read STATUS0 once during boot detection without multiplying each power-state poll by retries. */
    private fun readStatus0WithoutRetry(): Int? =
        readSessionRegisterByte(STATUS0_BLOCK, byteIndex = 0, useRetry = false)

    /**
     * Read CONFIG_1 (byte 1 of block A1h) via Read Configuration (0xC0).
     * Uses plain transceive — failures return null and the poll loop retries.
     */
    private fun readConfig1(): Int? = readSessionRegisterByte(CONFIG_BLOCK, byteIndex = 1, useRetry = false)

    /**
     * Read one byte from a session register block via Read Configuration (0xC0).
     *
     * Read Config frame: [FLAGS][C0][04][block][0x00] (1 block = 4 bytes payload).
     * Response: [flags_byte][byte0][byte1][byte2][byte3] — 5 bytes total.
     *
     * @param block     NFC block address (0xA0 for STATUS0, 0xA1 for CONFIG_1).
     * @param byteIndex Byte offset within the 4-byte block payload (0 or 1).
     * @param useRetry  `true` to use [transceiveWithRetry]; `false` for single attempt.
     */
    private fun readSessionRegisterByte(block: Int, byteIndex: Int, useRetry: Boolean): Int? {
        try {
            val cmd = byteArrayOf(FLAGS_NON_ADDRESSED, CMD_READ_CONFIG, IC_MFG_CODE_NXP,
                block.toByte(), 0x00)
            val response = if (useRetry) transceiveWithRetry(cmd, "READ_CONFIG[0x${"%02X".format(block)}]")
                           else nfcV.transceive(cmd)
            NfcDebugLogger.log(TAG, "readSessionReg blk=0x${"%02X".format(block)} resp=${response.toDebugHex()}")
            if (response.size < 1 + BLOCK_SIZE) {
                recordConfigReadError(block, "short-response:${response.toDebugHex().take(MAX_LOGGED_RESPONSE_HEX_CHARS)}")
                return null
            }
            if ((response[0].toInt() and 0x01) != 0) {
                recordConfigReadError(block, "tag-error:${response.toDebugHex().take(MAX_LOGGED_RESPONSE_HEX_CHARS)}")
                return null
            }
            return response[1 + byteIndex].toInt() and 0xFF
        } catch (e: TagLostException) {
            throw MailboxException.TagLost()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isTagHandleStale(e)) throw MailboxException.TagLost()
            recordConfigReadError(block, "${e.javaClass.simpleName}:${e.message ?: "no-message"}")
            return null
        }
    }

    private fun recordConfigReadError(block: Int, detail: String) {
        if (block == CONFIG_BLOCK) {
            lastConfigReadFailure = detail.take(MAX_LOGGED_ERROR_CHARS)
        }
    }

    // ── NfcV transceive wrapper ───────────────────────────────────────────────

    private fun transceiveWithRetry(cmd: ByteArray, commandName: String = "NfcV"): ByteArray {
        if (!NfcConfig.ENABLE_RETRY_FRAMEWORK) {
            val startMs = System.currentTimeMillis()
            val result = nfcV.transceive(cmd)
            return result
        }
        var lastException: IOException? = null
        for (attempt in 0 until NfcConfig.TRANSCEIVE_RETRY_COUNT) {
            try {
                val startMs = System.currentTimeMillis()
                val result = nfcV.transceive(cmd)
                val durationMs = System.currentTimeMillis() - startMs
                if (attempt > 0) {
                    NfcDebugLogger.log(TAG, "transceiveWithRetry [$commandName] RECOVERED on attempt ${attempt + 1}")
                    Log.d(TAG, "NFC transceive [$commandName] recovered on attempt ${attempt + 1}")
                }
                return result
            } catch (e: TagLostException) {
                throw e
            } catch (e: IOException) {
                lastException = e
                if (attempt < NfcConfig.TRANSCEIVE_RETRY_COUNT - 1) {
                    val backoffMs = NfcConfig.TRANSCEIVE_BACKOFF_DELAYS_MS.getOrElse(attempt) { 200L }
                    NfcDebugLogger.log(TAG, "transceiveWithRetry [$commandName] attempt ${attempt + 1} FAILED (${e.message}) — retry in ${backoffMs}ms")
                    Log.w(TAG, "NFC transceive retry [$commandName] attempt=${attempt + 1} error=${e.message}")
                    Thread.sleep(backoffMs)
                }
            }
        }
        throw lastException ?: IOException("$commandName failed after ${NfcConfig.TRANSCEIVE_RETRY_COUNT} attempts")
    }

    // ── Constants ─────────────────────────────────────────────────────────────

    companion object {
        private const val TAG = "Ntp53x2Mailbox"

        /** Total SRAM capacity in bytes (64 blocks x 4 bytes/block). */
        const val SRAM_BYTES = 256

        private const val BLOCK_SIZE = 4

        /** Blocks transmitted per 0xD3 / 0xD2 frame (16 blocks = 64 bytes payload). */
        private const val BLOCKS_PER_FRAME = 16

        /** 0xD3 Write SRAM frames needed for 256 bytes (64 blocks / 16 = 4). */
        private const val WRITE_FRAMES = 4

        /** 0xD2 Read SRAM frames needed for 256 bytes. */
        private const val READ_FRAMES = 4

        /** ISO 15693 flags: high data rate, non-addressed. */
        private const val FLAGS_NON_ADDRESSED: Byte = 0x02

        /** ISO 15693 flags with Option bit (0x40): retry for write-alike commands on timeout. */
        private const val FLAGS_WITH_OPTION: Byte = 0x42

        /** NXP IC manufacturer code — required in all NXP custom command frames. */
        private const val IC_MFG_CODE_NXP: Byte = 0x04

        // Standard ISO 15693 commands
        private const val CMD_WRITE_SINGLE_BLOCK: Byte = 0x21
        private const val GET_SYSTEM_INFO_CMD: Byte = 0x2B.toByte()

        // NXP custom commands (IC_MFG_CODE_NXP = 0x04 follows command byte)
        /** Read Configuration (0xC0): reads session registers. Always reachable in any mode. */
        private const val CMD_READ_CONFIG: Byte = 0xC0.toByte()

        /** Read SRAM (0xD2): reads from the SRAM mailbox. Pass-through mode only. */
        private const val CMD_READ_SRAM: Byte = 0xD2.toByte()

        /** Write SRAM (0xD3): writes to the SRAM mailbox. Pass-through mode only. */
        private const val CMD_WRITE_SRAM: Byte = 0xD3.toByte()

        // Session register block addresses (NFC-side; I2C addresses are 0x1000 higher — NOT used here)
        private const val STATUS0_BLOCK = 0xA0
        private const val CONFIG_BLOCK  = 0xA1

        // STATUS0 bit masks
        private const val BIT_NFC_FIELD_OK: Int    = 0x01
        private const val BIT_VCC_SUPPLY_OK: Int   = 0x02
        /** PT_TRANSFER_DIR: 1 = phone may write; 0 = lock's turn. */
        private const val BIT_PT_TRANSFER_DIR: Int = 0x04
        /** SRAM_DATA_READY: lock has written a complete response into SRAM. */
        private const val BIT_SRAM_DATA_READY: Int = 0x20

        // CONFIG_1 bit masks
        /** SRAM_ENABLED: 1 = SRAM mailbox exists this session. */
        private const val BIT_SRAM_ENABLED: Int  = 0x02
        /** Bits 3-2 of CONFIG_1 hold ARBITER_MODE. */
        private const val ARBITER_MODE_MASK: Int = 0x0C
        /** ARBITER_MODE = 10b (pass-through): (config1 & 0x0C) >> 2 == 2. */
        private const val ARBITER_PASS_THROUGH: Int = 2

        // Doorbell
        /** User memory block 0x20: the doorbell block. Writing it signals the lock. */
        private const val DOORBELL_BLOCK: Byte = 0x20
        /** Four-byte doorbell payload ("NOKE"), matching the integration guide example. */
        private val DOORBELL_PAYLOAD = byteArrayOf(0x4E, 0x4F, 0x4B, 0x45)

        // Timeouts
        private const val DOORBELL_WAIT_TIMEOUT_MS    = 2_000L
        private const val ENERGY_HARVEST_TIMEOUT_MS   = 6_000L
        private const val ENERGY_HARVEST_POWER_CHECK_INTERVAL_MS = 500L
        private const val MCU_POWER_STABILIZATION_MS = 1_000L
        private const val MAX_CONSECUTIVE_NULL_READS  = 5
        private const val MAX_LOGGED_RESPONSE_HEX_CHARS = 32
        private const val MAX_LOGGED_ERROR_CHARS = 120

        /**
         * Returns `true` when [e] was thrown because the [NfcV] handle was invalidated
         * by a subsequent foreground dispatch for the same tag (re-tap while in flight).
         * Callers must rethrow as [MailboxException.TagLost].
         */
        fun isTagHandleStale(e: Exception): Boolean {
            val msg = e.message?.lowercase() ?: return false
            return msg.contains("out of date")
                || msg.contains("not connected")
                || msg.contains("nfc service dead")
        }
    }
}
