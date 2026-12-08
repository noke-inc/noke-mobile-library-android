package com.noke.nokemobilelibrary.nfc.internal.protocol

import com.noke.nokemobilelibrary.nfc.domain.unlock.NfcUnlockError
import org.junit.Assert.*
import org.junit.Test

/**
 * Unit tests for [CommandResponseParser] verifying exact byte layout per spec
 *
 * CMD_RESP wire format (2 bytes):
 *   Byte 0 : 0x04  (MSG_TYPE_CMD_RESP)
 *   Byte 1 : status (0x00 = success)
 */
class CommandResponseParserTest {

    // ── Happy-path parsing ────────────────────────────────────────────────────

    @Test
    fun `parse success response returns isSuccess = true`() {
        assertTrue(CommandResponseParser.parse(byteArrayOf(0x04, 0x00)).isSuccess)
    }

    @Test
    fun `parse success response returns statusByte 0x00`() {
        assertEquals(0x00, CommandResponseParser.parse(byteArrayOf(0x04, 0x00)).statusByte)
    }

    @Test
    fun `parseToError returns null on success`() {
        assertNull(CommandResponseParser.parseToError(byteArrayOf(0x04, 0x00)))
    }

    // ── All error status codes per spec ───────────────────────────────────────

    @Test fun `0x01 maps to Jammed`()                   = assertError<NfcUnlockError.Jammed>(0x01)
    @Test fun `0x02 maps to AlreadyUnlocked`()          = assertError<NfcUnlockError.AlreadyUnlocked>(0x02)
    @Test fun `0x03 maps to PermissionDenied`()         = assertError<NfcUnlockError.PermissionDenied>(0x03)
    @Test fun `0x04 maps to Overlocked`()               = assertError<NfcUnlockError.Overlocked>(0x04)
    @Test fun `0x05 maps to InvalidTimestamp`()         = assertError<NfcUnlockError.InvalidTimestamp>(0x05)
    @Test fun `0x06 maps to InvalidCommand`()           = assertError<NfcUnlockError.InvalidCommand>(0x06)
    @Test fun `0x07 maps to CmdParseError`()            = assertError<NfcUnlockError.CmdParseError>(0x07)
    @Test fun `0x08 maps to CmdSignatureParseError`()   = assertError<NfcUnlockError.CmdSignatureParseError>(0x08)
    @Test fun `0x09 maps to ScheduleBlocked`()          = assertError<NfcUnlockError.ScheduleBlocked>(0x09)
    @Test fun `0x0A maps to ExpiredAcl`()               = assertError<NfcUnlockError.ExpiredAcl>(0x0A)
    @Test fun `0x0B maps to CmdIdMismatch`()            = assertError<NfcUnlockError.CmdIdMismatch>(0x0B)
    @Test fun `0x0C maps to CmdRejected`()              = assertError<NfcUnlockError.CmdRejected>(0x0C)

    @Test
    fun `0xFF maps to UnknownFirmwareStatus with correct statusByte`() {
        val err = CommandResponseParser.parseToError(byteArrayOf(0x04, 0xFF.toByte()))
        assertNotNull(err)
        assertTrue(err is NfcUnlockError.UnknownFirmwareStatus)
        assertEquals(0xFF, (err as NfcUnlockError.UnknownFirmwareStatus).statusByte)
    }

    // ── Validation guards ─────────────────────────────────────────────────────

    @Test(expected = IllegalArgumentException::class)
    fun `parse rejects empty array`() {
        CommandResponseParser.parse(ByteArray(0))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `parse rejects single byte`() {
        CommandResponseParser.parse(byteArrayOf(0x04))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `parse rejects wrong msgType`() {
        CommandResponseParser.parse(byteArrayOf(0x02, 0x00))
    }

    @Test
    fun `unrecognized CMD status code maps to UnknownFirmwareStatus with correct statusByte`() {
        // 0x10 is outside the spec's defined range (0x01-0x0C, 0xFF) — must fall through to UnknownFirmwareStatus
        val err = CommandResponseParser.parseToError(byteArrayOf(0x04, 0x10))
        assertNotNull(err)
        assertTrue("Expected UnknownFirmwareStatus, got ${err!!::class.simpleName}", err is NfcUnlockError.UnknownFirmwareStatus)
        assertEquals(0x10, (err as NfcUnlockError.UnknownFirmwareStatus).statusByte)
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private inline fun <reified T : NfcUnlockError> assertError(status: Int) {
        val err = CommandResponseParser.parseToError(byteArrayOf(0x04, status.toByte()))
        assertNotNull("Expected error for CMD status 0x${status.toString(16)}", err)
        assertTrue("Expected ${T::class.simpleName}, got ${err!!::class.simpleName}",
            err is T)
    }
}
