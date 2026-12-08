package com.noke.nokemobilelibrary.nfc.domain.device

/**
 * Domain model representing the device identity decoded from the
 * 'noke.com:device' NDEF external-type record on an NFC lock tag.
 *
 * Payload layout (minimum 9 bytes):
 * ```
 * Byte  0       – Format version (uint8)
 * Bytes 1–2     – Device type    (uint16, big-endian)
 * Bytes 3–8     – MAC address    (6 bytes, big-endian)
 * ```
 *
 * Example raw payload: `0x01 0x33 0x41 0xAA 0xBB 0xCC 0xDD 0xEE 0xFF`
 * ```
 * formatVersion  = 1
 * deviceType     = DeviceType.INFINITE  (code 0x3341)
 * macAddress     = "AA:BB:CC:DD:EE:FF"
 * ```
 *
 * @param formatVersion  Payload format version; currently always 1.
 * @param deviceType     Strongly-typed device classification.
 * @param rawDeviceType  Raw uint16 code (preserved for logging unknown types
 *                       or forwarding to the backend).
 * @param macAddress     Upper-case, colon-separated MAC string, e.g. "AA:BB:CC:DD:EE:FF".
 * @param rawMac         The original 6 bytes in big-endian order; used when a
 *                       byte-level representation is required downstream.
 */
data class DeviceIdentification(
    val formatVersion: Int,
    val deviceType: DeviceType,
    val rawDeviceType: Int,
    val macAddress: String,
    val rawMac: ByteArray
) {
    // ByteArray requires manual equals/hashCode to enable structural equality.

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DeviceIdentification) return false
        return formatVersion == other.formatVersion &&
            deviceType == other.deviceType &&
            rawDeviceType == other.rawDeviceType &&
            macAddress == other.macAddress &&
            rawMac.contentEquals(other.rawMac)
    }

    override fun hashCode(): Int {
        var result = formatVersion
        result = 31 * result + deviceType.hashCode()
        result = 31 * result + rawDeviceType
        result = 31 * result + macAddress.hashCode()
        result = 31 * result + rawMac.contentHashCode()
        return result
    }

    override fun toString(): String =
        "DeviceIdentification(version=$formatVersion, type=$deviceType[0x${rawDeviceType.toString(16).padStart(4, '0').uppercase()}], mac=$macAddress)"
}
