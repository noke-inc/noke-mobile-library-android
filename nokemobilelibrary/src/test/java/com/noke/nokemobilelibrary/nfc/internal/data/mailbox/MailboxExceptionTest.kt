package com.noke.nokemobilelibrary.nfc.internal.data.mailbox

import org.junit.Assert.*
import org.junit.Test

/**
 * Unit tests for [MailboxException] verifying each subclass exists with the
 * expected type hierarchy and human-readable diagnostic messages.
 *
 * Clear exception messages are critical for diagnosing NFC hardware failures
 * in production logs without exposing raw tag bytes.
 */
class MailboxExceptionTest {

    // ── Type hierarchy ────────────────────────────────────────────────────────

    @Test
    fun `all MailboxException subclasses extend RuntimeException`() {
        assertTrue(MailboxException.TagLost() is RuntimeException)
        assertTrue(MailboxException.MailboxBusy(3) is RuntimeException)
        assertTrue(MailboxException.MailboxTimeout(5_000L) is RuntimeException)
        assertTrue(MailboxException.WriteError("test") is RuntimeException)
        assertTrue(MailboxException.ReadError("test") is RuntimeException)
        assertTrue(MailboxException.MailboxDisabled() is RuntimeException)
        assertTrue(MailboxException.UnexpectedResponse("test") is RuntimeException)
    }

    @Test
    fun `all MailboxException subclasses extend MailboxException`() {
        assertTrue(MailboxException.TagLost() is MailboxException)
        assertTrue(MailboxException.MailboxBusy(3) is MailboxException)
        assertTrue(MailboxException.MailboxTimeout(5_000L) is MailboxException)
        assertTrue(MailboxException.WriteError("test") is MailboxException)
        assertTrue(MailboxException.ReadError("test") is MailboxException)
        assertTrue(MailboxException.MailboxDisabled() is MailboxException)
        assertTrue(MailboxException.UnexpectedResponse("test") is MailboxException)
    }

    // ── Message content (no raw tag data) ────────────────────────────────────

    @Test
    fun `TagLost message contains descriptive text`() {
        val ex = MailboxException.TagLost()
        assertNotNull(ex.message)
        assertTrue("TagLost message should mention tag", ex.message!!.contains("tag", ignoreCase = true))
    }

    @Test
    fun `MailboxBusy message includes retry count`() {
        val ex = MailboxException.MailboxBusy(7)
        assertNotNull(ex.message)
        assertTrue("MailboxBusy message should include retry count 7", ex.message!!.contains("7"))
    }

    @Test
    fun `MailboxTimeout message includes timeout value`() {
        val ex = MailboxException.MailboxTimeout(3_000L)
        assertNotNull(ex.message)
        assertTrue("MailboxTimeout message should include 3000", ex.message!!.contains("3000"))
    }

    @Test
    fun `WriteError message includes provided detail`() {
        val ex = MailboxException.WriteError("WRITE_SRAM block 0x00 failed response=0101")
        assertNotNull(ex.message)
        assertTrue(ex.message!!.contains("WRITE_SRAM"))
    }

    @Test
    fun `ReadError message includes provided detail`() {
        val ex = MailboxException.ReadError("READ_SRAM block 0x00 failed")
        assertNotNull(ex.message)
        assertTrue(ex.message!!.contains("READ_SRAM"))
    }

    @Test
    fun `MailboxDisabled message mentions SRAM_ENABLED`() {
        val ex = MailboxException.MailboxDisabled()
        assertNotNull(ex.message)
        assertTrue("MailboxDisabled message should mention SRAM_ENABLED", ex.message!!.contains("SRAM_ENABLED"))
    }

    @Test
    fun `UnexpectedResponse message includes provided detail`() {
        val ex = MailboxException.UnexpectedResponse("0x04 instead of 0x02")
        assertNotNull(ex.message)
        assertTrue(ex.message!!.contains("0x04"))
    }

    // ── Sealed class exhaustion check ─────────────────────────────────────────

    @Test
    fun `MailboxException can be matched exhaustively`() {
        // Verifies that the when expression compiles for all subclasses — if a new
        // subclass is added without updating callers, this test will fail to compile.
        fun describe(e: MailboxException): String = when (e) {
            is MailboxException.TagLost             -> "tag-lost"
            is MailboxException.MailboxBusy         -> "busy"
            is MailboxException.MailboxTimeout      -> "timeout"
            is MailboxException.WriteError          -> "write-error"
            is MailboxException.ReadError           -> "read-error"
            is MailboxException.MailboxDisabled     -> "disabled"
            is MailboxException.UnexpectedResponse  -> "unexpected"
        }
        assertEquals("tag-lost", describe(MailboxException.TagLost()))
        assertEquals("disabled", describe(MailboxException.MailboxDisabled()))
    }
}
