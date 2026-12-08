package com.noke.nokemobilelibrary.nfc.domain.device

/**
 * Known device types encoded in the 'noke.com:device' NDEF external-type record.
 *
 * The [typeCode] is the raw uint16 big-endian value read from bytes 1–2 of the
 * custom payload.  New hardware models can be added here without modifying any
 * parsing logic; [fromCode] automatically picks them up.
 *
 * Payload byte layout (reference):
 * ```
 * Byte  0       – Format version (uint8)
 * Bytes 1–2     – Device type    (uint16, big-endian)  ← this enum
 * Bytes 3–8     – MAC address    (6 bytes, big-endian)
 * ```
 *
 * Example from NFC lock tag EEPROM (bytes 1–2 = 0x33 0x41):
 * ```
 * rawTypeCode = 0x3341
 * DeviceType  = INFINITE
 * ```
 */
enum class DeviceType(val typeCode: Int) {

    /** Noke INFINITE device (raw code 0x3341, ASCII "3A"). */
    INFINITE(typeCode = 0x3341),

    /**
     * Unrecognised device type code.
     *
     * Returned by [fromCode] when the tag carries a code not yet in this
     * registry.  Callers should surface "unknown device — please update the
     * app" rather than treating this as a hard error, because new Noke
     * hardware may appear in the field before the app is updated.
     */
    UNKNOWN(typeCode = -1);

    companion object {

        /**
         * Resolve a raw uint16 [code] to the corresponding [DeviceType].
         *
         * Returns [UNKNOWN] for any code not present in the registry, ensuring
         * new hardware degrades gracefully rather than causing a parse failure.
         *
         * @param code The raw uint16 value (bytes 1–2 of the device payload).
         */
        fun fromCode(code: Int): DeviceType =
            values().firstOrNull { it.typeCode == code } ?: UNKNOWN
    }
}
