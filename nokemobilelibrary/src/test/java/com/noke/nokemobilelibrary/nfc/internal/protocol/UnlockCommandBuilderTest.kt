package com.noke.nokemobilelibrary.nfc.internal.protocol

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Unit tests for [UnlockCommandBuilder] verifying exact byte layout per spec
 *
 * Command format (17 bytes, what is signed):
 *   [0x00 unlock][nonce_8B][timestamp_8B]
 *
 * Full CMD frame (83 bytes, written to mailbox):
 *   [0x03][sig_64][cmdLen_1B][command_17B]
 */
class UnlockCommandBuilderTest {

    private val testNonce8  = ByteArray(8) { (it + 1).toByte() }    // 01 02 03 04 05 06 07 08
    private val testSig64   = ByteArray(64) { (it and 0xFF).toByte() }
    private val testEpoch   = 1_700_000_000L

    // ── buildCommand — size and layout ────────────────────────────────────────

    @Test
    fun `buildCommand returns exactly 17 bytes`() {
        val cmd = UnlockCommandBuilder.buildCommand(
            nonce8 = testNonce8, epochSeconds = testEpoch)
        assertEquals(17, cmd.size)
    }

    @Test
    fun `buildCommand byte 0 is CMD_ID_UNLOCK = 0x00`() {
        val cmd = UnlockCommandBuilder.buildCommand(
            nonce8 = testNonce8, epochSeconds = testEpoch)
        assertEquals(0x00.toByte(), cmd[0])
    }

    @Test
    fun `buildCommand byte 0 is CMD_ID_LOCK = 0x01 when specified`() {
        val cmd = UnlockCommandBuilder.buildCommand(
            commandId = UnlockCommandBuilder.CMD_ID_LOCK,
            nonce8 = testNonce8, epochSeconds = testEpoch)
        assertEquals(0x01.toByte(), cmd[0])
    }

    @Test
    fun `buildCommand nonce at bytes 1-8 matches input`() {
        val cmd = UnlockCommandBuilder.buildCommand(
            nonce8 = testNonce8, epochSeconds = testEpoch)
        val extractedNonce = cmd.copyOfRange(1, 9)
        assertArrayEquals(testNonce8, extractedNonce)
    }

