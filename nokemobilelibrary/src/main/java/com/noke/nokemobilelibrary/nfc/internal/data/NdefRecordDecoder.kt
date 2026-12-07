package com.noke.nokemobilelibrary.nfc.internal.data

import android.util.Log
import com.noke.nokemobilelibrary.nfc.domain.device.DeviceIdentification
import com.noke.nokemobilelibrary.nfc.domain.device.DeviceType
import com.noke.nokemobilelibrary.nfc.domain.device.NfcTagException

private const val TAG = "NdefRecordDecoder"

/**
 * Stateless decoder that converts the raw binary payload of a
 * 'noke.com:device' NDEF external-type record into a [DeviceIdentification].
 *
 * Payload layout (minimum [MIN_PAYLOAD_LENGTH] = 9 bytes):
 * ```
 * Byte  0       – Format version (uint8)
 * Bytes 1–2     – Device type    (uint16, big-endian)
 * Bytes 3–8     – MAC address    (6 bytes, big-endian)
 * ```
 *
 * Example: `0x01 0x33 0x41 0xAA 0xBB 0xCC 0xDD 0xEE 0xFF`
 * ```
 * version     = 1
 * typeCode    = 0x3341  →  DeviceType.INFINITE
 * macAddress  = "AA:BB:CC:DD:EE:FF"
 * ```
 *
 * **Security**: every array index operation is guarded by an explicit bounds
 * check before access.  Malformed or truncated payloads throw a typed
 * [NfcTagException] rather than an [ArrayIndexOutOfBoundsException], so
 * callers can handle failures without relying on raw exception messages.
 *
 * **Extensibility**: new format versions can be added to [SUPPORTED_VERSIONS]
 * and handled in [decode] without touching the calling code.
 */
internal class NdefRecordDecoder constructor() {

    /**
     * Decode a raw [payload] byte array into a [DeviceIdentification].
     *
     * @throws NfcTagException.InvalidPayloadException    when [payload] is shorter than [MIN_PAYLOAD_LENGTH].
     * @throws NfcTagException.UnsupportedVersionException when the version byte is not in [SUPPORTED_VERSIONS].
     */
    fun decode(payload: ByteArray): DeviceIdentification {
        // ── Boundary check: minimum total length (1 version + 2 type + 6 MAC = 9 bytes) ──
        if (payload.size < MIN_PAYLOAD_LENGTH) {
            Log.w(TAG, "Device payload too short: ${payload.size} byte(s) — need at least $MIN_PAYLOAD_LENGTH")
            throw NfcTagException.InvalidPayloadException(
                actual = payload.size,
                required = MIN_PAYLOAD_LENGTH
            )
        }

        // ── Byte 0: format version ────────────────────────────────────────────
        val version = payload[0].toInt() and 0xFF
        if (version !in SUPPORTED_VERSIONS) {
            Log.w(TAG, "Unsupported format version: $version (supported: $SUPPORTED_VERSIONS)")
            throw NfcTagException.UnsupportedVersionException(version = version, supported = SUPPORTED_VERSIONS)
        }

        // ── Bytes 1–2: device type (uint16, big-endian) ───────────────────────
        val rawDeviceType = ((payload[1].toInt() and 0xFF) shl 8) or (payload[2].toInt() and 0xFF)
        val deviceType = DeviceType.fromCode(rawDeviceType)
        Log.d(TAG, "Device type: code=0x${rawDeviceType.toString(16).uppercase().padStart(4, '0')} → $deviceType")

        // ── Bytes 3–8: MAC address (6 bytes, big-endian) ──────────────────────
        // Safe: the MIN_PAYLOAD_LENGTH check above already guarantees
        // payload.size >= MAC_OFFSET + MAC_LENGTH (3 + 6 = 9).
        val rawMac = payload.copyOfRange(MAC_OFFSET, MAC_OFFSET + MAC_LENGTH)
        val macAddress = rawMac.joinToString(separator = ":") { byte ->
            "%02X".format(byte.toInt() and 0xFF)
        }
        Log.d(TAG, "Decoded MAC address: $macAddress")

        return DeviceIdentification(
            formatVersion  = version,
            deviceType     = deviceType,
            rawDeviceType  = rawDeviceType,
            macAddress     = macAddress,
            rawMac         = rawMac
        )
    }

    companion object {
        /** 1 (version) + 2 (device type) + 6 (MAC) = 9 bytes. */
        const val MIN_PAYLOAD_LENGTH = 9

        /** Byte offset where the MAC address field begins. */
        const val MAC_OFFSET = 3

        /** Required length of the MAC address field in bytes. */
        const val MAC_LENGTH = 6

        /** Format versions this decoder is able to process. */
        val SUPPORTED_VERSIONS: Set<Int> = setOf(1)
    }
}
