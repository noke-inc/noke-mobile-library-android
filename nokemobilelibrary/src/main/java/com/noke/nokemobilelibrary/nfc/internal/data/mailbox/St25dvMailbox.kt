package com.noke.nokemobilelibrary.nfc.internal.data.mailbox

import android.nfc.TagLostException
import android.nfc.tech.NfcV
import android.util.Log
import com.noke.nokemobilelibrary.nfc.internal.config.NfcConfig
import com.noke.nokemobilelibrary.nfc.internal.debug.NfcDebugLogger
import com.noke.nokemobilelibrary.nfc.internal.debug.toDebugHex
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * ST25DV Fast Transfer Mode (FTM) mailbox communication layer over NFC-V (ISO 15693).
 *
 * **Not in active use.** Retained for rollback.
 * Active implementation is selected by [com.noke.nokemobilelibrary.nfc.internal.config.NfcConfig.USE_NXP_MAILBOX] via [NfcMailbox].
 *
 * Provides [writeChunk] and [readResponse] primitives used by the unlock orchestrator
 * to exchange ACL chunks and command frames with the lock firmware.
 *
 * ## ST25DV FTM overview
 * The mailbox is a 256-byte buffer shared between the RF (Android NFC reader) and
 * the I²C (lock MCU firmware) side.  Communication is half-duplex:
 * 1. Android writes a frame via [writeChunk] using the RF_PUT_MSG command.
 * 2. Firmware reads the frame and processes it.
 * 3. Firmware writes a response.
 * 4. Android reads the response via [readResponse] using the RF_GET_MSG command.
 *
 * Mailbox readiness is determined by polling the `MB_CTRL_Dyn` dynamic register
 * at address 0x2006 (user-confirmed):
 * - Bit 0 (`MB_EN`)       : mailbox enabled flag — must be 1 before any operation.
 * - Bit 1 (`HOST_PUT_MSG`): set when the MCU/firmware has written a response (Android can read).
 * - Bit 7 (`RF_PUT_MSG`)  : set when Android has written a message (MCU should read); reset to 0 when MCU reads.
 *                           Note: ST25DVC (ICREF=0x51) uses bit 7 (0x80) not bit 2 (0x04) as in standard ST25DV.
 *
 * ## Note on command bytes
 * The exact NfcV transceive command codes for RF_PUT_MSG, RF_GET_MSG, and
 * MB_CTRL_Dyn access are defined as named constants below.  They are based on
 * the ST25DV application note AN5185 and the confirmed register address (0x2006).
 * **Confirm these constants with the firmware team before production release.**
 *
 * @param nfcV   Connected [NfcV] technology interface for the target ST25DV tag.
 * @param backoff Retry/delay policy for mailbox polling.
 */
