package com.noke.nokemobilelibrary.nfc.internal.protocol

import com.noke.nokemobilelibrary.nfc.domain.unlock.NfcUnlockError

/**
 * Parses the firmware's response to an ACL chunk transmission (ACL_RESP).
 *
 * ## Wire format
 * ```
 * Byte 0   : msgType      = 0x02  (ACL_RESP)
 * Byte 1   : status                0x00 = success, non-zero = error
 * Bytes 2–9: cmdIdOrNonce           8 bytes — opaque identifier echoed from the
 *                                   firmware (unused by the app but validated for length)
 * ```
 *
 * Minimum valid response length: 2 bytes (msgType + status).
 * Full response length: 10 bytes.
 *
 * ## Status codes
 * | Value | Meaning                                                                    |
 * |-------|----------------------------------------------------------------------------|
 * | 0x00  | Success — ACL accepted                                                    |
 * | 0x01  | ACL Parse Error — contents could not be parsed                            |
 * | 0x02  | ACL Signature Parse Error — signature is malformed                        |
 * | 0x03  | MAC Mismatch — MAC address in ACL does not match the lock                 |
 * | 0x04  | Schedule Time Invalid — a schedule range timestamp was invalid            |
 * | 0x05  | ACL Rejected — verification of ACL against signature failed               |
 * | 0x06  | No Key — lock has no verifying key provisioned                            |
 * | 0xFF  | Unknown/Undefined Failure                                                  |
 * | other | Unrecognised firmware error                                                |
 *
 * This class is stateless and has no Android framework dependencies.
 */
internal object AclResponseParser {

    /** Expected message type byte for an ACL response. */
    private const val MSG_TYPE_ACL_RESP: Byte = 0x02

    /** Minimum valid response size (msgType + status). */
    private const val MIN_RESPONSE_SIZE = 2

    /** Full response size including the 8-byte nonce/cmdId field. */
    const val FULL_RESPONSE_SIZE = 10

    data class AclResponse(
        val isSuccess: Boolean,
        val statusByte: Int,
        val nonce: ByteArray?
    )

    /**
     * Parse [bytes] as an ACL_RESP firmware message.
     *
     * @param bytes Raw bytes received from the SRAM mailbox Read SRAM command.
     * @return Parsed [AclResponse].
     * @throws IllegalArgumentException if [bytes] is shorter than [MIN_RESPONSE_SIZE] or has the wrong message type.
     */
    fun parse(bytes: ByteArray): AclResponse {
        require(bytes.size >= MIN_RESPONSE_SIZE) {
            "ACL_RESP too short: ${bytes.size} byte(s), need at least $MIN_RESPONSE_SIZE"
        }
        require(bytes[0] == MSG_TYPE_ACL_RESP) {
            "Expected ACL_RESP (0x02) but got 0x${bytes[0].toInt().and(0xFF).toString(16)}"
        }

        val status = bytes[1].toInt() and 0xFF
        val nonce  = if (bytes.size >= FULL_RESPONSE_SIZE) bytes.copyOfRange(2, 10) else null

        return AclResponse(
            isSuccess  = status == 0x00,
            statusByte = status,
            nonce      = nonce
        )
    }

    /**
     * Parse the ACL response and map a failure status to an [NfcUnlockError].
     *
     * @return `null` on success, or the appropriate [NfcUnlockError] on failure.
     */
    fun parseToError(bytes: ByteArray): NfcUnlockError? {
        val response = parse(bytes)
        return if (response.isSuccess) null else NfcUnlockError.fromAclStatus(response.statusByte)
    }
}
