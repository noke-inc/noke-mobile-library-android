package com.noke.nokemobilelibrary.nfc.domain.device

/**
 * Structured exception hierarchy for NFC lock tag parsing failures.
 *
 * Every subclass represents exactly one validation failure, enabling callers
 * to use exhaustive `when` expressions instead of parsing raw error strings.
 *
 * All exceptions are intentionally value-bearing: [actual], [required], and
 * [version] fields give callers enough context for telemetry or rich error UI.
 *
 * Security note: none of these exceptions surfaces raw tag bytes or any
 * data beyond counts and codes, limiting what a malicious tag can inject
 * into logs or analytics.
 */
sealed class NfcTagException(message: String) : RuntimeException(message) {

    /**
     * The NFC intent carried no valid [android.nfc.NdefMessage], or the
     * [android.nfc.NdefMessage] array was null / empty.
     */
    class InvalidNdefMessageException(
        message: String = "No valid NDEF message found in NFC intent"
    ) : NfcTagException(message)

    /**
     * The [android.nfc.NdefMessage] exists but contains zero records.
     */
    class EmptyNdefRecordsException(
        message: String = "NDEF message contains no records"
    ) : NfcTagException(message)

    /**
     * No TNF_EXTERNAL_TYPE record with type "noke.com:device" was found
     * anywhere in the NDEF message.
     */
    class MissingDeviceRecordException(
        message: String = "No 'noke.com:device' external record found in NDEF message"
    ) : NfcTagException(message)

    /**
     * A record's TNF byte did not match the expected value.
     *
     * @param actual   TNF byte actually found.
     * @param expected TNF byte that was expected. Defaults to TNF_EXTERNAL_TYPE (0x04) per
     *                 NFC Forum NFC Data Exchange Format v1.0, Table 3.
     *                 The raw value is used here to keep the domain layer free of
     *                 any Android framework imports.
     */
    class InvalidTnfException(
        val actual: Short,
        val expected: Short = TNF_EXTERNAL_TYPE_VALUE,
        message: String = "Unexpected TNF 0x${actual.toString(16)} (expected 0x${expected.toString(16)})"
    ) : NfcTagException(message)

    /**
     * The device-record payload is shorter than the minimum required 9 bytes.
     *
     * @param actual   Actual payload length in bytes.
     * @param required Minimum required length (9: 1 version + 2 type + 6 MAC).
     */
    class InvalidPayloadException(
        val actual: Int,
        val required: Int = MIN_PAYLOAD_BYTES,
        message: String = "Payload too short: $actual byte(s) (minimum $required)"
    ) : NfcTagException(message)

    /**
     * The format version byte in the payload is not handled by this parser.
     *
     * @param version   Version read from the tag.
     * @param supported Versions this parser accepts.
     */
    class UnsupportedVersionException(
        val version: Int,
        val supported: Set<Int> = setOf(1),
        message: String = "Unsupported format version $version (supported: $supported)"
    ) : NfcTagException(message)

    /**
     * The MAC address field in the payload was not exactly [MAC_BYTES] bytes.
     *
     * @param actual Number of bytes actually available after the version and
     *               device-type fields.
     */
    class InvalidMacLengthException(
        val actual: Int,
        message: String = "Invalid MAC length: $actual byte(s) (expected $MAC_BYTES)"
    ) : NfcTagException(message)

    /**
     * The device type code read from the tag is not mapped to any known
     * [DeviceType].  Raised only in strict mode; lenient mode returns
     * [DeviceType.UNKNOWN] without throwing.
     *
     * @param typeCode Raw uint16 device type code from the payload.
     */
    class UnsupportedDeviceTypeException(
        val typeCode: Int,
        message: String = "Unknown device type code: 0x${typeCode.toString(16).padStart(4, '0').uppercase()}"
    ) : NfcTagException(message)

    companion object {
        /** Minimum valid device record payload length in bytes. */
        const val MIN_PAYLOAD_BYTES = 9

        /** Required length of the MAC address field in bytes. */
        const val MAC_BYTES = 6

        /**
         * Numeric value of TNF_EXTERNAL_TYPE per NFC Forum NDEF spec, Table 3.
         * Defined here as a raw constant so the domain layer remains free of
         * any Android framework dependency.
         */
        const val TNF_EXTERNAL_TYPE_VALUE: Short = 0x04
    }
}
