package com.noke.nokemobilelibrary.nfc.internal.data

import com.noke.nokemobilelibrary.nfc.domain.device.DeviceType
import com.noke.nokemobilelibrary.nfc.domain.device.NfcTagException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [NdefRecordDecoder].
 *
 * Covers all validation paths and the happy-path decode for the NFC lock tag
 * 'noke.com:device' payload format (version 1).
 *
 * Test payload layout:
 * ```
 * [0]    Format version  = 0x01
 * [1–2]  Device type     = 0x33 0x41  (INFINITE, uint16 BE = 0x3341)
 * [3–8]  MAC address     = 0xAA 0xBB 0xCC 0xDD 0xEE 0xFF
 * ```
 */
class NdefRecordDecoderTest {

    private lateinit var decoder: NdefRecordDecoder

    @Before
    fun setUp() {
        decoder = NdefRecordDecoder()
    }

    // ─── Happy path ──────────────────────────────────────────────────────────

    @Test
    fun `decode valid payload returns correct DeviceIdentification`() {
        val payload = byteArrayOf(
            0x01,                                              // version
            0x33.toByte(), 0x41.toByte(),                     // device type: INFINITE (0x3341)
            0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(),      // MAC bytes 0–2
            0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()       // MAC bytes 3–5
        )

        val result = decoder.decode(payload)

        assertEquals(1, result.formatVersion)
        assertEquals(DeviceType.INFINITE, result.deviceType)
        assertEquals(0x3341, result.rawDeviceType)
        assertEquals("AA:BB:CC:DD:EE:FF", result.macAddress)
        assertArrayEquals(
            byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()),
            result.rawMac
        )
    }

    @Test
    fun `decode payload with all zero MAC returns formatted string`() {
        val payload = byteArrayOf(
            0x01,
            0x33.toByte(), 0x41.toByte(),
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00
        )

        val result = decoder.decode(payload)

        assertEquals("00:00:00:00:00:00", result.macAddress)
    }

    @Test
    fun `decode payload with extra trailing bytes succeeds`() {
        // Payloads may include future fields beyond byte 8 — decoder must not reject them.
        val payload = byteArrayOf(
            0x01,
            0x33.toByte(), 0x41.toByte(),
            0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(),
            0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte(),
            0x00, 0x00  // future extension bytes
        )

        val result = decoder.decode(payload)

        assertEquals("AA:BB:CC:DD:EE:FF", result.macAddress)
    }

    @Test
    fun `decode payload with unknown device type returns DeviceType UNKNOWN`() {
        val payload = byteArrayOf(
            0x01,
            0xFF.toByte(), 0xFF.toByte(),  // unknown type code 0xFFFF
            0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(),
            0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()
        )

        val result = decoder.decode(payload)

        assertEquals(DeviceType.UNKNOWN, result.deviceType)
        assertEquals(0xFFFF, result.rawDeviceType)
    }

    // ─── Payload length validation ───────────────────────────────────────────

    @Test
    fun `decode empty payload throws InvalidPayloadException`() {
        val exception = runCatching { decoder.decode(byteArrayOf()) }
            .exceptionOrNull()

        assertTrue(exception is NfcTagException.InvalidPayloadException)
        assertEquals(0, (exception as NfcTagException.InvalidPayloadException).actual)
    }

    @Test
    fun `decode 8-byte payload throws InvalidPayloadException`() {
        val payload = ByteArray(8) { it.toByte() }  // one byte short of minimum
        val exception = runCatching { decoder.decode(payload) }
            .exceptionOrNull()

        assertTrue("Expected InvalidPayloadException but was ${exception?.javaClass?.simpleName}",
            exception is NfcTagException.InvalidPayloadException)
        val e = exception as NfcTagException.InvalidPayloadException
        assertEquals(8, e.actual)
        assertEquals(NdefRecordDecoder.MIN_PAYLOAD_LENGTH, e.required)
    }

    @Test
    fun `decode exactly 9-byte payload succeeds`() {
        val payload = byteArrayOf(
            0x01,
            0x33.toByte(), 0x41.toByte(),
            0x11, 0x22, 0x33.toByte(), 0x44, 0x55, 0x66
        )

        val result = decoder.decode(payload)  // must not throw

        assertEquals("11:22:33:44:55:66", result.macAddress)
    }

    // ─── Version validation ──────────────────────────────────────────────────

    @Test
    fun `decode version 0 throws UnsupportedVersionException`() {
        val payload = byteArrayOf(
            0x00,  // version 0 — unsupported
            0x33.toByte(), 0x41.toByte(),
            0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(),
            0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()
        )

        val exception = runCatching { decoder.decode(payload) }.exceptionOrNull()

        assertTrue(exception is NfcTagException.UnsupportedVersionException)
        assertEquals(0, (exception as NfcTagException.UnsupportedVersionException).version)
    }

    @Test
    fun `decode version 2 throws UnsupportedVersionException`() {
        val payload = byteArrayOf(
            0x02,  // version 2 — not yet supported
            0x33.toByte(), 0x41.toByte(),
            0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(),
            0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()
        )

        val exception = runCatching { decoder.decode(payload) }.exceptionOrNull()

        assertTrue(exception is NfcTagException.UnsupportedVersionException)
        val e = exception as NfcTagException.UnsupportedVersionException
        assertEquals(2, e.version)
        assertTrue(1 in e.supported)
    }

    @Test
    fun `decode version 255 throws UnsupportedVersionException`() {
        val payload = byteArrayOf(
            0xFF.toByte(),  // 255 as uint8
            0x33.toByte(), 0x41.toByte(),
            0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(),
            0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()
        )

        val exception = runCatching { decoder.decode(payload) }.exceptionOrNull()

        assertTrue(exception is NfcTagException.UnsupportedVersionException)
        assertEquals(255, (exception as NfcTagException.UnsupportedVersionException).version)
    }

    // ─── Device type mapping — only INFINITE is a supported NFC device ────────

    @Test
    fun `decode device type 0x3341 returns INFINITE`() {
        val payload = byteArrayOf(
            0x01,
            0x33.toByte(), 0x41.toByte(),  // INFINITE
            0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(),
            0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()
        )

        val result = decoder.decode(payload)

        assertEquals(DeviceType.INFINITE, result.deviceType)
        assertEquals(0x3341, result.rawDeviceType)
    }

    @Test
    fun `decode unsupported device type codes map to UNKNOWN`() {
        // Unsupported NFC device types.
        listOf(0x3342, 0x3343, 0xFFFF).forEach { code ->
            val payload = byteArrayOf(
                0x01,
                ((code shr 8) and 0xFF).toByte(), (code and 0xFF).toByte(),
                0x00, 0x11, 0x22, 0x33, 0x44, 0x55
            )
            val result = decoder.decode(payload)
            assertEquals(
                "code 0x${code.toString(16)} should map to UNKNOWN, not ${result.deviceType}",
                DeviceType.UNKNOWN, result.deviceType
            )
        }
    }

    // ─── MAC address formatting ──────────────────────────────────────────────

    @Test
    fun `decode MAC address is always upper case`() {
        val payload = byteArrayOf(
            0x01,
            0x33.toByte(), 0x41.toByte(),
            0x0a.toByte(), 0x0b.toByte(), 0x0c.toByte(),
            0x0d.toByte(), 0x0e.toByte(), 0x0f.toByte()
        )

        val result = decoder.decode(payload)

        assertEquals("0A:0B:0C:0D:0E:0F", result.macAddress)
    }

    @Test
    fun `decode MAC address has correct colon separators`() {
        val payload = byteArrayOf(
            0x01,
            0x33.toByte(), 0x41.toByte(),
            0x12, 0x34, 0x56, 0x78, 0x9A.toByte(), 0xBC.toByte()
        )

        val result = decoder.decode(payload)

        val parts = result.macAddress.split(":")
        assertEquals(6, parts.size)
        parts.forEach { part -> assertEquals(2, part.length) }
    }

    @Test
    fun `decode rawMac matches source bytes exactly`() {
        val macBytes = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
        val payload = byteArrayOf(0x01, 0x33.toByte(), 0x41.toByte()) + macBytes

        val result = decoder.decode(payload)

        assertArrayEquals(macBytes, result.rawMac)
    }
}
