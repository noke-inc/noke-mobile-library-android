package com.noke.nokemobilelibrary.nfc.internal.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Builds the NFC unlock command frame per spec.
 *
 * ## Command bytes (17 bytes) — the content that is signed
 * ```
 * Byte 0        : commandId   0x00 = UNLOCK, 0x01 = LOCK
 * Bytes 1–8     : nonce       8-byte Command ID / Nonce received from the lock in ACL_RESP
 * Bytes 9–16    : timestamp   8 bytes, Unix epoch seconds (big-endian, 64-bit)
 * ```
 *
 * ## Full CMD frame (83 bytes) — written to the mailbox
 * ```
 * Byte 0        : 0x03        Message Type = CMD
 * Bytes 1–64    : R||S sig    64-byte raw ECC P-256 signature over the 17-byte command
 * Byte 65       : 0x11 (=17)  Command length byte
 * Bytes 66–82   : command     The 17-byte command bytes above
 * ```
 *
 * ## Security
 * - Nonce: 8 bytes supplied by the lock in ACL_RESP; prevents replay at firmware level.
 * - Timestamp: signed into the command; firmware rejects commands outside tolerance.
 * - Signature: SHA256withECDSA over the 17-byte command using Android Keystore P-256 key.
 *
 * This class is stateless and has no Android framework dependencies.
 */
internal object UnlockCommandBuilder {

    /** Message type byte for a command frame. */
    private const val MSG_TYPE_CMD: Byte = 0x03

    /** Command ID for an unlock operation. */
    const val CMD_ID_UNLOCK: Byte = 0x00

    /** Command ID for a lock operation. */
    const val CMD_ID_LOCK: Byte = 0x01

    /** Size of the nonce supplied by the lock in ACL_RESP (bytes 2–9). */
    const val NONCE_SIZE = 8

    /** Size of the command bytes that are signed (commandId + nonce + timestamp). */
    const val COMMAND_SIZE = 17    // 1 + 8 + 8

    /** Size of the raw R||S ECC P-256 signature. */
    const val SIGNATURE_SIZE = 64

    /**
     * Total CMD frame size written to mailbox.
     * 1 (msgType) + 64 (sig) + 1 (cmdLen) + 17 (command) = 83 bytes.
     */
    const val FULL_FRAME_SIZE = 1 + SIGNATURE_SIZE + 1 + COMMAND_SIZE  // 83

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Build the 17-byte command that will be signed.
     *
     * @param commandId    [CMD_ID_UNLOCK] (0x00) or [CMD_ID_LOCK] (0x01).
     * @param nonce8       8-byte nonce received from the lock in the ACL_RESP (bytes 2–9).
     * @param epochSeconds Current Unix epoch in seconds, server-clock-anchored.
     *                     Supplied by [com.noke.nokemobilelibrary.nfc.internal.orchestrator.NfcUnlockOrchestrator]
     *                     using [android.os.SystemClock.elapsedRealtime] for clock-change immunity.
     * @throws IllegalArgumentException if [nonce8] is not exactly 8 bytes.
     */
    fun buildCommand(
        commandId: Byte = CMD_ID_UNLOCK,
        nonce8: ByteArray,
        epochSeconds: Long
    ): ByteArray {
        require(nonce8.size == NONCE_SIZE) {
            "nonce must be exactly $NONCE_SIZE bytes (from ACL_RESP), got ${nonce8.size}"
        }
        val buf = ByteBuffer.allocate(COMMAND_SIZE).order(ByteOrder.BIG_ENDIAN)
        buf.put(commandId)        // byte 0
        buf.put(nonce8)           // bytes 1–8
        buf.putLong(epochSeconds) // bytes 9–16
        return buf.array()
    }

    /**
     * Assemble the final 83-byte CMD frame from [command] and [rawSignature].
     *
     * Frame layout: `[0x03][sig_64][cmdLen_1B][command_17B]`
     *
     * @param command      17-byte command from [buildCommand].
     * @param rawSignature 64-byte raw R||S ECC signature from
     *                     [com.noke.nokemobilelibrary.nfc.internal.security.NfcCommandSigner].
     * @throws IllegalArgumentException if sizes are incorrect.
     */
    fun assembleFrame(command: ByteArray, rawSignature: ByteArray): ByteArray {
        require(command.size == COMMAND_SIZE) {
            "command must be $COMMAND_SIZE bytes, got ${command.size}"
        }
        require(rawSignature.size == SIGNATURE_SIZE) {
            "rawSignature must be $SIGNATURE_SIZE bytes, got ${rawSignature.size}"
        }
        val frame = ByteArray(FULL_FRAME_SIZE)
        frame[0] = MSG_TYPE_CMD                                        // byte 0
        rawSignature.copyInto(frame, destinationOffset = 1)            // bytes 1-64
        frame[1 + SIGNATURE_SIZE] = command.size.toByte()             // byte 65 = cmdLen
        command.copyInto(frame, destinationOffset = 1 + SIGNATURE_SIZE + 1)  // bytes 66-82
        return frame
    }
}
