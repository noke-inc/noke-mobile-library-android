package com.noke.nokemobilelibrary.nfc.internal.protocol

import com.noke.nokemobilelibrary.nfc.domain.unlock.NfcUnlockError

/**
 * Parses the firmware's response to the unlock command (CMD_RESP).
 *
 * ## Wire format
 * ```
 * Byte 0  : msgType   = 0x04  (CMD_RESP)
 * Byte 1  : status             0x00 = success, non-zero = error code
 * ```
 *
 * ## Status codes
 * | Value | Meaning                                                           |
 * |-------|-------------------------------------------------------------------|
 * | 0x00  | Success — lock opened                                            |
 * | 0x01  | Jammed                                                            |
 * | 0x02  | Already Unlocked                                                  |
 * | 0x03  | Permission Denied — ACL does not have unlock permission enabled   |
 * | 0x04  | Overlocked — ACL does not grant overlock override permissions     |
 * | 0x05  | Time Invalid — timestamp in the command was rejected             |
 * | 0x06  | Invalid Command — command type not recognised                    |
 * | 0x07  | CMD Parse Error                                                   |
 * | 0x08  | CMD Signature Parse Error — signature is malformed               |
 * | 0x09  | Schedule Blocked — schedule in ACL does not allow unlock now      |
 * | 0x0A  | ACL Expired — current time outside ACL expiration window         |
 * | 0x0B  | CMD ID Mismatch — CMD ID/Nonce does not match session             |
 * | 0x0C  | CMD Rejected — could not be verified against signature provided  |
 * | 0xFF  | Unknown/Undefined Failure                                         |
 * | other | Unrecognised firmware error                                       |
 *
 * This class is stateless and has no Android framework dependencies.
 */
internal object CommandResponseParser {

    /** Expected message type byte for a command response. */
    private const val MSG_TYPE_CMD_RESP: Byte = 0x04

    /** Minimum valid response size (msgType + status). */
    private const val MIN_RESPONSE_SIZE = 2

    data class CommandResponse(
        val isSuccess: Boolean,
        val statusByte: Int
    )

    /**
     * Parse [bytes] as a CMD_RESP firmware message.
     *
     * @param bytes Raw bytes received from the SRAM mailbox Read SRAM command.
     * @return Parsed [CommandResponse].
     * @throws IllegalArgumentException if [bytes] is too short or has the wrong message type.
     */
    fun parse(bytes: ByteArray): CommandResponse {
        require(bytes.size >= MIN_RESPONSE_SIZE) {
            "CMD_RESP too short: ${bytes.size} byte(s), need at least $MIN_RESPONSE_SIZE"
        }
        require(bytes[0] == MSG_TYPE_CMD_RESP) {
            "Expected CMD_RESP (0x04) but got 0x${bytes[0].toInt().and(0xFF).toString(16)}"
        }

        val status = bytes[1].toInt() and 0xFF
        return CommandResponse(
            isSuccess  = status == 0x00,
            statusByte = status
        )
    }

    /**
     * Parse the command response and map a failure status to an [NfcUnlockError].
     *
     * @return `null` on success, or the appropriate [NfcUnlockError] on failure.
     */
    fun parseToError(bytes: ByteArray): NfcUnlockError? {
        val response = parse(bytes)
        return if (response.isSuccess) null else NfcUnlockError.fromCmdStatus(response.statusByte)
    }
}