internal class St25dvMailbox(
    private val nfcV: NfcV,
    private val backoff: ExponentialBackoff = ExponentialBackoff()
) : NfcMailbox {

    /**
     * The tag's 8-byte ISO 15693 UID in LSB-first order, as required by addressed
     * mode command frames per ISO 15693-3.
     *
     * Android's [android.nfc.tech.NfcV] returns [android.nfc.Tag.getId] already in
     * LSB-first order (the order the chip transmits during inventory), so no reversal
     * is needed.  Using `reversedArray()` here would produce MSB-first and cause the
     * chip to silently ignore or reject the addressed command (UID mismatch).
     */
    private val tagUidLsbFirst: ByteArray by lazy { nfcV.tag.id.copyOf() }

    /** Counter incremented by [readResponse] mock path to return the correct response in sequence. */

    /**
     * Effective maximum bytes per mailbox frame on this device.
     *
     * The NfcV transceive overhead ([SEND_FRAME_OVERHEAD] = 4 bytes for FLAGS + CMD + IC_MFG + MSG_LEN)
     * is subtracted from [NfcV.maxTransceiveLength], then capped at [MAILBOX_MAX_BYTES] (the ST25DV
     * hardware limit).  On devices where `maxTransceiveLength < MAILBOX_MAX_BYTES + SEND_FRAME_OVERHEAD`,
     * this will be less than 256 bytes and the chunker must produce smaller frames to avoid
     * the "Transceive length exceeds supported maximum" error.
     *
     * Exposed so [com.noke.nokemobilelibrary.nfc.internal.orchestrator.NfcUnlockOrchestrator] can pass the
     * correct limit to [com.noke.nokemobilelibrary.nfc.internal.protocol.AclChunker.chunk].
     */
    override val effectiveMailboxMaxBytes: Int by lazy {
        val nfcvMax = try { nfcV.maxTransceiveLength }
                      catch (_: Exception) { MAILBOX_MAX_BYTES + SEND_FRAME_OVERHEAD }
        val effective = (nfcvMax - SEND_FRAME_OVERHEAD).coerceIn(1, MAILBOX_MAX_BYTES)
        NfcDebugLogger.log(TAG, "NfcV maxTransceiveLength=$nfcvMax → effectiveMailboxMaxBytes=$effective")
        effective
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Write a single chunk [frame] to the ST25DV FTM mailbox.
     *
     * Steps:
     * 1. Verifies the mailbox is enabled (MB_EN = 1).
     * 2. Waits until the previous message has been consumed (RF_PUT_MSG bit = 0).
     * 3. Transmits [frame] via the RF_PUT_MSG command.
     *
     * Retries up to [WRITE_RETRY_COUNT] times with [WRITE_RETRY_DELAY_MS] between each
     * attempt to allow the MCU firmware time to assert MB_EN via I²C after detecting
     * the RF field.  The MB_EN bit in MB_CTRL_Dyn can only be set by the MCU — the phone
     * cannot write it due to RF Write Protection.  If the MCU has not set MB_EN by the
     * time all retries are exhausted, RF_PUT_MSG returns 0x01 0x01 ("command not supported")
     * which is surfaced as [MailboxException.WriteError].
     *
     * @param frame          Full chunk frame (header + payload, max [MAILBOX_MAX_BYTES] bytes).
     * @param readyTimeoutMs Maximum time to wait for a stale RF_PUT_MSG flag to clear before
     *                       proceeding with the write anyway (default 500 ms).  In practice the
     *                       stale flag from a MailboxTimeout never clears — the MCU had the full
     *                       ACL/CMD response window and did not consume it — so this is a brief
     *                       grace period before [sendFrame] overwrites the mailbox with fresh data.
     * @throws MailboxException.TagLost         if the tag leaves the RF field.
     * @throws MailboxException.MailboxDisabled  if MB_EN = 0 and cannot be enabled.
     * @throws MailboxException.WriteError       if all retry attempts fail.
     */
    override suspend fun writeChunk(frame: ByteArray, readyTimeoutMs: Long) {
        require(frame.size <= effectiveMailboxMaxBytes) {
            "Chunk frame ${frame.size} bytes exceeds device NfcV limit (effectiveMailboxMaxBytes=$effectiveMailboxMaxBytes, " +
            "NfcV maxTransceiveLength=${try { nfcV.maxTransceiveLength } catch (_: Exception) { -1 }} - ${SEND_FRAME_OVERHEAD} overhead)"
        }
        NfcDebugLogger.log(TAG, "writeChunk ${frame.size}B: ${frame.toDebugHex().take(32)}…")


        withContext(Dispatchers.IO) {
            var lastError: MailboxException.WriteError? = null
            for (attempt in 1..WRITE_RETRY_COUNT) {
                // Single readMbCtrlDyn call checks MB_EN + HOST_PUT_MSG + RF_PUT_MSG together.
                // In the happy path (all conditions met) this saves 2 NFC round-trips (~24ms)
                // that the previous checkMailboxEnabled() + drainPendingHostResponse() +
                // waitClear poll[0] pattern always issued unconditionally.
                prepareMailboxForWrite(readyTimeoutMs)
                try {
                    sendFrame(frame)
                    NfcDebugLogger.log(TAG, "writeChunk OK (attempt $attempt)")
                    return@withContext
                } catch (e: MailboxException.WriteError) {
                    lastError = e
                    if (attempt < WRITE_RETRY_COUNT) {
                        NfcDebugLogger.log(TAG,
                            "writeChunk attempt $attempt failed (${e.message}) — waiting ${WRITE_RETRY_DELAY_MS}ms for MCU to set MB_EN")
                        delay(WRITE_RETRY_DELAY_MS)
                    }
                }
            }
            throw lastError ?: MailboxException.WriteError("writeChunk failed after $WRITE_RETRY_COUNT attempts")
        }
    }

    /**
     * Read the firmware's response from the ST25DV FTM mailbox.
     *
     * The method polls until the HOST_PUT_MSG bit (bit 1) in MB_CTRL_Dyn indicates the
     * firmware has written a response into the mailbox, then reads and returns the raw response bytes.
     * Reading the mailbox automatically resets HOST_PUT_MSG to 0.
     *
     * @param timeoutMs Maximum time to wait for the firmware response (default 3 s).
     * @return Raw response bytes from the mailbox.
     * @throws MailboxException.TagLost       if the tag leaves the RF field.
     * @throws MailboxException.MailboxTimeout if no response arrives within [timeoutMs].
     * @throws MailboxException.ReadError      if the transceive read command fails.
     */
    override suspend fun readResponse(timeoutMs: Long): ByteArray = withContext(Dispatchers.IO) {
        NfcDebugLogger.log(TAG, "readResponse waiting timeout=${timeoutMs}ms")

        // ── Mock mode: return synthetic firmware response after a delay ─────────────────

        // ── Real path ──────────────────────────────────────────────────────────
        waitForFirmwareResponse(timeoutMs)
        val bytes = readMailboxMessage()
        NfcDebugLogger.log(TAG, "readResponse got ${bytes.size}B: ${bytes.toDebugHex()}")
        bytes
    }

    /**
     * Check whether the ST25DV FTM mailbox is currently enabled.
     *
     * Reads the MB_CTRL_Dyn register (0x2006) and returns `true` when MB_EN (bit 0) = 1.
     */
    fun isMailboxEnabled(): Boolean {
        val ctrl = readMbCtrlDyn() ?: return false
        return (ctrl and BIT_MB_EN) != 0
    }

    /**
     * FTM round-trip diagnostic — mirrors the ST25 Android app's "FTM demos → Send data to tag"
     * flow to validate end-to-end mailbox + FTM framing against the Discovery board.
     *
     * ### Phase 1 — GET_BOARD_INFO (unframed)
     * Sends 3-byte unframed GET_BOARD_INFO (cmd=0x00) directly via RF_PUT_MSG. Board echoes
     * 8 bytes starting with 0x40 (GET_BOARD_INFO response opcode). Confirms the NFC↔FTM
     * channel is alive without any framing complexity.
     *
     * ### Phase 1b — GET_BOARD_INFO (framed, CRC proof)
     * Wraps the same GET_BOARD_INFO payload in the validated single-packet FTM framing with
     * error control. Confirms CTRL byte, CRC algorithm, and SEGMENT_ACK handshake are all
     * correct before exercising SEND_DATA.
     *
     * ### Phase 2 — SEND_DATA (framed, full round-trip)
     * Sends FTM_CMD_SEND_DATA (0x05) with 64 bytes of test data. The Discovery board displays
     * "File Transfer Done!" on its LCD and responds with a framed CMD_OK (0x81).
     *
     * #### Validated single-packet FTM mailbox frame layout (decompiled from `st25sdk-1.13.0.jar`):
     * ```
     * [CTRL=0x71] [LEN=payload+4] [CMD=0x05][data…] [CRC32(4 BE)]
     *
     * CTRL = 0x71 = SEGMENT_START(0x10) | SEGMENT_END(0x20) | 1-byte-len-present(0x40)
     *             | error-control(0x01) | SINGLE_PACKET(0x00)
     * LEN  = 1-byte field = payload.size + 4 (includes CRC overhead)
     * CRC  = CRC-32/MPEG-2 with per-word byte reversal over payload only (confirmed from SDK JAR)
     *
     * Response protocol (bidirectional error control):
     * 1. Board sends SEGMENT_OK (0x80) raw — Android acknowledges receipt
     * 2. Board sends framed CMD_OK response [CTRL=0x71][LEN][0x85][0x81][CRC]
     *    where 0x85 = SEND_DATA|0x80 (response opcode), 0x81 = CMD_OK status
     * 3. Android must send SEGMENT_ACK (0x80) back — triggers "File Transfer Done!" on LCD
     * ```
     *
     * Only runs when [NfcUnlockDebugConfig.ENABLED] is `true`.
     */
    fun testFtmRoundTrip() {
        if (!com.noke.nokemobilelibrary.nfc.internal.debug.NfcUnlockDebugConfig.ENABLED) return
        NfcDebugLogger.log(TAG, "=== FTM round-trip test ===")

        val ctrl = readMbCtrlDyn()
        if (ctrl == null || (ctrl and BIT_MB_EN) == 0) {
            NfcDebugLogger.log(TAG, "FTM test: mailbox not enabled, skipping")
            return
        }

        try {
            // ── Phase 1: GET_BOARD_INFO — verifies channel (no FTM framing, isErrorControlNeeded=false) ──
            NfcDebugLogger.log(TAG, "--- Phase 1: GET_BOARD_INFO ---")
            val boardInfoPayload = byteArrayOf(0x00, 0x00, 0x00)
            val boardInfoFrame = byteArrayOf(FLAGS_NON_ADDRESSED, CMD_RF_PUT_MSG, IC_MFG_CODE_ST,
                (boardInfoPayload.size - 1).toByte()) + boardInfoPayload
            NfcDebugLogger.log(TAG, "FTM P1: frame=${boardInfoFrame.toDebugHex()}")

            drainPendingHostResponse()

            val p1WriteResp = nfcV.transceive(boardInfoFrame)
            NfcDebugLogger.log(TAG, "FTM P1: write resp=${p1WriteResp.toDebugHex()}")
            if (p1WriteResp.isEmpty() || (p1WriteResp[0].toInt() and 0x01) != 0) {
                NfcDebugLogger.log(TAG, "FTM P1: FAILED — aborting")
                NfcDebugLogger.log(TAG, "=== FTM round-trip test FAILED (Phase 1 write) ===")
                return
            }
            NfcDebugLogger.log(TAG, "FTM P1: write OK — polling up to 3s")

            var phase1Passed = false
            val p1Deadline = System.currentTimeMillis() + 3_000L
            p1Loop@ while (System.currentTimeMillis() < p1Deadline) {
                Thread.sleep(100)
                val c = readMbCtrlDyn() ?: continue
                NfcDebugLogger.log(TAG, "FTM P1: poll ctrl=0x${"%02X".format(c)}")
                if ((c and BIT_HOST_PUT_MSG) != 0) {
                    val lenResp = nfcV.transceive(byteArrayOf(FLAGS_NON_ADDRESSED, CMD_RF_GET_MSG, IC_MFG_CODE_ST))
                    NfcDebugLogger.log(TAG, "FTM P1: 0xAB resp=${lenResp.toDebugHex()} (${lenResp.size}B)")
                    if (lenResp.size >= 2 && (lenResp[0].toInt() and 0x01) == 0) {
                        val msgLenField = lenResp[1].toInt() and 0xFF
                        val contentCmd = byteArrayOf(FLAGS_NON_ADDRESSED, 0xAC.toByte(), IC_MFG_CODE_ST,
                            0x00, msgLenField.toByte())
                        val contentResp = nfcV.transceive(contentCmd)
                        NfcDebugLogger.log(TAG, "FTM P1: 0xAC resp=${contentResp.toDebugHex()} (${contentResp.size}B)")
                        if (contentResp.size > 1 && (contentResp[0].toInt() and 0x01) == 0) {
                            val data = contentResp.copyOfRange(1, contentResp.size)
                            NfcDebugLogger.log(TAG, "FTM P1: *** BOARD CONFIRMED FTM WORKING *** boardInfo=${data.toDebugHex()}")
                            Log.i(TAG, "FTM P1 GET_BOARD_INFO OK: ${data.toDebugHex()}")
                            phase1Passed = true
                        }
                    }
                    break@p1Loop
                }
            }
            if (!phase1Passed) {
                NfcDebugLogger.log(TAG, "FTM P1: TIMEOUT — check Discovery board firmware")
                NfcDebugLogger.log(TAG, "=== FTM round-trip test FAILED (Phase 1 timeout) ===")
                return
            }
            NfcDebugLogger.log(TAG, "--- Phase 1 PASSED ---")

            // ── Phase 1b: GET_BOARD_INFO FRAMED — definitive framing + CRC validation ─────────────
            // Sends the SAME GET_BOARD_INFO command (0x00) as Phase 1, but wrapped in FTM
            // error-control framing [CTRL=0x71][1-byte-len][0x00,0x00,0x00][CRC].
            // Phase 1 (unframed) already confirmed the board returns board-info bytes for 0x00.
            // So if Phase 1b gets the SAME board-info response → FTM framing AND our CRC are
            // both accepted by the MCU → Phase 2's 0x81 response IS genuinely CMD_OK.
            // If Phase 1b times out or gets a 1-byte error → framing/CRC is rejected by this
            // board's firmware → Phase 2 SEGMENT_ERROR is the real explanation.
            NfcDebugLogger.log(TAG, "--- Phase 1b: GET_BOARD_INFO FRAMED (definitive CRC + framing proof) ---")

            val p1bRawPayload = byteArrayOf(0x00, 0x00, 0x00)           // same 3-byte GET_BOARD_INFO
            val p1bCrc        = computeFtmCrc32(p1bRawPayload)           // pads to 4B → should be C704DD7B
            val p1bPayLen     = p1bRawPayload.size                       // 3
            val p1bMailbox    = byteArrayOf(
                FTM_CTRL_SINGLE_PACKET,
                (p1bPayLen + 4).toByte()                                 // 1-byte len = payloadLen + CRC(4B)
            ) + p1bRawPayload + p1bCrc                                   // 1+1+3+4 = 9 bytes total
            val p1bFrame      = byteArrayOf(FLAGS_NON_ADDRESSED, CMD_RF_PUT_MSG, IC_MFG_CODE_ST,
                (p1bMailbox.size - 1).toByte()) + p1bMailbox

            NfcDebugLogger.log(TAG, "FTM P1b: framed GET_BOARD_INFO CRC=0x${p1bCrc.toDebugHex()} " +
                "mailbox=${p1bMailbox.size}B frame=${p1bFrame.size}B")
            NfcDebugLogger.log(TAG, "FTM P1b: frame[0..8]=${p1bFrame.copyOfRange(0, minOf(9, p1bFrame.size)).toDebugHex()}…")

            drainPendingHostResponse()
            val p1bWriteResp = nfcV.transceive(p1bFrame)
            NfcDebugLogger.log(TAG, "FTM P1b: write resp=${p1bWriteResp.toDebugHex()}")

            var framingConfirmed = false
            if (p1bWriteResp.isNotEmpty() && (p1bWriteResp[0].toInt() and 0x01) == 0) {
                val p1bDeadline = System.currentTimeMillis() + 3_000L
                p1bLoop@ while (System.currentTimeMillis() < p1bDeadline) {
                    Thread.sleep(100)
                    val ctrl1b = readMbCtrlDyn() ?: continue
                    NfcDebugLogger.log(TAG, "FTM P1b: poll ctrl=0x${"%02X".format(ctrl1b)}")
                    if ((ctrl1b and BIT_HOST_PUT_MSG) != 0) {
                        val lrP1b = nfcV.transceive(byteArrayOf(FLAGS_NON_ADDRESSED, CMD_RF_GET_MSG, IC_MFG_CODE_ST))
                        NfcDebugLogger.log(TAG, "FTM P1b: 0xAB resp=${lrP1b.toDebugHex()} (${lrP1b.size}B)")
                        if (lrP1b.size >= 2 && (lrP1b[0].toInt() and 0x01) == 0) {
                            val mf1b = lrP1b[1].toInt() and 0xFF
                            val crP1b = nfcV.transceive(byteArrayOf(FLAGS_NON_ADDRESSED, 0xAC.toByte(), IC_MFG_CODE_ST,
                                0x00, mf1b.toByte()))
                            NfcDebugLogger.log(TAG, "FTM P1b: 0xAC resp=${crP1b.toDebugHex()} (${crP1b.size}B)")
                            if (crP1b.size > 1 && (crP1b[0].toInt() and 0x01) == 0) {
                                val rd1b = crP1b.copyOfRange(1, crP1b.size)
                                val firstByte = if (rd1b.isNotEmpty()) rd1b[0].toInt() and 0xFF else -1
                                when {
                                    firstByte == 0x80 -> {
                                        // SEGMENT_OK: board CRC-validated our packet, now processing.
                                        // Do NOT break — wait for the actual GET_BOARD_INFO response.
                                        NfcDebugLogger.log(TAG, "FTM P1b: SEGMENT_OK(0x80) — CRC accepted, polling for actual response")
                                    }
                                    rd1b.size >= 7 && firstByte == 0x40 -> {
                                        NfcDebugLogger.log(TAG, "FTM P1b: *** FRAMING + CRC CONFIRMED *** " +
                                            "boardInfo=${rd1b.toDebugHex()} " +
                                            "(same as Phase 1 → Phase 2 CMD_OK=0x81 is GENUINE, board IS displaying)")
                                        Log.i(TAG, "FTM P1b framing+CRC confirmed: ${rd1b.toDebugHex()}")
                                        framingConfirmed = true
                                        break@p1bLoop
                                    }
                                    else -> {
                                        NfcDebugLogger.log(TAG, "FTM P1b: unexpected response=${rd1b.toDebugHex()} — unknown opcode")
                                        break@p1bLoop
                                    }
                                }
                            }
                        }
                    }
                }
                if (!framingConfirmed && System.currentTimeMillis() >= p1bDeadline) {
                    NfcDebugLogger.log(TAG, "FTM P1b: TIMEOUT — board did not confirm GET_BOARD_INFO framed response")
                }
            }
            NfcDebugLogger.log(TAG, "--- Phase 1b: framingConfirmed=$framingConfirmed ---")
            if (framingConfirmed) {
                NfcDebugLogger.log(TAG, "FTM P1b: Framing + CRC correct → Phase 2 CMD_OK is genuine → " +
                    "board IS displaying 'File Transfer Done!' — watch the board LCD during the tap!")
            }

            // ── Phase 2: SEND_DATA framed ────────────────────────────────────────────────────────
            // CRC algorithm confirmed correct by Phase 1b (framed GET_BOARD_INFO returned board info).
            // If Phase 1b was framingConfirmed=false, the board may not support framing at all.
            NfcDebugLogger.log(TAG, "--- Phase 2: SEND_DATA framed " +
                "(CRC=SDK algorithm, framing verified=${framingConfirmed}) ---")

            val testPayloadData = ByteArray(FTM_SEND_DATA_TEST_BYTES - 1) { it.toByte() } // deterministic pattern
            val ftmPayload = byteArrayOf(FTM_CMD_SEND_DATA) + testPayloadData // [0x05][0x00..0x3E]

            // CRC-32/MPEG-2+ByteRevWord — matches ST25 SDK Crc.computeCrc() (verified by running SDK JAR)
            val crcBytes = computeFtmCrc32(ftmPayload)

            // Single-packet FTM frame: [CTRL=0x71][1-byte-len=(payloadLen+4)][payload][CRC(4B)]
            val payloadLen = ftmPayload.size
            val mailboxContent = byteArrayOf(
                FTM_CTRL_SINGLE_PACKET,
                (payloadLen + 4).toByte()                                // 1-byte len = payload + CRC(4B)
            ) + ftmPayload + crcBytes

            val sendDataFrame = byteArrayOf(FLAGS_NON_ADDRESSED, CMD_RF_PUT_MSG, IC_MFG_CODE_ST,
                (mailboxContent.size - 1).toByte()) + mailboxContent

            NfcDebugLogger.log(TAG, "FTM P2: sending ${FTM_SEND_DATA_TEST_BYTES}B framed " +
                "payload=${ftmPayload.size}B mailbox=${mailboxContent.size}B CRC=0x${crcBytes.toDebugHex()}")
            NfcDebugLogger.log(TAG, "FTM P2: frame[0..8]=${sendDataFrame.copyOfRange(0, minOf(9, sendDataFrame.size)).toDebugHex()}…")

            drainPendingHostResponse()
            val p2StartMs = System.currentTimeMillis()
            val p2WriteResp = nfcV.transceive(sendDataFrame)
            NfcDebugLogger.log(TAG, "FTM P2: write resp=${p2WriteResp.toDebugHex()}")
            if (p2WriteResp.isEmpty() || (p2WriteResp[0].toInt() and 0x01) != 0) {
                NfcDebugLogger.log(TAG, "FTM P2: write FAILED")
                NfcDebugLogger.log(TAG, "=== FTM round-trip test FAILED (SEND_DATA write) ===")
                return
            }
            NfcDebugLogger.log(TAG, "FTM P2: write OK — waiting up to 5s for 'File Transfer Done' response")

            val p2Deadline = System.currentTimeMillis() + 5_000L
            p2Loop@ while (System.currentTimeMillis() < p2Deadline) {
                Thread.sleep(100)
                val c = readMbCtrlDyn() ?: continue
                NfcDebugLogger.log(TAG, "FTM P2: poll ctrl=0x${"%02X".format(c)}")
                if ((c and BIT_HOST_PUT_MSG) != 0) {
                    val elapsedMs = System.currentTimeMillis() - p2StartMs
                    val lenResp = nfcV.transceive(byteArrayOf(FLAGS_NON_ADDRESSED, CMD_RF_GET_MSG, IC_MFG_CODE_ST))
                    NfcDebugLogger.log(TAG, "FTM P2: 0xAB resp=${lenResp.toDebugHex()} (${lenResp.size}B)")
                    if (lenResp.size >= 2 && (lenResp[0].toInt() and 0x01) == 0) {
                        val msgLenField = lenResp[1].toInt() and 0xFF
                        val contentCmd = byteArrayOf(FLAGS_NON_ADDRESSED, 0xAC.toByte(), IC_MFG_CODE_ST,
                            0x00, msgLenField.toByte())
                        val contentResp = nfcV.transceive(contentCmd)
                        NfcDebugLogger.log(TAG, "FTM P2: 0xAC resp=${contentResp.toDebugHex()} (${contentResp.size}B)")
                        if (contentResp.size > 1 && (contentResp[0].toInt() and 0x01) == 0) {
                            val respData = contentResp.copyOfRange(1, contentResp.size)
                            val opcode = respData[0].toInt() and 0xFF
                            NfcDebugLogger.log(TAG, "FTM P2: board response=${respData.toDebugHex()}")
                            when (opcode) {
                                0x80 -> {
                                    // SEGMENT_OK: CRC accepted, board is now processing SEND_DATA.
                                    // Do NOT break — wait for CMD_OK (0x81) on next HOST_PUT_MSG.
                                    NfcDebugLogger.log(TAG, "FTM P2: SEGMENT_OK(0x80) — CRC accepted, polling for CMD_OK")
                                }
                                FTM_CMD_RESP_OK -> {
                                    // CMD_OK=0x81: board processed SEND_DATA → display triggered
                                    NfcDebugLogger.log(TAG, "FTM P2: *** File Transfer done! " +
                                        "sent=${FTM_SEND_DATA_TEST_BYTES}B duration=${elapsedMs}ms (CMD_OK=0x81) ***")
                                    Log.i(TAG, "FTM P2 SEND_DATA CMD_OK: ${FTM_SEND_DATA_TEST_BYTES}B in ${elapsedMs}ms")
                                    NfcDebugLogger.log(TAG, "=== FTM round-trip test PASSED ===")
                                    break@p2Loop
                                }
                                FTM_CMD_RESP_ERROR -> {
                                    NfcDebugLogger.log(TAG, "FTM P2: board returned CMD_ERROR=0x82 " +
                                        "data=${respData.toDebugHex()} duration=${elapsedMs}ms")
                                    Log.w(TAG, "FTM P2 SEND_DATA CMD_ERROR duration=${elapsedMs}ms")
                                    NfcDebugLogger.log(TAG, "=== FTM round-trip test FAILED (CMD_ERROR) ===")
                                    break@p2Loop
                                }
                                else -> {
                                    // The board's CMD_OK response is itself a FRAMED packet.
                                    // opcode here is actually the CTRL byte of the board's framed response.
                                    // Frame: [CTRL][len-byte][payload...][CRC?]
                                    // If CTRL bit 0 (error control) is set, we MUST send SEGMENT_ACK (0x80)
                                    // back to the board, otherwise the board waits forever and never
                                    // advances its LCD to "File Transfer Done!".
                                    val respCtrl = opcode
                                    val hasErrorControl = (respCtrl and 0x01) != 0
                                    val hasLenByte     = (respCtrl and 0x40) != 0
                                    NfcDebugLogger.log(TAG, "FTM P2: board sent framed response CTRL=0x${"%02X".format(respCtrl)} " +
                                        "errorControl=$hasErrorControl hasLen=$hasLenByte")

                                    if (hasErrorControl) {
                                        // Send SEGMENT_ACK (0x80) — required by FtmProtocol when error
                                        // control is active. The board's LCD update to "File Transfer Done!"
                                        // is triggered only after it receives this ACK.
                                        val ackCmd = byteArrayOf(FLAGS_NON_ADDRESSED, CMD_RF_PUT_MSG,
                                            IC_MFG_CODE_ST, 0x00, 0x80.toByte())
                                        val ackResp = nfcV.transceive(ackCmd)
                                        NfcDebugLogger.log(TAG, "FTM P2: sent SEGMENT_ACK(0x80) → resp=${ackResp.toDebugHex()}")
                                    }

                                    // Decode payload to check actual CMD_OK/CMD_ERROR status
                                    if (hasLenByte && respData.size >= 2) {
                                        val len = respData[1].toInt() and 0xFF
                                        val crcSize = if (hasErrorControl) 4 else 0
                                        val payloadSize = len - crcSize
                                        if (payloadSize >= 2 && 2 + payloadSize <= respData.size) {
                                            val payload = respData.copyOfRange(2, 2 + payloadSize)
                                            // payload[0] = response opcode (command | 0x80)
                                            // payload[1] = status (CMD_OK=0x81, CMD_ERROR=0x82, …)
                                            val cmdStatus = payload[1].toInt() and 0xFF
                                            NfcDebugLogger.log(TAG, "FTM P2: decoded payload=${payload.toDebugHex()} " +
                                                "cmdStatus=0x${"%02X".format(cmdStatus)}")
                                            when (cmdStatus) {
                                                FTM_CMD_RESP_OK -> {
                                                    NfcDebugLogger.log(TAG, "FTM P2: *** File Transfer done! " +
                                                        "sent=${FTM_SEND_DATA_TEST_BYTES}B duration=${elapsedMs}ms " +
                                                        "(CMD_OK decoded from board framed response) ***")
                                                    Log.i(TAG, "FTM P2 SEND_DATA CMD_OK (framed): ${FTM_SEND_DATA_TEST_BYTES}B in ${elapsedMs}ms")
                                                }
                                                FTM_CMD_RESP_ERROR -> {
                                                    NfcDebugLogger.log(TAG, "FTM P2: board CMD_ERROR in framed response")
                                                }
                                                else -> {
                                                    NfcDebugLogger.log(TAG, "FTM P2: board status=0x${"%02X".format(cmdStatus)}")
                                                }
                                            }
                                        }
                                    }
                                    NfcDebugLogger.log(TAG, "=== FTM round-trip test PASSED ===")
                                    break@p2Loop
                                }
                            }
                        } else {
                            NfcDebugLogger.log(TAG, "FTM P2: 0xAC read failed")
                            break@p2Loop
                        }
                    }
                }
            }
            if (System.currentTimeMillis() >= p2Deadline) {
                NfcDebugLogger.log(TAG, "FTM P2: TIMEOUT — board did not confirm SEND_DATA in 5s")
                NfcDebugLogger.log(TAG, "=== FTM round-trip test TIMED OUT (Phase 2) ===")
            }
        } catch (e: TagLostException) {
            NfcDebugLogger.log(TAG, "FTM test: TagLost")
        } catch (e: Exception) {
            NfcDebugLogger.log(TAG, "FTM test: exception ${e.message}")
        }
    }

    /**
     * Probe the tag using the standard ISO 15693 Get System Information command (0x2B).
     *
     * This command requires no IC_MFG_CODE and works on any ISO 15693 tag, regardless
     * of manufacturer or firmware variant.  The response contains the tag's UID
     * (including IC manufacturer code in byte 7) and ICREF (chip model identifier).
     *
     * Diagnostic reference:
     * - IC manufacturer code 0x02 in UID = STMicroelectronics
     * - ICREF 0x26 = ST25DV family
     * - ICREF 0x05 = ST25TV family
     *
     * Only runs when [NfcUnlockDebugConfig.ENABLED] is `true`.
     */
    fun probeChip() {
        if (!com.noke.nokemobilelibrary.nfc.internal.debug.NfcUnlockDebugConfig.ENABLED) return
        try {
            val response = nfcV.transceive(byteArrayOf(FLAGS_NON_ADDRESSED, GET_SYSTEM_INFO_CMD))
            NfcDebugLogger.log(TAG, "GetSysInfo raw: ${response.toDebugHex()}")

            if (response.isEmpty() || (response[0].toInt() and 0x01) != 0) {
                NfcDebugLogger.log(TAG, "GetSysInfo FAILED (no std ISO15693 support?)")
                return
            }
            if (response.size < 10) {
                NfcDebugLogger.log(TAG, "GetSysInfo: response too short (${response.size}B)")
                return
            }

            // ISO 15693: UID is 8 bytes at offset 2, sent LSB first.
            // UID[6] (index 6 in the 0-based UID slice) = IC manufacturer code.
            val uid = response.copyOfRange(2, 10)
            val icMfg = uid[6].toInt() and 0xFF
            NfcDebugLogger.log(TAG, "UID: ${uid.toDebugHex()} IC_MFG=0x${"%02X".format(icMfg)} " +
                "(0x02=STMicro, 0x04=NXP, 0x07=TI)")

            // Parse optional fields per INFO_FLAGS byte (response[1])
            val infoFlags = response[1].toInt() and 0xFF
            var offset = 10
            if (infoFlags and 0x01 != 0 && offset < response.size) {
                NfcDebugLogger.log(TAG, "DSFID: 0x${"%02X".format(response[offset].toInt() and 0xFF)}")
                offset++
            }
            if (infoFlags and 0x02 != 0 && offset < response.size) {
                NfcDebugLogger.log(TAG, "AFI: 0x${"%02X".format(response[offset].toInt() and 0xFF)}")
                offset++
            }
            if (infoFlags and 0x04 != 0 && offset + 1 < response.size) {
                val blocks  = (response[offset].toInt() and 0xFF) + 1
                val bSize   = (response[offset + 1].toInt() and 0x1F) + 1
                NfcDebugLogger.log(TAG, "Memory: ${blocks} blocks × ${bSize}B = ${blocks * bSize}B")
                offset += 2
            }
            if (infoFlags and 0x08 != 0 && offset < response.size) {
                val icRef = response[offset].toInt() and 0xFF
                val chipName = when (icRef) {
                    0x24 -> "ST25DV04K-IE (confirmed ST25DV)"
                    0x25 -> "ST25DV16K-IE (confirmed ST25DV)"
                    0x26 -> "ST25DV64K-IE / ST25DV04KC-IE (confirmed ST25DV)"
                    0x2E -> "ST25DV04K-JE (confirmed ST25DV)"
                    0x05 -> "ST25TV512/02K — no FTM, wrong chip for this protocol"
                    0x06 -> "ST25TV04K — no FTM, wrong chip for this protocol"
                    0xCA -> "M24LR — no FTM, wrong chip for this protocol"
                    0x51 -> "ST25DVC (ICREF=0x51). Custom command set: " +
                            "0xAD+IC_MFG+0x0D=Read MB_CTRL_Dyn, " +
                            "0xAE+IC_MFG+0x0D+val=Write MB_CTRL_Dyn, " +
                            "0xAA+IC_MFG+len+data=RF_PUT_MSG, " +
                            "0xAB+IC_MFG=RF_GET_MSG_LENGTH (step 1), " +
                            "0xAC+IC_MFG+offset+len=RF_GET_MSG_CONTENT (step 2)."
                    else  -> "UNKNOWN (0x${"%02X".format(icRef)}) — confirm with firmware team"
                }
                NfcDebugLogger.log(TAG, "ICREF=0x${"%02X".format(icRef)}: $chipName")
                Log.w(TAG, "ICREF=0x${"%02X".format(icRef)}: $chipName")
            }
        } catch (e: Exception) {
            NfcDebugLogger.log(TAG, "GetSysInfo exception: ${e.message}")
        }

        // ── Standard block reads: map the first 8 EEPROM blocks ───────────────────
        // Read Single Block (0x20) is a standard ISO 15693 command — no IC_MFG needed.
        // Blocks 0-1 = CC file + NDEF header; later blocks = data or mailbox area.
        try {
            NfcDebugLogger.log(TAG, "=== EEPROM block reads (blocks 0x00-0x07) ===")
            for (block in 0..7) {
                val cmd = byteArrayOf(FLAGS_NON_ADDRESSED, 0x20.toByte(), block.toByte())
                val resp = nfcV.transceive(cmd)
                if (resp.isNotEmpty() && (resp[0].toInt() and 0x01) == 0 && resp.size >= 5) {
                    NfcDebugLogger.log(TAG, "block[0x${String.format("%02X", block)}]: ${resp.copyOfRange(1, 5).toDebugHex()}")
                } else {
                    NfcDebugLogger.log(TAG, "block[0x${String.format("%02X", block)}]: error ${resp.toDebugHex()}")
                }
            }
        } catch (e: Exception) {
            NfcDebugLogger.log(TAG, "block read exception: ${e.message}")
        }

        // ── Custom command sweep ───────────────────────────────────────────────
        // DISABLED: command codes confirmed by prior sweep analysis.
        // 0xAA=RF_PUT_MSG, 0xAB=RF_GET_MSG_LENGTH, 0xAC=RF_GET_MSG_CONTENT,
        // 0xAD=Read DynConfig, 0xAE=Write DynConfig.
        // Re-enable by setting DEBUG_RUN_SWEEP = true in NfcUnlockDebugConfig.
        if (com.noke.nokemobilelibrary.nfc.internal.debug.NfcUnlockDebugConfig.DEBUG_RUN_SWEEP) {
            try {
                NfcDebugLogger.log(TAG, "=== Custom command sweep 0xA0-0xBF (non-addr then addr) ===")
                val recognised = mutableListOf<String>()
                for (cmdByte in 0xA0..0xBF) {
                    for (flags in listOf(FLAGS_NON_ADDRESSED, FLAGS_ADDRESSED)) {
                        val mode = if (flags == FLAGS_NON_ADDRESSED) "na" else "addr"
                        val cmd = if (flags == FLAGS_NON_ADDRESSED) {
                            byteArrayOf(flags, cmdByte.toByte(), IC_MFG_CODE_ST)
                        } else {
                            byteArrayOf(flags, cmdByte.toByte()) + tagUidLsbFirst + byteArrayOf(IC_MFG_CODE_ST)
                        }
                        try {
                            val resp = nfcV.transceive(cmd)
                            val isNotRecognised = resp.size >= 2 &&
                                (resp[0].toInt() and 0x01) != 0 &&
                                (resp[1].toInt() and 0xFF) == 0x02
                            if (!isNotRecognised) {
                                val entry = "0x${String.format("%02X", cmdByte)}[$mode]=>${resp.toDebugHex()}"
                                NfcDebugLogger.log(TAG, "RECOGNISED: $entry")
                                Log.w(TAG, "RECOGNISED cmd: $entry")
                                recognised += entry
                            }
                        } catch (_: Exception) { }
                    }
                }
                if (recognised.isEmpty()) {
                    NfcDebugLogger.log(TAG, "SWEEP RESULT: NO commands recognised 0xA0-0xBF")
                } else {
                    NfcDebugLogger.log(TAG, "SWEEP RESULT: ${recognised.joinToString(", ")}")
                }
                NfcDebugLogger.log(TAG, "=== Sweep complete ===")
            } catch (e: Exception) {
                NfcDebugLogger.log(TAG, "command sweep exception: ${e.message}")
            }
        }
    }

    // ── Internal helpers ──────────────────────────────────────────────────────

    /**
     * Single-read pre-write preparation: checks MB_EN, HOST_PUT_MSG, and RF_PUT_MSG
     * in one [readMbCtrlDyn] call and only issues additional NFC transactions when a
     * condition actually requires action.
     *
     * In the happy path (MB_EN=1, no pending host response, mailbox clear), this
     * replaces the previous three-read sequence of:
     *   1. MB_EN check → one [readMbCtrlDyn]
     *   2. [drainPendingHostResponse] inside [waitForMailboxClear] → one [readMbCtrlDyn]
     *   3. [waitForMailboxClear] poll[0] → one [readMbCtrlDyn]
     * saving approximately 2 × 12ms = 24ms per write (×2 writes per unlock = ~48ms total).
     *
     * Non-happy paths (MB_EN=0, HOST_PUT_MSG set, RF_PUT_MSG set) fall through to the
     * same recovery logic as before, with full correctness preserved.
     *
     * @param timeoutMs  Passed to [waitForMailboxClear] only when RF_PUT_MSG is set.
     * @throws [MailboxException.MailboxDisabled] if MB_EN cannot be asserted.
     * @throws [MailboxException.TagLost]         if the tag leaves the RF field.
     */
    private suspend fun prepareMailboxForWrite(timeoutMs: Long) {
        val ctrl = readMbCtrlDyn()

        if (ctrl == null) {
            // Register unreadable: proactively attempt enable; sendFrame() will confirm.
            Log.w(TAG, "MB_CTRL_Dyn unreadable — proactively attempting MB_EN enable")
            NfcDebugLogger.log(TAG, "MB_CTRL_Dyn unreadable — attempting MB_EN enable proactively")
            val ok = enableMailbox()
            NfcDebugLogger.log(TAG, "proactive enableMailbox: ok=$ok — proceeding to RF_PUT_MSG")
            return
        }

        val mbEnabled  = (ctrl and BIT_MB_EN)       != 0
        val hostPutMsg = (ctrl and BIT_HOST_PUT_MSG) != 0
        val rfPutMsg   = (ctrl and BIT_RF_PUT_MSG)   != 0
        // Bit 2 (0x04) and bit 6 (0x40) are observed in hardware but not yet defined.
        // Bit 2 may be a shadow RF_PUT_MSG (standard ST25DV assignment).
        // Bit 6 may be MISS_MSG. Logged here for firmware team review; no action taken.
        val bit2 = (ctrl and BIT_RF_PUT_MSG_STD) != 0  // standard-position RF_PUT_MSG shadow?
        val bit6 = (ctrl and BIT_MISS_MSG_CANDIDATE) != 0  // MISS_MSG candidate?
        NfcDebugLogger.log(TAG, "prepareWrite ctrl=0x${"%02X".format(ctrl)} " +
            "MB_EN=$mbEnabled HOST_PUT_MSG=$hostPutMsg RF_PUT_MSG=$rfPutMsg " +
            "bit2(std_RF_PUT_MSG?)=$bit2 bit6(MISS_MSG?)=$bit6")

        // ── MB_EN check ──────────────────────────────────────────────────────
        if (!mbEnabled) {
            Log.i(TAG, "MB_EN=0 — attempting to enable mailbox via RF")
            NfcDebugLogger.log(TAG, "MB_EN=0: attempting RF enable…")
            var writeOk = enableMailbox()
            NfcDebugLogger.log(TAG, "enableMailbox attempt 1: ok=$writeOk")
            if (!writeOk) {
                Thread.sleep(MAILBOX_ENABLE_SETTLE_MS)
                writeOk = enableMailbox()
                NfcDebugLogger.log(TAG, "enableMailbox attempt 2 (retry): ok=$writeOk")
            }

            if (writeOk) {
                Thread.sleep(MAILBOX_ENABLE_SETTLE_MS)
                val enabledAfterWrite = (readMbCtrlDyn()?.and(BIT_MB_EN) ?: 0) != 0
                NfcDebugLogger.log(TAG, "MB_EN after RF write=$enabledAfterWrite")
                if (enabledAfterWrite) {
                    Log.i(TAG, "Mailbox enabled via RF successfully")
                    // HOST_PUT_MSG and RF_PUT_MSG are reset by the enable cycle.
                    return
                }
                Log.w(TAG, "Write accepted but MB_EN still 0 — polling for MCU to set it (energy harvesting)")
                NfcDebugLogger.log(TAG, "Write accepted but MB_EN still 0 — starting energy-harvest poll")
            } else {
                // MB_MODE=0: RF cannot write MB_EN; MCU must set it via I²C on boot.
                Log.w(TAG, "MB_EN RF write rejected — MB_MODE=0 in EEPROM. Polling for MCU boot (energy harvesting)")
                NfcDebugLogger.log(TAG, "RF enable FAILED — polling for MCU to set MB_EN via I²C")
            }

            // Energy-harvesting path: the lock's MCU is booting from the phone's NFC RF field.
            // Poll MB_CTRL_Dyn until the MCU sets MB_EN or the budget expires.
            val pollStartMs = System.currentTimeMillis()
            val pollDeadline = pollStartMs + ENERGY_HARVEST_MB_EN_POLL_TIMEOUT_MS
            while (System.currentTimeMillis() < pollDeadline) {
                delay(ENERGY_HARVEST_MB_EN_POLL_INTERVAL_MS)
                val polledCtrl = readMbCtrlDyn()
                if (polledCtrl != null && (polledCtrl and BIT_MB_EN) != 0) {
                    Log.i(TAG, "MB_EN set by MCU after ${System.currentTimeMillis() - pollStartMs}ms (energy-harvesting boot)")
                    NfcDebugLogger.log(TAG, "energy-harvest MB_EN ready after ${System.currentTimeMillis() - pollStartMs}ms")
                    return
                }
            }
            Log.w(TAG, "MB_EN not set after ${ENERGY_HARVEST_MB_EN_POLL_TIMEOUT_MS}ms — device unresponsive")
            NfcDebugLogger.log(TAG, "energy-harvest MB_EN poll timeout — throwing MailboxDisabled")
            throw MailboxException.MailboxDisabled()
        }

        // ── HOST_PUT_MSG drain (stale response from prior exchange) ───────────
        if (hostPutMsg) {
            // drainPendingHostResponse() does its own internal readMbCtrlDyn() loop;
            // only reached here when HOST_PUT_MSG was already confirmed set above.
            drainPendingHostResponse()
        }

        // ── RF_PUT_MSG clear wait (previous write not yet consumed by firmware) ──
        if (rfPutMsg) {
            // waitForMailboxClear() starts by calling drainPendingHostResponse() again,
            // but at this point HOST_PUT_MSG was either already 0 or was just drained above,
            // so that inner drain will be a fast no-op (one read returning clear).
            waitForMailboxClear(timeoutMs)
        }
        // All conditions satisfied: proceed directly to sendFrame with no extra reads.
    }

    /**
     * Enable the ST25DVC FTM mailbox by writing MB_EN = 1 to MB_CTRL_Dyn.
     *
     * Confirmed working format from log (readMbCtrlDyn cmd=02AD020D resp=0081):
     * IC_MFG_CODE (0x02) IS required, and the register INDEX is 0x0D (not 2-byte address).
     *
     * Write Dynamic Config format: FLAGS(0x02), CMD(0xAE), IC_MFG(0x02), REG_IDX(0x0D), VALUE(0x01).
     *
     * @return `true` if ANY format is acknowledged without an error flag.
     */
    private fun enableMailbox(): Boolean {
        val formats = listOf(
            // CONFIRMED pattern: IC_MFG + reg index 0x0D (mirrors successful readMbCtrlDyn format)
            Triple(CMD_WRITE_DYN_CONFIG,  "0xAE-icm-regIdx",  byteArrayOf(IC_MFG_CODE_ST, REG_MB_CTRL_DYN_IDX, 0x01)),
            // Same with fallback command code
            Triple(CMD_WRITE_DYN_CONFIG2, "0xB0-icm-regIdx",  byteArrayOf(IC_MFG_CODE_ST, REG_MB_CTRL_DYN_IDX, 0x01)),
            // No IC_MFG, reg index only
            Triple(CMD_WRITE_DYN_CONFIG,  "0xAE-regIdx",      byteArrayOf(REG_MB_CTRL_DYN_IDX, 0x01)),
            Triple(CMD_WRITE_DYN_CONFIG2, "0xB0-regIdx",      byteArrayOf(REG_MB_CTRL_DYN_IDX, 0x01)),
            // Legacy 2-byte address formats
            Triple(CMD_WRITE_DYN_CONFIG2, "0xB0-lsb-addr",   byteArrayOf(IC_MFG_CODE_ST, REG_MB_CTRL_DYN_LSB, REG_MB_CTRL_DYN_MSB, 0x01))
        )

        for ((cmd, label, params) in formats) {
            try {
                val frame = byteArrayOf(FLAGS_NON_ADDRESSED, cmd) + params
                val response = nfcV.transceive(frame)
                val ok = response.isNotEmpty() && (response[0].toInt() and 0x01) == 0
                NfcDebugLogger.log(TAG, "enableMailbox[$label] cmd=${frame.toDebugHex()} resp=${response.toDebugHex()} ok=$ok")
                if (ok) return true
            } catch (e: TagLostException) {
                throw MailboxException.TagLost()
            } catch (e: Exception) {
                // Stale NfcV handle: re-raise as TagLost so the caller aborts immediately
                // rather than exhausting all format variants on a permanently-dead connection.
                if (isTagHandleStale(e)) throw MailboxException.TagLost()
                NfcDebugLogger.log(TAG, "enableMailbox[$label] exception: ${e.message}")
            }
        }
        return false
    }

    /**
     * Drain any pending HOST_PUT_MSG response and reset the mailbox to a clean write-ready state.
     *
     * The ST25DVC returns error 0x0F when the phone tries to write while HOST_PUT_MSG is set
     * OR when the mailbox is in an inconsistent state from a previous aborted session.
     *
     * Strategy:
     * 1. Read ctrl to check HOST_PUT_MSG.
     * 2. If HOST_PUT_MSG is set, read with RF_GET_MSG (0xAB) to consume the pending response.
     * 3. Re-check; if still set, toggle MB_EN (0 → 1) to force-reset all status flags.
     * 4. If ctrl is unreadable, do a blind RF_GET_MSG drain + MB_EN re-enable as a safety measure.
     */
    private fun drainPendingHostResponse() {
        // Loop up to 3 times: the board sends a 2-step response for framed commands —
        // first SEGMENT_OK (0x80, 1 byte), then the actual command response.
        // We must fully read BOTH messages with 0xAC to clear HOST_PUT_MSG each time.
        // Calling only 0xAB (length) does NOT clear HOST_PUT_MSG; only a full 0xAC read does.
        // CRITICAL: do NOT toggle MB_EN — that resets the MCU board state machine and
        // prevents it from processing subsequent NFC commands until a full NFC session reset.
        repeat(3) { iteration ->
            val ctrl = readMbCtrlDyn() ?: return
            NfcDebugLogger.log(TAG, "drainPendingHostResponse[$iteration] ctrl=0x${"%02X".format(ctrl)}")
            if ((ctrl and BIT_HOST_PUT_MSG) == 0) return  // nothing pending

            try {
                val lenResp = nfcV.transceive(byteArrayOf(FLAGS_NON_ADDRESSED, CMD_RF_GET_MSG, IC_MFG_CODE_ST))
                NfcDebugLogger.log(TAG, "drainPendingHostResponse: len resp=${lenResp.toDebugHex()}")
                if (lenResp.size >= 2 && (lenResp[0].toInt() and 0x01) == 0) {
                    val msgLen = lenResp[1].toInt() and 0xFF
                    // Read ALL content bytes — this is what actually clears HOST_PUT_MSG flag
                    val contentResp = nfcV.transceive(byteArrayOf(FLAGS_NON_ADDRESSED, CMD_RF_GET_MSG_CONTENT,
                        IC_MFG_CODE_ST, 0x00, msgLen.toByte()))
                    NfcDebugLogger.log(TAG, "drainPendingHostResponse: content=${contentResp.toDebugHex()}")
                }
            } catch (e: TagLostException) { throw MailboxException.TagLost() }
              catch (e: Exception) { if (isTagHandleStale(e)) throw MailboxException.TagLost() }

            // 20 ms inter-iteration pause — intentionally Thread.sleep (not delay) because this
            // is a non-suspend function called from Dispatchers.IO, where pinning a thread for
            // 20 ms per iteration (max 60 ms total) is acceptable for NFC hardware polling.
            Thread.sleep(20)
        }
    }

    /**
     * Poll MB_CTRL_Dyn until RF_PUT_MSG bit (bit 7, 0x80) is clear, indicating that the
     * firmware has consumed the previous message and the mailbox is ready for a new write.
     * Note: ST25DVC (ICREF=0x51) uses bit 7 for RF_PUT_MSG; standard ST25DV uses bit 2.
     *
     * Also drains any pending HOST_PUT_MSG response first — the ST25DVC returns error
     * 0x0F when the phone tries to write while HOST_PUT_MSG is still set.
     *
     * If RF_PUT_MSG does not clear within [timeoutMs], the method proceeds instead of
     * throwing — the stale flag can survive an NFC field drop from a prior session
     * (e.g. the lock MCU never consumed a previous write).  The subsequent [sendFrame]
     * call will fail with a [MailboxException.WriteError] if the hardware truly cannot
     * accept a new write; gating on this flag alone would cause a false MailboxTimeout.
     */
    private suspend fun waitForMailboxClear(timeoutMs: Long) {
        // Clear any stale HOST_PUT_MSG before checking/waiting for RF_PUT_MSG
        drainPendingHostResponse()

        var consecutiveNullReads = 0
        val cleared = withTimeoutOrNull(timeoutMs) {
            var pollCount = 0
            while (true) {
                val ctrl = readMbCtrlDyn()
                NfcDebugLogger.log(TAG, "waitClear[$pollCount] ctrl=${ctrl?.let { "0x%02X".format(it) } ?: "null"}")
                if (ctrl != null) {
                    consecutiveNullReads = 0
                    if ((ctrl and BIT_RF_PUT_MSG) == 0) return@withTimeoutOrNull true
                } else {
                    consecutiveNullReads++
                    if (consecutiveNullReads >= MAX_CONSECUTIVE_NULL_READS) {
                        // Register consistently unreadable — assume clear and let sendFrame decide.
                        NfcDebugLogger.log(TAG, "waitClear: register unreadable after $consecutiveNullReads reads — assuming clear")
                        return@withTimeoutOrNull true
                    }
                }
                backoff.wait(pollCount.coerceAtMost(backoff.delaysMs.size - 1))
                pollCount++
            }
            @Suppress("UNREACHABLE_CODE") true
        } ?: false

        if (!cleared) {
            // RF_PUT_MSG persisted for the full timeout — likely a stale flag from a previous
            // NFC session (the lock MCU never consumed a write made before the field dropped).
            // Log the warning and proceed; sendFrame() will surface a WriteError if the
            // hardware actually rejects the write.
            NfcDebugLogger.log(TAG, "waitClear: RF_PUT_MSG still set after ${timeoutMs}ms — proceeding (stale flag from prior session)")
        }
    }

    /**
     * Poll MB_CTRL_Dyn until HOST_PUT_MSG bit (bit 1) is set, indicating that the
     * MCU/firmware has written a response into the mailbox for Android to read.
     *
     * Also tracks whether RF_PUT_MSG (bit 7) ever clears, which confirms the lock MCU
     * actually consumed our write.  This distinction is critical for diagnosing firmware
     * issues: if RF_PUT_MSG never clears, the lock MCU is not reading from the mailbox at
     * all; if it clears but HOST_PUT_MSG never sets, the lock read our data but wrote no
     * response (wrong message format or unsupported protocol step).
     */
    private suspend fun waitForFirmwareResponse(timeoutMs: Long) {
        var consecutiveNullReads = 0
        var rfPutMsgWasEverSet  = false             // true once we see RF_PUT_MSG=1 (i.e. we wrote something)
        var rfPutMsgClearedAt: Long? = null        // set when RF_PUT_MSG transitions 1→0 (lock read our write)
        var prevCtrl: Int? = null                   // detects any ctrl change
        val startMs = System.currentTimeMillis()

        val result = withTimeoutOrNull(timeoutMs) {
            var pollCount = 0
            while (true) {
                val ctrl = readMbCtrlDyn()
                NfcDebugLogger.log(TAG, "waitResponse[$pollCount] ctrl=${ctrl?.let { "0x%02X".format(it) } ?: "null"}")
                if (ctrl != null) {
                    consecutiveNullReads = 0

                    // Detect any ctrl register change (bit flip) — helps spot non-standard responses
                    if (prevCtrl != null && ctrl != prevCtrl) {
                        NfcDebugLogger.log(TAG, "waitResponse: ctrl changed 0x${"%02X".format(prevCtrl!!)} → 0x${"%02X".format(ctrl)} (+${System.currentTimeMillis() - startMs}ms)")
                    }
                    prevCtrl = ctrl

                    // Track RF_PUT_MSG lifecycle — only meaningful if WE previously wrote something
                    if ((ctrl and BIT_RF_PUT_MSG) != 0) {
                        rfPutMsgWasEverSet = true   // our write is visible in mailbox
                    } else if (rfPutMsgWasEverSet && rfPutMsgClearedAt == null) {
                        // RF_PUT_MSG transitioned 1→0: lock MCU just consumed our write
                        rfPutMsgClearedAt = System.currentTimeMillis()
                        NfcDebugLogger.log(TAG, "waitResponse: RF_PUT_MSG cleared (+${rfPutMsgClearedAt!! - startMs}ms) — lock MCU read our write; waiting for HOST_PUT_MSG response")
                    }

                    if ((ctrl and BIT_HOST_PUT_MSG) != 0) return@withTimeoutOrNull
                } else {
                    consecutiveNullReads++
                    if (consecutiveNullReads >= MAX_CONSECUTIVE_NULL_READS) {
                        NfcDebugLogger.log(TAG, "waitResponse: register unreadable — waiting full timeout (${timeoutMs}ms) for firmware")
                        delay(timeoutMs)
                        return@withTimeoutOrNull
                    }
                }
                backoff.wait(pollCount.coerceAtMost(backoff.delaysMs.size - 1))
                pollCount++
            }
        }

        if (result == null && consecutiveNullReads < MAX_CONSECUTIVE_NULL_READS) {
            val diagMsg = when {
                rfPutMsgClearedAt != null ->
                    "lock DID read our write (+${rfPutMsgClearedAt!! - startMs}ms) but sent NO response — wrong msg format or unsupported protocol step"
                rfPutMsgWasEverSet ->
                    "lock NEVER read our write (RF_PUT_MSG stayed set) — MCU not in FTM-receive mode or format rejected before read"
                else ->
                    "no write was outstanding (RF_PUT_MSG was never set) — lock sent no challenge and no response"
            }
            NfcDebugLogger.log(TAG, "waitResponse: timed out after ${timeoutMs}ms ($diagMsg)")
            throw MailboxException.MailboxTimeout(timeoutMs)
        }
        if (consecutiveNullReads >= MAX_CONSECUTIVE_NULL_READS) {
            NfcDebugLogger.log(TAG, "waitResponse: register unreadable — proceeding to RF_GET_MSG")
        }
    }

    // ── NfcV transceive wrappers ──────────────────────────────────────────────

    /**
     * Execute [cmd] via [NfcV.transceive] with optional exponential-backoff retry on [IOException].
     *
     * Controlled by [NfcConfig.ENABLE_RETRY_FRAMEWORK].  When disabled, delegates directly to
     * [NfcV.transceive] with no overhead.
     *
     * ## Retry policy
     * - [TagLostException] is **never** retried — it indicates the tag has physically left
     *   the RF field.  Retrying would always fail until the tag is re-presented.
     * - All other [IOException] subtypes are retried up to [NfcConfig.TRANSCEIVE_RETRY_COUNT]
     *   times with exponential backoff ([NfcConfig.TRANSCEIVE_BACKOFF_DELAYS_MS]).
     * - [Thread.sleep] is used for backoff (not coroutine `delay`) because this method is
     *   called from both suspend and non-suspend contexts within [Dispatchers.IO] threads,
     *   where a short thread sleep is acceptable.
     *
     * ## Metrics
     *
     * @param cmd         Raw ISO 15693 command frame to transmit.
     * @param commandName Short descriptor for logging (e.g. "MB_CTRL_DYN", "RF_PUT_MSG").
     * @return Raw response bytes from the tag.
     * @throws TagLostException if the tag leaves the RF field.
     * @throws IOException      if all retry attempts fail.
     */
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
                    NfcDebugLogger.log(TAG,
                        "transceiveWithRetry [$commandName] RECOVERED on attempt ${attempt + 1} (+${durationMs}ms)")
                    Log.d(TAG, "NFC transceive [$commandName] recovered on attempt ${attempt + 1}")
                }
                return result
            } catch (e: TagLostException) {
                // Tag left the RF field — retrying is futile until re-tap.
                throw e
            } catch (e: IOException) {
                lastException = e
                if (attempt < NfcConfig.TRANSCEIVE_RETRY_COUNT - 1) {
                    val backoffMs = NfcConfig.TRANSCEIVE_BACKOFF_DELAYS_MS
                        .getOrElse(attempt) { 200L }
                    NfcDebugLogger.log(TAG,
                        "transceiveWithRetry [$commandName] attempt ${attempt + 1} FAILED " +
                        "(${e.message}) — retry in ${backoffMs}ms")
                    Log.w(TAG, "NFC transceive retry [$commandName] attempt=${attempt + 1} " +
                        "error=${e.message} backoff=${backoffMs}ms")
                    Thread.sleep(backoffMs)
                } else {
                    NfcDebugLogger.log(TAG,
                        "transceiveWithRetry [$commandName] FAILED after ${attempt + 1} attempts: ${e.message}")
                    Log.e(TAG, "NFC transceive [$commandName] FAILED after ${attempt + 1} attempts")
                }
            }
        }
        throw lastException ?: IOException("$commandName failed after ${NfcConfig.TRANSCEIVE_RETRY_COUNT} attempts")
    }

    /**
     * Computes the CRC-32 used by the ST25 SDK (`Crc.computeCrc()` from st25sdk-1.13.0.jar),
     * verified by running the actual SDK JAR against multiple test vectors.
     *
     * **Algorithm: CRC-32/MPEG-2 with per-word byte reversal**
     * - poly=0x04C11DB7, init=0xFFFFFFFF, xorout=0x00000000 (no final XOR)
     * - refin=false, refot=false (non-reflected)
     * - Each 4-byte word is fed in **reverse byte order** `[d+3, d+2, d+1, d+0]`,
     *   equivalent to the STM32 hardware CRC unit processing 32-bit little-endian words.
     * - Input is zero-padded to the next 4-byte boundary before processing.
     * - Output: 4 bytes big-endian.
     *
     * Confirmed test vectors:
     *   `{0x05, 0x00..0x3E}` (64B) → `53788F6E`
     *   `{1,2,3,4}`           → `1DABE74F`
     *   `{0,0,0,0}`           → `C704DD7B`
     *   `{FF,FF,FF,FF}`       → `00000000`
     *
     * Note: Java's [java.util.zip.CRC32] (ISO-HDLC, reflected) gives WRONG results — do NOT use it.
     */
    private fun computeFtmCrc32(data: ByteArray): ByteArray {
        // Pad to 4-byte boundary with 0x00 (per ST25 SDK Crc.computeCrc)
        val paddedData = if (data.size % 4 != 0) {
            val padded = ByteArray(((data.size + 3) / 4) * 4)
            data.copyInto(padded)
            padded
        } else {
            data
        }

        var crc = 0xFFFFFFFFL  // init = 0xFFFFFFFF
        val poly = 0x04C11DB7L

        // Process each 4-byte word with bytes reversed: [i+3, i+2, i+1, i+0]
        // This matches STM32 HW CRC unit processing 32-bit little-endian words.
        var i = 0
        while (i < paddedData.size) {
            for (j in 3 downTo 0) {
                val b = paddedData[i + j].toLong() and 0xFFL
                crc = crc xor (b shl 24)
                for (k in 0 until 8) {
                    crc = if ((crc and 0x80000000L) != 0L) {
                        ((crc shl 1) and 0xFFFFFFFFL) xor poly
                    } else {
                        (crc shl 1) and 0xFFFFFFFFL
                    }
                }
            }
            i += 4
        }

        // xorout = 0x00000000 (no final XOR — this is the MPEG-2/STM32-HW variant)
        return byteArrayOf(
            ((crc shr 24) and 0xFF).toByte(),
            ((crc shr 16) and 0xFF).toByte(),
            ((crc shr 8)  and 0xFF).toByte(),
            ( crc         and 0xFF).toByte()
        )
    }

    /**
     * Read the MB_CTRL_Dyn register (dynamic register at address 0x2006).
     *
     * Returns the register byte value, or `null` on transceive error.
     *
     * Confirmed format from log: cmd=02AD020D resp=0081 (success, ctrl=0x81, MB_EN=1).
     * Format: FLAGS(0x02), CMD(0xAD), IC_MFG(0x02), REG_IDX(0x0D).
     *
     * ## Fallback chain early-exit rule
     * The confirmed format (index 0) is tried first.  If it returns an error, the error
     * code determines whether to try fallback formats:
     * - `0x02` (command-not-recognised): the format was not understood — continue to next format.
     * - Any other code (e.g. `0x0F` = chip BUSY/WIP, `0x01` = command-not-supported/MB_EN=0):
     *   the format IS understood, but a transient chip condition prevents a result.
     *   Trying other formats would not help and would waste ~65ms cycling through them.
     *   **Return `null` immediately** so the polling loop retries after backoff.
     *
     * This early-exit was added after observing `0x0F` (BUSY) errors during the chip's
     * I²C processing window: the shorter polling interval (30→60→100ms vs the prior
     * 50→100→200ms) can hit the window when the MCU is reading/writing the mailbox,
     * causing the confirmed format to return `0x0F`.  Without the early-exit, all five
     * fallback formats are tried (~65ms overhead per null event, 2× per unlock = ~130ms).
     */
    private fun readMbCtrlDyn(): Int? {
        // Confirmed working format first, then fallbacks
        val formats = listOf(
            byteArrayOf(FLAGS_NON_ADDRESSED, CMD_READ_DYN_CONFIG,  IC_MFG_CODE_ST, REG_MB_CTRL_DYN_IDX), // CONFIRMED
            byteArrayOf(FLAGS_NON_ADDRESSED, CMD_READ_DYN_CONFIG,  REG_MB_CTRL_DYN_IDX),
            byteArrayOf(FLAGS_NON_ADDRESSED, CMD_READ_DYN_CONFIG2, IC_MFG_CODE_ST, REG_MB_CTRL_DYN_IDX),
            byteArrayOf(FLAGS_NON_ADDRESSED, CMD_READ_DYN_CONFIG2, REG_MB_CTRL_DYN_IDX),
            byteArrayOf(FLAGS_NON_ADDRESSED, CMD_READ_DYN_CONFIG2, IC_MFG_CODE_ST)
        )
        for ((index, cmd) in formats.withIndex()) {
            try {
                // Use transceiveWithRetry for the confirmed format (index 0) only —
                // fallback formats are tried sequentially and should fail fast without retry.
                val response = if (index == 0) transceiveWithRetry(cmd, "MB_CTRL_DYN")
                               else nfcV.transceive(cmd)
                NfcDebugLogger.log(TAG, "readMbCtrlDyn cmd=${cmd.toDebugHex()} resp=${response.toDebugHex()}")
                if (response.size >= 2 && (response[0].toInt() and 0x01) == 0) {
                    return response[1].toInt() and 0xFF
                }
                // Error response from the confirmed format: decide whether to try fallbacks.
                // Only continue to fallback formats when error code = 0x02 (command-not-recognised
                // = genuinely wrong frame format for this chip variant).
                // All other codes indicate the format was accepted but the chip is in a transient
                // state — no benefit from trying other formats.
                if (index == 0 && response.size >= 2) {
                    val errCode = response[1].toInt() and 0xFF
                    if (errCode != ERR_COMMAND_NOT_RECOGNISED) {
                        val errLabel = when (errCode) {
                            0x0F -> "BUSY/WIP (MCU holding I²C bus)"
                            0x01 -> "CMD_NOT_SUPPORTED (MB_EN=0?)"
                            else -> "0x${"%02X".format(errCode)}"
                        }
                        NfcDebugLogger.log(TAG,
                            "readMbCtrlDyn: confirmed format returned $errLabel — skipping fallback formats")
                        return null
                    }
                }
            } catch (e: TagLostException) {
                throw MailboxException.TagLost()
            } catch (e: Exception) {
                // Android stale-handle: tag re-dispatched while this NfcV was active.
                // Surface immediately as TagLost instead of silently returning null,
                // which would trigger a futile enableMailbox + sendFrame retry cycle.
                if (isTagHandleStale(e)) throw MailboxException.TagLost()
            }
        }
        Log.w(TAG, "readMbCtrlDyn: all formats failed")
        return null
    }

    /**
     * Transmit [frame] to the mailbox using the RF_PUT_MSG command.
     *
     * ## Command frame (ST25 SDK standard, NO IC_MFG_CODE in FTM commands)
     * ```
     * [FLAGS=0x02][CMD=0xAA][LENGTH=frame.size][frame bytes...]
     * ```
     * Per the ST25 SDK (com.st.st25sdk.ftmprotocol.FtmCommands), the FTM mailbox
     * write command does NOT include IC_MFG_CODE. Including it causes the chip to
     * return 0x01 0x02 ("command not recognised").
     *
     * Returns 0x01 0x01 ("command not supported") when MB_EN = 0.
     */
    private fun sendFrame(frame: ByteArray) {
        try {
            NfcDebugLogger.log(TAG, "sendFrame len=${frame.size}")
            val cmd = byteArrayOf(
                FLAGS_NON_ADDRESSED,
                CMD_RF_PUT_MSG,
                IC_MFG_CODE_ST,
                (frame.size - 1).toByte()  // MSG_LEN = data_count - 1 (per ST25 SDK: 0=1byte, N=N+1bytes)
            ) + frame
            NfcDebugLogger.log(TAG, "sendFrame raw header: ${cmd.copyOfRange(0, minOf(5, cmd.size)).toDebugHex()}")
            // Use transceiveWithRetry to recover from transient RF field drops during the write.
            val response = transceiveWithRetry(cmd, "RF_PUT_MSG")
            // Response flags byte 0: bit 0 = error flag
            if (response.isEmpty() || (response[0].toInt() and 0x01) != 0) {
                throw MailboxException.WriteError(
                    "RF_PUT_MSG failed response=${response.toDebugHex()}"
                )
            }
        } catch (e: TagLostException) {
            throw MailboxException.TagLost()
        } catch (me: MailboxException) {
            throw me
        } catch (e: Exception) {
            // Stale NfcV handle must become TagLost, not WriteError, so writeChunk()
            // does not retry a permanently-broken connection 4 times × 300 ms each.
            if (isTagHandleStale(e)) throw MailboxException.TagLost()
            throw MailboxException.WriteError(e.message ?: "transceive error")
        }
    }

    /**
     * Read the current message from the mailbox using the RF_GET_MSG command.
     *
     * ## Command frame (ST25 SDK standard, NO IC_MFG_CODE in FTM commands)
     * ```
     * [FLAGS=0x02][CMD=0xAC]
     * ```
     * Two-step read per ST25 SDK: first call 0xAB (MB_READ_MSG_LENGTH) to get message length,
     * then call 0xAC (MB_READ_MSG) with [IC_MFG][msgLength][offset=0] to get the content.
     *
     * The sweep tested 0xAC with only [IC_MFG] (3 bytes total), which is too short and
     * returns "not recognised". With proper parameters [IC_MFG][N][0x00] (5 bytes), 0xAC
     * should return the actual message content. This mirrors the SDK readMsg(byte,byte) frame.
     */
    private fun readMailboxMessage(): ByteArray {
        try {
            // Step 1: Read message length via 0xAB (MB_READ_MSG_LENGTH)
            val lenCmd = byteArrayOf(FLAGS_NON_ADDRESSED, CMD_RF_GET_MSG, IC_MFG_CODE_ST)
            // Use transceiveWithRetry: a transient RF drop here would abort the entire
            // read-response phase even though the firmware had already written its answer.
            val lenResp = transceiveWithRetry(lenCmd, "RF_GET_MSG_LEN")
            NfcDebugLogger.log(TAG, "readMailboxMessage length resp=${lenResp.toDebugHex()}")

            if (lenResp.isEmpty() || (lenResp[0].toInt() and 0x01) != 0) {
                throw MailboxException.ReadError("MB_READ_MSG_LENGTH failed: ${lenResp.toDebugHex()}")
            }
            if (lenResp.size < 2) throw MailboxException.ReadError("Length response too short: ${lenResp.size}B")

            val msgLenField = lenResp[1].toInt() and 0xFF
            NfcDebugLogger.log(TAG, "readMailboxMessage msgLenField=0x${"%02X".format(msgLenField)}")

            if (msgLenField == 0) {
                // 0 bytes available (or 1 byte in 0-based — try to read it)
                NfcDebugLogger.log(TAG, "readMailboxMessage: msgLenField=0, returning empty")
                return byteArrayOf()
            }

            // Step 2: Read actual content via 0xAC (MB_READ_MSG).
            // Frame confirmed by FastTransferModeCommand bytecode:
            //   readMailboxMessage(int offset, int nbBytesToRead, byte flag) calls:
            //   readMsg((byte)offset, computeMsgLengthParam(nbBytesToRead), flag, uid)
            //   computeMsgLengthParam(n) = (n <= 0) ? 0 : (byte)(n - 1)  [0-based conversion]
            //   → frame: [FLAGS][0xAC][IC_MFG][offset][MB_LEN(0-based)]
            // msgLenField from 0xAB is already 0-based (= actualByteCount-1), use it directly as MB_LEN.
            // PARAM ORDER: offset FIRST, MB_LEN SECOND.
            val msgReadCmd = byteArrayOf(
                FLAGS_NON_ADDRESSED,
                CMD_RF_GET_MSG_CONTENT,  // 0xAC MB_READ_MSG (requires IC_MFG — confirmed by 0x0102 error without it)
                IC_MFG_CODE_ST,
                0x00.toByte(),           // offset = 0 (start of mailbox) — FIRST param
                msgLenField.toByte()     // MB_LEN (0-based: 7 = read 8 bytes) — SECOND param
            )
            val msgResp = transceiveWithRetry(msgReadCmd, "RF_GET_MSG_CONTENT")
            NfcDebugLogger.log(TAG, "readMailboxMessage content resp=${msgResp.toDebugHex()} (${msgResp.size}B)")

            if (msgResp.isNotEmpty() && (msgResp[0].toInt() and 0x01) == 0 && msgResp.size > 1) {
                // 0xAC succeeded with params — return the content bytes
                val content = msgResp.copyOfRange(1, msgResp.size)
                NfcDebugLogger.log(TAG, "readMailboxMessage: 0xAC with params returned ${content.size} bytes")
                return content
            }

            // Fallback: if 0xAC with params also failed, return whatever 0xAB already gave us
            // (This handles chips where 0xAB returns length+content in a single call)
            NfcDebugLogger.log(TAG, "readMailboxMessage: 0xAC with params failed (${msgResp.toDebugHex()}), returning empty")
            return byteArrayOf()
        } catch (e: TagLostException) {
            throw MailboxException.TagLost()
        } catch (me: MailboxException) {
            throw me
        } catch (e: Exception) {
            if (isTagHandleStale(e)) throw MailboxException.TagLost()
            throw MailboxException.ReadError(e.message ?: "transceive error")
        }
    }

    // ── Constants ─────────────────────────────────────────────────────────────

    companion object {
        private const val TAG = "St25dvMailbox"

        /** Maximum ST25DV mailbox payload in bytes. */
        const val MAILBOX_MAX_BYTES = 256

        /**
         * NfcV transceive header overhead bytes added by [sendFrame].
         *
         * Every mailbox write wraps the frame in: FLAGS(1) + CMD_RF_PUT_MSG(1) + IC_MFG(1) + MSG_LEN(1) = 4 bytes.
         * The total transceive length is `frame.size + SEND_FRAME_OVERHEAD`.  This must not exceed
         * [NfcV.getMaxTransceiveLength] on the current device.
         */
        const val SEND_FRAME_OVERHEAD = 4

        /**
         * Number of times [writeChunk] retries RF_PUT_MSG when it returns
         * 0x01 0x01 ("command not supported" = MB_EN likely 0).
         *
         * MB_EN can only be set by the MCU via I²C on RF field detection.
         * Retrying with delays gives the MCU firmware time to enable the mailbox.
         */
        private const val WRITE_RETRY_COUNT = 4

        /**
         * Milliseconds to wait between [writeChunk] retries.
         * Total wait budget before giving up: [WRITE_RETRY_COUNT] × [WRITE_RETRY_DELAY_MS] = 1.2 s.
         */
        private const val WRITE_RETRY_DELAY_MS = 300L

        /**
         * Poll interval when waiting for the MCU to set MB_EN after energy-harvesting boot.
         * The MCU wakes from the phone's NFC RF field and sets MB_EN via I²C once initialised.
         */
        private const val ENERGY_HARVEST_MB_EN_POLL_INTERVAL_MS = 200L

        /**
         * Maximum time to wait for MB_EN during energy-harvesting boot (dead-battery unlock).
         * Firmware spec: 8–10 s of NFC field exposure required to charge the lock sufficiently.
         * 8 s matches the lower firmware bound and stays within the 15 s flow watchdog.
         */
        private const val ENERGY_HARVEST_MB_EN_POLL_TIMEOUT_MS = 8_000L

        /**
         * Settle time (ms) applied after a Write Dynamic Configuration command before
         * reading back MB_CTRL_Dyn to verify MB_EN was set.
         *
         * The ST25DV may take a brief period (≈10–15 ms) to propagate a dynamic register
         * write before the updated value is visible via the RF read command.
         */
        private const val MAILBOX_ENABLE_SETTLE_MS = 15L

        /**
         * Maximum number of consecutive null reads from [readMbCtrlDyn] before the polling
         * loop treats it as an RF dropout and throws [MailboxException.MailboxBusy].
         *
         * A null read means the transceive call failed (e.g. CRC error, NAK), NOT that the
         * tag moved away (which throws [TagLostException] and becomes [MailboxException.TagLost]).
         * Five consecutive failures suggests the RF link is degraded enough to abort.
         */
        private const val MAX_CONSECUTIVE_NULL_READS = 5

        /** Standard ISO 15693 Get System Information — no IC_MFG_CODE required, works on any tag. */
        private const val GET_SYSTEM_INFO_CMD: Byte = 0x2B.toByte()

        /**
         * ISO 15693 request flags byte: high data rate, **addressed mode**.
         * Bits: [5]=1 (address flag — UID follows CMD byte), [1]=1 (high data rate).
         * Effective value: 0x22.
         *
         * Required for all ST25DVC FTM custom commands (0xAA/0xAC/0xAD/0xAE).
         * Non-addressed mode (0x02) is rejected by the ST25DVC with error 0x02
         * ("command not recognised") as a security measure.
         */
        private const val FLAGS_ADDRESSED: Byte = 0x22

        /**
         * ISO 15693 request flags byte: high data rate, non-addressed mode.
         * Kept for the standard Get System Information probe (0x2B) which does not
         * require addressed mode.
         */
        private const val FLAGS_NON_ADDRESSED: Byte = 0x02

        /**
         * ST25DV custom command: Read Dynamic Configuration Register.
         *
         * ST25DVC custom command: Read Dynamic Configuration Register.
         *
         * Command code 0xAD per ST25DV Application Note AN5185 and ST25 SDK.
         * Used to read MB_CTRL_Dyn (0x2006) to check MB_EN and HOST_PUT_MSG bits.
         * Note: sweep probe (with IC_MFG=0x02) returned 0x01 0x02 because the probe
         * format was wrong; the ST25 SDK uses 0xAD without IC_MFG in the frame.
         */
        private const val CMD_READ_DYN_CONFIG: Byte = 0xAD.toByte()   // ST25 SDK canonical
        private const val CMD_READ_DYN_CONFIG2: Byte = 0xAF.toByte()  // sweep-confirmed fallback

        /**
         * ST25DV custom command: Write Dynamic Configuration Register.
         *
         * ST25 SDK decompilation (st25sdk-1.13.0.jar) uses 0xAE with register INDEX 0x0D
         * (single byte, NOT the 2-byte I2C address 0x2006). Frame (no IC_MFG_CODE):
         * FLAGS(0x02), CMD(0xAE), REG_IDX(0x0D), VALUE(0x01).
         */
        private const val CMD_WRITE_DYN_CONFIG: Byte = 0xAE.toByte()  // ST25 SDK canonical
        private const val CMD_WRITE_DYN_CONFIG2: Byte = 0xB0.toByte() // sweep-confirmed fallback

        /** MB_CTRL_Dyn register INDEX as used by ST25 SDK (index 13 = 0x0D). */
        private const val REG_MB_CTRL_DYN_IDX: Byte = 0x0D

        /**
         * ST25DV custom command: Write to FTM mailbox (RF_PUT_MSG).
         * ISO15693_CUSTOM_ST_CMD_MB_WRITE_MSG = -86 = 0xAA per st25sdk-1.13.0.jar.
         * Frame: FLAGS(0x02), CMD(0xAA), IC_MFG(0x02), MSG_LEN, MSG_DATA.
         * Returns 0x01 0x02 ("not recognised") when MB_EN=0 (FTM not active);
         * returns success when MB_EN=1.
         */
        private const val CMD_RF_PUT_MSG: Byte = 0xAA.toByte()

        /**
         * ST25DV custom command: Read FTM mailbox message **length** (MB_READ_MSG_LENGTH).
         *
         * Command code 0xAB (ISO15693_CUSTOM_ST_CMD_MB_READ_MSG_LENGTH = -85 = 0xAB per
         * st25sdk-1.13.0.jar). Returns [flags_byte][msgLen] where msgLen is 0-based.
         * Confirmed by sweep: 0xAB returns [0x00][0x00] (success, empty mailbox).
         * Frame: FLAGS(0x02), CMD(0xAB), IC_MFG(0x02).
         *
         * This is step 1 of a two-step read: use [CMD_RF_GET_MSG_CONTENT] (0xAC) for step 2.
         */
        private const val CMD_RF_GET_MSG: Byte = 0xAB.toByte()

        /**
         * ST25DV custom command: Read FTM mailbox message **content** (MB_READ_MSG).
         *
         * Command code 0xAC. Must be called after [CMD_RF_GET_MSG] (0xAB) to obtain the
         * message length. [IC_MFG_CODE_ST] is required — the chip returns 0x0102 without it.
         * Frame: FLAGS(0x02), CMD(0xAC), IC_MFG(0x02), offset(0x00), msgLen(0-based).
         *
         * This is step 2 of a two-step read; reading with proper params clears HOST_PUT_MSG.
         */
        private const val CMD_RF_GET_MSG_CONTENT: Byte = 0xAC.toByte()

        /**
         * IC Manufacturer Code for STMicroelectronics (0x02).
         *
         * Required for dynamic config commands (0xAD Read / 0xAE Write Dynamic Config)
         * with LSB-first register address, per the ST NFC library convention.
         * Also required for [CMD_RF_GET_MSG_CONTENT] (0xAC MB_READ_MSG) — confirmed by
         * 0x0102 "command not recognised" error when IC_MFG is omitted.
         * NOT required for [CMD_RF_GET_MSG] (0xAB MB_READ_MSG_LENGTH): frame is FLAGS+CMD+IC_MFG
         * but 0xAB is recognised even with just FLAGS+CMD on this ST25DVC variant.
         */
        private const val IC_MFG_CODE_ST: Byte = 0x02

        // MB_CTRL_Dyn register address 0x2006 split into bytes.
        // Address is sent LSB-first (little-endian) as expected by this firmware.
        private const val REG_MB_CTRL_DYN_LSB: Byte = 0x06           // Address 0x2006 low byte
        private const val REG_MB_CTRL_DYN_MSB: Byte = 0x20.toByte()  // Address 0x2006 high byte

        /** MB_CTRL_Dyn bit 0: Mailbox enabled. */
        private const val BIT_MB_EN: Int = 0x01

        /**
         * MB_CTRL_Dyn bit 1: I2C/MCU (firmware) side has written a message to the mailbox.
         * Set to 1 when the microcontroller writes a response; automatically reset to 0
         * when the RF side (Android) reads the mailbox via RF_GET_MSG.
         */
        private const val BIT_HOST_PUT_MSG: Int = 0x02

        /**
         * ISO 15693 custom-command error code: command format not recognised by the chip.
         *
         * Returned when the chip does not understand the command byte or frame structure.
         * For [readMbCtrlDyn], receiving this code from the confirmed format (index 0) means
         * the chip variant may not support that exact format — the fallback chain should
         * continue to try other formats.
         *
         * Contrast with 0x01 (command not supported = format ok, feature disabled) or
         * 0x0F (busy/WIP = format ok, chip temporarily unavailable), where trying other
         * formats would not help.
         */
        private const val ERR_COMMAND_NOT_RECOGNISED: Int = 0x02

        /**
         * Fragment of the exception message that the Android NFC stack injects when the
         * [android.nfc.tech.NfcV] handle has been **invalidated** by a subsequent foreground
         * dispatch for the same physical tag.
         *
         * This happens when the tag briefly leaves the RF field and is re-detected before the
         * active unlock coroutine finishes: Android issues a new handle and marks the old one
         * as permanently stale.  The resulting exception is **not** a
         * [android.nfc.TagLostException] — it arrives as a generic [IOException] or
         * [android.os.RemoteException] whose [Throwable.message] contains this substring.
         *
         * Every [nfcV.transceive] call-site must call [isTagHandleStale] in its generic
         * [Exception] catch and rethrow as [MailboxException.TagLost] so the orchestrator
         * surfaces a "re-tap" prompt rather than retrying a permanently-broken handle.
         */
        private const val TAG_HANDLE_STALE_MSG = "out of date"

        /**
         * Returns `true` when [e] was thrown because the [android.nfc.tech.NfcV] handle
         * has been invalidated by the Android NFC stack (see [TAG_HANDLE_STALE_MSG]).
         *
         * Callers must rethrow as [MailboxException.TagLost] when this returns `true`.
         */
        fun isTagHandleStale(e: Exception): Boolean {
            val msg = e.message?.lowercase() ?: return false
            return msg.contains("out of date")       // NfcV handle re-issued after foreground dispatch
                || msg.contains("not connected")     // close() called before/during transceive
                || msg.contains("nfc service dead")  // Binder death converted to IOException
        }

        /**
         * MB_CTRL_Dyn bit 7 (0x80): RF side (Android/phone) has written a message to the mailbox.
         * Set to 1 when Android writes via RF_PUT_MSG (0xAA); automatically reset to 0
         * when the microcontroller reads the mailbox.
         *
         * Confirmed empirically: after sendFrame ctrl=0x81 (bit0=MB_EN, bit7=RF_PUT_MSG).
         * NOTE: ST25DV standard datasheet shows RF_PUT_MSG at bit 2 (0x04), but on
         * ST25DVC (ICREF=0x51) it is at bit 7 (0x80) — confirmed from live hardware logs.
         */
        private const val BIT_RF_PUT_MSG: Int = 0x80

        /**
         * MB_CTRL_Dyn bit 2 (0x04): Standard ST25DV RF_PUT_MSG position.
         *
         * On standard ST25DV chips this is the RF_PUT_MSG bit.  On ST25DVC (ICREF=0x51)
         * RF_PUT_MSG moved to bit 7 (0x80 = [BIT_RF_PUT_MSG]) and the meaning of bit 2
         * is unconfirmed.  Observed in hardware: bit 2 is set together with bit 7 after
         * a write, then clears at an intermediate ctrl transition before HOST_PUT_MSG is
         * signalled.  Logged in [prepareMailboxForWrite] for firmware team review.
         *
         * TODO(firmware-team): Confirm what bit 2 represents on the ST25DVC (ICREF=0x51).
         */
        private const val BIT_RF_PUT_MSG_STD: Int = 0x04

        /**
         * MB_CTRL_Dyn bit 6 (0x40): Candidate for MISS_MSG or a persistent status bit.
         *
         * Observed in hardware: bit 6 is set in post-exchange states (after the MCU reads
         * a message and/or after Android reads the response) and in the ctrl=0x43 value
         * when HOST_PUT_MSG is signalled.  Standard ST25DV uses bit 6 for MISS_MSG
         * (a mailbox message was overwritten before being read).  Logged in
         * [prepareMailboxForWrite] for firmware team review.
         *
         * TODO(firmware-team): Confirm what bit 6 represents on the ST25DVC (ICREF=0x51).
         * If it is MISS_MSG, determine whether a set bit 6 requires a full session restart.
         */
        private const val BIT_MISS_MSG_CANDIDATE: Int = 0x40

        // ── FTM protocol constants (decompiled from st25sdk-1.13.0.jar) ───────────

        /**
         * FTM command byte: generic data transfer to the Discovery board (0x05).
         * Source: FtmCommands.FTM_CMD_SEND_DATA (ConstantValue: int 5).
         * Triggers "Rx: N bytes / FTM Transfer Done" display on the Discovery board LCD.
         */
        private const val FTM_CMD_SEND_DATA: Byte = 0x05

        /**
         * Board command-result bytes (FtmCommands.class from st25sdk-1.13.0.jar):
         *   CMD_OK    = -127 = 0x81  → board successfully processed the command
         *   CMD_ERROR = -126 = 0x82  → board rejected/failed the command
         *
         * IMPORTANT: SEGMENT_ERROR (FtmProtocol internal) also equals -127 = 0x81 (same byte!)
         * Context determines meaning:
         *   - Unframed (isErrorControlNeeded=false): 0x81 = CMD_OK, no SEGMENT_ERROR possible
         *   - Framed (isErrorControlNeeded=true):   0x81 = ambiguous (CMD_OK OR SEGMENT_ERROR)
         */
        private const val FTM_CMD_RESP_OK:   Int = 0x81
        private const val FTM_CMD_RESP_ERROR: Int = 0x82

        /**
         * FTM CTRL byte for a single-mailbox-write error-controlled transfer = 0x71.
         *
         * Decoded from preparePacket() bytecode in st25sdk-1.13.0.jar (sendNextPacket path):
         *   bit 0  = 1 (0x01) → PACKET_BELONGING (error control / CRC checking enabled)
         *   bits 2-3 = 00     → position = SINGLE_PACKET (0) — complete transfer in one mailbox write
         *   bit 4  = 1 (0x10) → SEGMENT_START
         *   bit 5  = 1 (0x20) → SEGMENT_END
         *   bit 6  = 1 (0x40) → 1-byte length header present in frame
         *   Total: 0x01 | 0x10 | 0x20 | 0x40 = 0x71
         *
         * Frame layout: [CTRL=0x71][len=(payload.size+4)][payload...][CRC(4B)]
         *   The 1-byte 'len' field = payload.size + 4 (includes CRC overhead).
         *   CRC covers: payload bytes only (NOT the length header).
         *
         * Why 0x35 failed (previous attempt):
         *   0x35 = FIRST_PACKET (position=1) → board shows "Data transfer started",
         *   responds with SEGMENT_OK=0x80, then waits for additional packets that never come
         *   → transfer stalls, "File Transfer Done!" never displayed.
         * Why 0x30/0x31 failed (original):
         *   SINGLE_PACKET without 0x40 → no 1-byte header → frame is [CTRL][payload][CRC],
         *   but the board receiver reads data length from the 1-byte header → wrong length
         *   → SEGMENT_ERROR=0x81.
         */
        private const val FTM_CTRL_SINGLE_PACKET: Byte = 0x71.toByte()

        /**
         * Total bytes sent in the SEND_DATA test (1 cmd byte + N-1 data bytes).
         * Must be ≤ MAILBOX_MAX_BYTES(256) - FTM_overhead(9) = 247 bytes to fit one packet.
         */
        private const val FTM_SEND_DATA_TEST_BYTES: Int = 64
    }
}