    @Test
    fun `buildCommand timestamp at bytes 9-16 is big-endian epoch`() {
        val cmd = UnlockCommandBuilder.buildCommand(
            nonce8 = testNonce8, epochSeconds = testEpoch)
        val tsBytes = cmd.copyOfRange(9, 17)
        val ts = ByteBuffer.wrap(tsBytes).order(ByteOrder.BIG_ENDIAN).long
        assertEquals(testEpoch, ts)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `buildCommand rejects nonce shorter than 8 bytes`() {
        UnlockCommandBuilder.buildCommand(
            nonce8 = ByteArray(4), epochSeconds = testEpoch)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `buildCommand rejects nonce longer than 8 bytes`() {
        UnlockCommandBuilder.buildCommand(
            nonce8 = ByteArray(16), epochSeconds = testEpoch)
    }

    // ── assembleFrame — size and layout ──────────────────────────────────────

    @Test
    fun `assembleFrame returns exactly 83 bytes`() {
        val cmd   = UnlockCommandBuilder.buildCommand(nonce8 = testNonce8, epochSeconds = testEpoch)
        val frame = UnlockCommandBuilder.assembleFrame(cmd, testSig64)
        assertEquals(83, frame.size)
    }

    @Test
    fun `assembleFrame byte 0 is MSG_TYPE_CMD = 0x03`() {
        val cmd   = UnlockCommandBuilder.buildCommand(nonce8 = testNonce8, epochSeconds = testEpoch)
        val frame = UnlockCommandBuilder.assembleFrame(cmd, testSig64)
        assertEquals(0x03.toByte(), frame[0])
    }

    @Test
    fun `assembleFrame signature at bytes 1-64 matches input`() {
        val cmd   = UnlockCommandBuilder.buildCommand(nonce8 = testNonce8, epochSeconds = testEpoch)
        val frame = UnlockCommandBuilder.assembleFrame(cmd, testSig64)
        val extractedSig = frame.copyOfRange(1, 65)
        assertArrayEquals(testSig64, extractedSig)
    }

    @Test
    fun `assembleFrame cmdLen byte at position 65 equals 17`() {
        val cmd   = UnlockCommandBuilder.buildCommand(nonce8 = testNonce8, epochSeconds = testEpoch)
        val frame = UnlockCommandBuilder.assembleFrame(cmd, testSig64)
        assertEquals(17, frame[65].toInt() and 0xFF)
    }

    @Test
    fun `assembleFrame command bytes at positions 66-82 match input`() {
        val cmd   = UnlockCommandBuilder.buildCommand(nonce8 = testNonce8, epochSeconds = testEpoch)
        val frame = UnlockCommandBuilder.assembleFrame(cmd, testSig64)
        val extractedCmd = frame.copyOfRange(66, 83)
        assertArrayEquals(cmd, extractedCmd)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `assembleFrame rejects command with wrong size`() {
        UnlockCommandBuilder.assembleFrame(ByteArray(14), testSig64)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `assembleFrame rejects signature with wrong size`() {
        val cmd = UnlockCommandBuilder.buildCommand(nonce8 = testNonce8, epochSeconds = testEpoch)
        UnlockCommandBuilder.assembleFrame(cmd, ByteArray(32))
    }

    // ── Constants match spec ──────────────────────────────────────────────────

    @Test fun `NONCE_SIZE is 8`()        = assertEquals(8, UnlockCommandBuilder.NONCE_SIZE)
    @Test fun `COMMAND_SIZE is 17`()     = assertEquals(17, UnlockCommandBuilder.COMMAND_SIZE)
    @Test fun `SIGNATURE_SIZE is 64`()   = assertEquals(64, UnlockCommandBuilder.SIGNATURE_SIZE)
    @Test fun `FULL_FRAME_SIZE is 83`()  = assertEquals(83, UnlockCommandBuilder.FULL_FRAME_SIZE)

    // ── End-to-end field integrity ────────────────────────────────────────────

    /**
     * Full round-trip: build 17-byte command then assemble 83-byte frame, then
     * verify EVERY byte position per spec.
     *
     * Frame layout:
     *   byte 0     : 0x03 (MSG_TYPE_CMD)
     *   bytes 1-64 : 64-byte R||S signature
     *   byte 65    : cmdLen = 17 (0x11)
     *   byte 66    : commandId = 0x00 (UNLOCK)
     *   bytes 67-74: 8-byte nonce (from ACL_RESP)
     *   bytes 75-82: 8-byte timestamp (big-endian Unix epoch seconds)
     */
    @Test
    fun `full round-trip - all byte positions match spec`() {
        val nonce  = ByteArray(8) { (0x10 + it).toByte() }
        val epoch  = 1_783_705_810L
        val sig    = ByteArray(64) { (it and 0xFF).toByte() }

        val cmd   = UnlockCommandBuilder.buildCommand(nonce8 = nonce, epochSeconds = epoch)
        val frame = UnlockCommandBuilder.assembleFrame(cmd, sig)

        // ── Frame header ──
        assertEquals("byte 0 = MSG_TYPE_CMD",  0x03.toByte(), frame[0])

        // ── Signature bytes 1-64 ──
        assertArrayEquals("bytes 1-64 = R||S signature", sig, frame.copyOfRange(1, 65))

        // ── cmdLen byte 65 ──
        assertEquals("byte 65 = cmdLen (17)", 17, frame[65].toInt() and 0xFF)

        // ── Command byte 66 (commandId) ──
        assertEquals("byte 66 = CMD_ID_UNLOCK", 0x00.toByte(), frame[66])

        // ── Nonce bytes 67-74 ──
        assertArrayEquals("bytes 67-74 = nonce", nonce, frame.copyOfRange(67, 75))

        // ── Timestamp bytes 75-82 (big-endian 64-bit) ──
        val ts = ByteBuffer.wrap(frame.copyOfRange(75, 83)).order(ByteOrder.BIG_ENDIAN).long
        assertEquals("bytes 75-82 = epoch seconds", epoch, ts)
    }
}
