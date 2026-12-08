package com.noke.nokemobilelibrary.nfc.domain.device

/**
 * Sealed result type for an NFC device tag scan.
 *
 * This type is intentionally separate from the general-purpose
 * [com.noke.storagesmartentry.nfc.domain.NfcResult] so that the device
 * onboarding domain can evolve independently from the lower-level NFC
 * read/write infrastructure.
 *
 * Callers should exhaustively `when`-match this type at the ViewModel or
 * UI boundary so that new variants cause a compile-time error rather than
 * silently being ignored at runtime.
 */
sealed class NfcScanResult {

    /**
     * A 'noke.com:device' external-type record was found and successfully
     * decoded.
     *
     * @param device The fully populated [DeviceIdentification].
     */
    data class DeviceFound(val device: DeviceIdentification) : NfcScanResult()

    /**
     * The tag contained Record 1 (URI: https://smartentry.noke.com) but no
     * Record 2 (device external-type record).
     *
     * This is the expected fallback when the tag is scanned by a browser or
     * any non-Noke application — the URI record opens the Noke website.
     *
     * @param uri The fully-expanded URI string decoded from the RTD_URI record.
     */
    data class UriDetected(val uri: String) : NfcScanResult()

    /**
     * The NDEF message contained records, but none matched a device record
     * or a URI record that this parser recognises.
     */
    object NoDeviceRecord : NfcScanResult()

    /**
     * The NFC intent contained no NDEF message, or the NDEF message had no
     * records.  The tag may not be formatted, or it may be out of RF range.
     */
    object EmptyMessage : NfcScanResult()

    /**
     * Parsing failed with a structured [NfcTagException].
     *
     * The exception subtype carries diagnostic context (lengths, version
     * numbers, type codes) suitable for logging or telemetry.  UI layers
     * should derive user-facing strings from the exception type, not from
     * [NfcTagException.message].
     *
     * @param exception The specific failure from the [NfcTagException] hierarchy.
     */
    data class ParseError(val exception: NfcTagException) : NfcScanResult()
}
