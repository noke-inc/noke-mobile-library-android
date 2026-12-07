package com.noke.nokemobilelibrary.nfc.internal.protocol

import com.noke.nokemobilelibrary.nfc.domain.unlock.NfcUnlockError
import org.junit.Assert.*
import org.junit.Test

/**
 * Unit tests for [AclResponseParser] verifying exact byte layout per spec
 *
 * ACL_RESP wire format (10 bytes):
 *   Byte 0   : 0x02  (MSG_TYPE_ACL_RESP)
 *   Byte 1   : status (0x00 = success)
 *   Bytes 2-9: 8-byte session nonce (used as CMD ID in the unlock command)
 */
class AclResponseParserTest {

    private val testNonce = ByteArray(8) { (it + 0xA0).toByte() }

    // ── Happy-path parsing ────────────────────────────────────────────────────

    @Test
    fun `parse success response returns isSuccess = true`() {
        val bytes = buildAclResp(0x00)
        assertTrue(AclResponseParser.parse(bytes).isSuccess)
    }

    @Test
    fun `parse success response returns status 0x00`() {
        assertEquals(0x00, AclResponseParser.parse(buildAclResp(0x00)).statusByte)
    }

    @Test
    fun `parse success response extracts 8-byte nonce`() {
        val bytes = buildAclResp(0x00, nonce = testNonce)
        val result = AclResponseParser.parse(bytes)
        assertNotNull(result.nonce)
        assertEquals(8, result.nonce!!.size)
        assertArrayEquals(testNonce, result.nonce)
    }

    @Test
    fun `parse nonce is null when response shorter than 10 bytes`() {
        val bytes = byteArrayOf(0x02, 0x00)  // minimal success, no nonce
        val result = AclResponseParser.parse(bytes)
        assertNull(result.nonce)
    }

    // ── Error status codes per spec ───────────────────────────────────────────

    @Test
    fun `status 0x01 maps to AclParseError`() {
        assertError<NfcUnlockError.AclParseError>(0x01)
    }

    @Test
    fun `status 0x02 maps to AclSignatureParseError`() {
        assertError<NfcUnlockError.AclSignatureParseError>(0x02)
    }

    @Test
    fun `status 0x03 maps to MacMismatch`() {
        assertError<NfcUnlockError.MacMismatch>(0x03)
    }

    @Test
    fun `status 0x04 maps to ScheduleTimeInvalid`() {
        assertError<NfcUnlockError.ScheduleTimeInvalid>(0x04)
    }

    @Test
    fun `status 0x05 maps to AclRejected`() {
        assertError<NfcUnlockError.AclRejected>(0x05)
    }

    @Test
    fun `status 0x06 maps to NoKey`() {
        assertError<NfcUnlockError.NoKey>(0x06)
    }

    @Test
    fun `status 0xFF maps to AclFirmwareError`() {
        val err = AclResponseParser.parseToError(buildAclResp(0xFF))
        assertNotNull(err)
        assertTrue(err is NfcUnlockError.AclFirmwareError)
        assertEquals(0xFF, (err as NfcUnlockError.AclFirmwareError).statusByte)
    }

    @Test
    fun `parseToError returns null on success`() {
        assertNull(AclResponseParser.parseToError(buildAclResp(0x00)))
    }

    // ── Validation guards ─────────────────────────────────────────────────────

    @Test(expected = IllegalArgumentException::class)
    fun `parse rejects empty array`() {
        AclResponseParser.parse(ByteArray(0))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `parse rejects wrong msgType`() {
        AclResponseParser.parse(byteArrayOf(0x04, 0x00))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `parse rejects single-byte input`() {
        AclResponseParser.parse(byteArrayOf(0x02))
    }

    // ── Constant values ───────────────────────────────────────────────────────

    @Test
    fun `FULL_RESPONSE_SIZE is 10`() {
        assertEquals(10, AclResponseParser.FULL_RESPONSE_SIZE)
    }

    @Test
    fun `unrecognized ACL status code maps to AclFirmwareError with correct statusByte`() {
        // 0x07 is not in the spec's defined range (0x01-0x06, 0xFF) — must fall through to AclFirmwareError
        val err = AclResponseParser.parseToError(buildAclResp(0x07))
        assertNotNull(err)
        assertTrue("Expected AclFirmwareError, got ${err!!::class.simpleName}", err is NfcUnlockError.AclFirmwareError)
        assertEquals(0x07, (err as NfcUnlockError.AclFirmwareError).statusByte)
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun buildAclResp(status: Int, nonce: ByteArray? = null): ByteArray {
        val n = nonce ?: ByteArray(8)
        return byteArrayOf(0x02, status.toByte()) + n
    }

    private inline fun <reified T : NfcUnlockError> assertError(status: Int) {
        val err = AclResponseParser.parseToError(buildAclResp(status))
        assertNotNull("Expected error for status 0x${status.toString(16)}", err)
        assertTrue("Expected ${T::class.simpleName}, got ${err!!::class.simpleName}",
            err is T)
    }
}
