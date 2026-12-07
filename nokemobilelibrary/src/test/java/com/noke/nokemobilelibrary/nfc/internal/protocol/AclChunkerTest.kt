package com.noke.nokemobilelibrary.nfc.internal.protocol

import org.junit.Assert.*
import org.junit.Test

/**
 * Unit tests for [AclChunker] verifying exact byte layout per spec
 *
 * Wire format under test:
 * - Chunk 0 : [0x01][idx][total][sig_64][aclCount][aclData ≤ 188B]
 * - Chunk 1+: [0x01][idx][total][aclCount][aclData ≤ 252B]
 * (NFC lock SRAM mailbox, same message format as previous hardware)
 */
class AclChunkerTest {

    // ── Helpers ─────────────────────────────────────────────────────────────

    /** 64 bytes of deterministic test signature (R||S). */
    private val testSignature = ByteArray(64) { it.toByte() }

    /** Helper to build aclBinary of a given size filled with a known pattern. */
    private fun aclOf(size: Int) = ByteArray(size) { (it and 0xFF).toByte() }

    // ── decodeSignature size validation ──────────────────────────────────────

    @Test
    fun `decodeSignature with wrong size throws`() {
        val shortSig = ByteArray(32)
        assertThrows(IllegalArgumentException::class.java) {
            // Use chunk() directly with wrong-size sig to test internal validation
            AclChunker.chunk(aclOf(10), shortSig)
        }
    }

    @Test
    fun `normaliseSignatureBytes passes through raw 64-byte R||S unchanged`() {
        val raw64 = ByteArray(64) { it.toByte() }
        val result = AclChunker.normaliseSignatureBytes(raw64)
        assertArrayEquals(raw64, result)
    }

    @Test
    fun `normaliseSignatureBytes converts 71-byte DER to raw 64-byte R||S`() {
        // 0x30 0x45 0x02 0x21 0x00 <r32> 0x02 0x20 <s32>  — R has leading 0x00 (rLen=33)
        val r = ByteArray(32) { (it + 1).toByte() }
        val s = ByteArray(32) { (it + 33).toByte() }
        val der = byteArrayOf(0x30, 0x45, 0x02, 0x21, 0x00) + r + byteArrayOf(0x02, 0x20) + s
        assertEquals(71, der.size)
        val result = AclChunker.normaliseSignatureBytes(der)
        assertEquals(64, result.size)
        assertArrayEquals(r, result.copyOfRange(0, 32))
        assertArrayEquals(s, result.copyOfRange(32, 64))
    }

    @Test
    fun `normaliseSignatureBytes converts 70-byte DER to raw 64-byte R||S`() {
        // 0x30 0x44 0x02 0x20 <r32> 0x02 0x20 <s32>  — no leading zero on either component
        val r = ByteArray(32) { (0x01 + it).toByte() }
        val s = ByteArray(32) { (0x21 + it).toByte() }
        val der = byteArrayOf(0x30, 0x44, 0x02, 0x20) + r + byteArrayOf(0x02, 0x20) + s
        assertEquals(70, der.size)
        val result = AclChunker.normaliseSignatureBytes(der)
        assertEquals(64, result.size)
        assertArrayEquals(r, result.copyOfRange(0, 32))
        assertArrayEquals(s, result.copyOfRange(32, 64))
    }

    @Test
    fun `normaliseSignatureBytes converts 72-byte DER (both components prefixed) to raw 64-byte R||S`() {
        // 0x30 0x46 0x02 0x21 0x00 <r32> 0x02 0x21 0x00 <s32>  — both R and S have leading 0x00
        val r = ByteArray(32) { (it + 1).toByte() }
        val s = ByteArray(32) { (it + 33).toByte() }
        val der = byteArrayOf(0x30, 0x46, 0x02, 0x21, 0x00) + r + byteArrayOf(0x02, 0x21, 0x00) + s
        assertEquals(72, der.size)
        val result = AclChunker.normaliseSignatureBytes(der)
        assertEquals(64, result.size)
        assertArrayEquals(r, result.copyOfRange(0, 32))
        assertArrayEquals(s, result.copyOfRange(32, 64))
    }

    @Test
    fun `normaliseSignatureBytes throws for unknown size`() {
        assertThrows(IllegalArgumentException::class.java) {
            AclChunker.normaliseSignatureBytes(ByteArray(32))
        }
    }

    @Test
    fun `chunk with empty aclBinary throws`() {
        assertThrows(IllegalArgumentException::class.java) {
            AclChunker.chunk(ByteArray(0), testSignature)
        }
    }

    // ── Single-chunk cases ────────────────────────────────────────────────────

    @Test
    fun `single chunk - 1 byte ACL has exactly one frame`() {
        val acl = aclOf(1)
        val chunks = AclChunker.chunk(acl, testSignature)
        assertEquals(1, chunks.size)
    }

    @Test
    fun `single chunk - MAX_ACL_FIRST_CHUNK bytes produces one frame`() {
        val acl = aclOf(AclChunker.MAX_ACL_FIRST_CHUNK)
        val chunks = AclChunker.chunk(acl, testSignature)
        assertEquals(1, chunks.size)
    }

    @Test
    fun `chunk 0 byte 0 is MSG_TYPE_ACL = 0x01`() {
        val chunks = AclChunker.chunk(aclOf(10), testSignature)
        assertEquals(0x01.toByte(), chunks[0][0])
    }

    @Test
    fun `chunk 0 chunkIndex is 0`() {
        val chunks = AclChunker.chunk(aclOf(10), testSignature)
        assertEquals(0.toByte(), chunks[0][1])
    }

    @Test
    fun `chunk 0 totalChunks is 1 for short ACL`() {
        val chunks = AclChunker.chunk(aclOf(10), testSignature)
        assertEquals(1.toByte(), chunks[0][2])
    }

    @Test
    fun `chunk 0 signature at bytes 3-66 matches input`() {
        val chunks = AclChunker.chunk(aclOf(10), testSignature)
        val frame = chunks[0]
        val extractedSig = frame.copyOfRange(3, 3 + AclChunker.SIGNATURE_SIZE)
        assertArrayEquals(testSignature, extractedSig)
    }

    @Test
    fun `chunk 0 aclByteCount byte at position 67 equals ACL size`() {
        val acl = aclOf(50)
        val chunks = AclChunker.chunk(acl, testSignature)
        val frame = chunks[0]
        val countByte = frame[3 + AclChunker.SIGNATURE_SIZE].toInt() and 0xFF
        assertEquals(50, countByte)
    }

    @Test
    fun `chunk 0 ACL data starts at byte 68 and matches input`() {
        val acl = aclOf(50)
        val chunks = AclChunker.chunk(acl, testSignature)
        val frame = chunks[0]
        val aclStart = 3 + AclChunker.SIGNATURE_SIZE + 1  // = 68
        val extractedAcl = frame.copyOfRange(aclStart, aclStart + 50)
        assertArrayEquals(acl, extractedAcl)
    }

    @Test
    fun `chunk 0 total frame size = 3 + 64 + 1 + aclSize`() {
        val aclSize = 100
        val chunks = AclChunker.chunk(aclOf(aclSize), testSignature)
        assertEquals(3 + 64 + 1 + aclSize, chunks[0].size)
    }

    // ── Two-chunk cases ──────────────────────────────────────────────────────

    @Test
    fun `ACL exceeding MAX_FIRST_CHUNK produces two chunks`() {
        val acl = aclOf(AclChunker.MAX_ACL_FIRST_CHUNK + 1)
        val chunks = AclChunker.chunk(acl, testSignature)
        assertEquals(2, chunks.size)
    }

    @Test
    fun `chunk 1 byte 0 is MSG_TYPE_ACL = 0x01`() {
        val acl = aclOf(AclChunker.MAX_ACL_FIRST_CHUNK + 1)
        assertEquals(0x01.toByte(), AclChunker.chunk(acl, testSignature)[1][0])
    }

    @Test
    fun `chunk 1 chunkIndex is 1`() {
        val acl = aclOf(AclChunker.MAX_ACL_FIRST_CHUNK + 1)
        assertEquals(1.toByte(), AclChunker.chunk(acl, testSignature)[1][1])
    }

    @Test
    fun `chunk 1 totalChunks is 2`() {
        val acl = aclOf(AclChunker.MAX_ACL_FIRST_CHUNK + 1)
        assertEquals(2.toByte(), AclChunker.chunk(acl, testSignature)[1][2])
    }

    @Test
    fun `chunk 1 has no signature field - aclByteCount at byte 3`() {
        val acl = aclOf(AclChunker.MAX_ACL_FIRST_CHUNK + 5)
        val chunk1 = AclChunker.chunk(acl, testSignature)[1]
        val countByte = chunk1[3].toInt() and 0xFF
        assertEquals(5, countByte)
    }

    @Test
    fun `chunk 1 ACL data starts at byte 4`() {
        val totalAcl = AclChunker.MAX_ACL_FIRST_CHUNK + 3
        val acl = aclOf(totalAcl)
        val chunk1 = AclChunker.chunk(acl, testSignature)[1]
        val remaining = acl.copyOfRange(AclChunker.MAX_ACL_FIRST_CHUNK, totalAcl)
        val extracted = chunk1.copyOfRange(4, 4 + remaining.size)
        assertArrayEquals(remaining, extracted)
    }

    @Test
    fun `chunk 1 total frame size = 3 + 1 + remainingAclSize`() {
        val aclSize = AclChunker.MAX_ACL_FIRST_CHUNK + 7
        val chunk1 = AclChunker.chunk(aclOf(aclSize), testSignature)[1]
        assertEquals(3 + 1 + 7, chunk1.size)
    }

    @Test
    fun `chunk 1 frame does NOT contain signature bytes`() {
        val acl = aclOf(AclChunker.MAX_ACL_FIRST_CHUNK + 10)
        val chunk1 = AclChunker.chunk(acl, testSignature)[1]
        // Frame should be 3+1+10=14 bytes; sig would require 64+3+1=68 bytes minimum
        assertTrue("Chunk 1 must not carry signature; expected size 14, got ${chunk1.size}",
            chunk1.size < 3 + AclChunker.SIGNATURE_SIZE)
    }

    // ── Max-size validation ───────────────────────────────────────────────────

    @Test
    fun `chunk 0 does not exceed MAILBOX_MAX_BYTES`() {
        val acl = aclOf(AclChunker.MAX_ACL_FIRST_CHUNK)
        val chunk0 = AclChunker.chunk(acl, testSignature)[0]
        assertTrue(chunk0.size <= AclChunker.MAILBOX_MAX_BYTES)
    }

    @Test
    fun `subsequent chunk does not exceed MAILBOX_MAX_BYTES`() {
        val aclSize = AclChunker.MAX_ACL_FIRST_CHUNK + AclChunker.MAX_ACL_SUBSEQUENT_CHUNK
        val chunks = AclChunker.chunk(aclOf(aclSize), testSignature)
        for (chunk in chunks) {
            assertTrue("Chunk size ${chunk.size} exceeds mailbox max",
                chunk.size <= AclChunker.MAILBOX_MAX_BYTES)
        }
    }

    // ── Constant values match spec ────────────────────────────────────────────

    @Test
    fun `SIGNATURE_SIZE is 64`() = assertEquals(64, AclChunker.SIGNATURE_SIZE)

    @Test
    fun `MAX_ACL_FIRST_CHUNK is 188`() = assertEquals(188, AclChunker.MAX_ACL_FIRST_CHUNK)

    @Test
    fun `MAX_ACL_SUBSEQUENT_CHUNK is 252`() = assertEquals(252, AclChunker.MAX_ACL_SUBSEQUENT_CHUNK)

    @Test
    fun `MAX_ACL_TOTAL_BYTES is 512`() = assertEquals(512, AclChunker.MAX_ACL_TOTAL_BYTES)

    @Test
    fun `spec max ACL of 512 bytes fits within three chunks without exceeding mailbox size`() {
        // Spec guarantees ACLs ≤ 512 bytes. Verify our implementation handles this in ≤3 chunks
        // without exceeding MAILBOX_MAX_BYTES on any individual frame.
        val chunks = AclChunker.chunk(aclOf(AclChunker.MAX_ACL_TOTAL_BYTES), testSignature)
        assertTrue("512B ACL must fit in ≤3 chunks, got ${chunks.size}", chunks.size <= 3)
        chunks.forEach { chunk ->
            assertTrue("No chunk may exceed ${AclChunker.MAILBOX_MAX_BYTES}B, got ${chunk.size}B",
                chunk.size <= AclChunker.MAILBOX_MAX_BYTES)
        }
    }

    // ── Three-chunk scenario ──────────────────────────────────────────────────

    @Test
    fun `ACL exceeding MAX_FIRST + MAX_SUBSEQUENT produces three chunks`() {
        val aclSize = AclChunker.MAX_ACL_FIRST_CHUNK + AclChunker.MAX_ACL_SUBSEQUENT_CHUNK + 1
        val chunks = AclChunker.chunk(aclOf(aclSize), testSignature)
        assertEquals(3, chunks.size)
    }

    @Test
    fun `three-chunk case chunk 2 has chunkIndex = 2`() {
        val aclSize = AclChunker.MAX_ACL_FIRST_CHUNK + AclChunker.MAX_ACL_SUBSEQUENT_CHUNK + 1
        val chunks = AclChunker.chunk(aclOf(aclSize), testSignature)
        assertEquals(2.toByte(), chunks[2][1])
    }

    @Test
    fun `three-chunk case all totalChunks fields equal 3`() {
        val aclSize = AclChunker.MAX_ACL_FIRST_CHUNK + AclChunker.MAX_ACL_SUBSEQUENT_CHUNK + 1
        val chunks = AclChunker.chunk(aclOf(aclSize), testSignature)
        chunks.forEach { chunk ->
            assertEquals("totalChunks must be 3 in every frame", 3.toByte(), chunk[2])
        }
    }

    // ── Data integrity across chunks ──────────────────────────────────────────

    @Test
    fun `reassembled ACL from single chunk equals original`() {
        val acl = aclOf(100)
        val chunk0 = AclChunker.chunk(acl, testSignature)[0]
        val aclStart = 3 + AclChunker.SIGNATURE_SIZE + 1  // byte 68
        val reassembled = chunk0.copyOfRange(aclStart, chunk0.size)
        assertArrayEquals(acl, reassembled)
    }

    @Test
    fun `reassembled ACL from two chunks equals original`() {
        val aclSize = AclChunker.MAX_ACL_FIRST_CHUNK + 100
        val acl = aclOf(aclSize)
        val chunks = AclChunker.chunk(acl, testSignature)

        val part0 = chunks[0].copyOfRange(3 + AclChunker.SIGNATURE_SIZE + 1, chunks[0].size)
        val part1 = chunks[1].copyOfRange(4, chunks[1].size)

        assertArrayEquals(acl, part0 + part1)
    }

    @Test
    fun `chunk 0 aclByteCount equals MAX_ACL_FIRST_CHUNK when ACL fills first chunk`() {
        val acl = aclOf(AclChunker.MAX_ACL_FIRST_CHUNK)
        val chunk0 = AclChunker.chunk(acl, testSignature)[0]
        val countByte = chunk0[3 + AclChunker.SIGNATURE_SIZE].toInt() and 0xFF
        assertEquals(AclChunker.MAX_ACL_FIRST_CHUNK, countByte)
    }

    @Test
    fun `subsequent chunk aclByteCount equals MAX when chunk is fully filled`() {
        val aclSize = AclChunker.MAX_ACL_FIRST_CHUNK + AclChunker.MAX_ACL_SUBSEQUENT_CHUNK
        val chunks = AclChunker.chunk(aclOf(aclSize), testSignature)
        val countByte = chunks[1][3].toInt() and 0xFF
        assertEquals(AclChunker.MAX_ACL_SUBSEQUENT_CHUNK, countByte)
    }

    @Test
    fun `reassembled ACL from three chunks equals original`() {
        // ACL larger than chunk 0 + chunk 1 capacity forces a third chunk
        val aclSize = AclChunker.MAX_ACL_FIRST_CHUNK + AclChunker.MAX_ACL_SUBSEQUENT_CHUNK + 50
        val acl = aclOf(aclSize)
        val chunks = AclChunker.chunk(acl, testSignature)
        assertEquals(3, chunks.size)

        // Extract ACL bytes from each chunk and reassemble
        val part0 = chunks[0].copyOfRange(3 + AclChunker.SIGNATURE_SIZE + 1, chunks[0].size)  // byte 68+
        val part1 = chunks[1].copyOfRange(4, chunks[1].size)                                   // byte 4+
        val part2 = chunks[2].copyOfRange(4, chunks[2].size)                                   // byte 4+

        assertArrayEquals("Reassembled ACL across 3 chunks must equal original", acl, part0 + part1 + part2)
    }

    // ── Custom mailboxMaxBytes (device-constrained NfcV transceive limit) ─────

    /**
     * Verifies that when a device's NfcV maxTransceiveLength is less than 260 bytes
     * (i.e. less than 256 data + 4 overhead), the chunker correctly caps each frame
     * to the effective limit.
     *
     * Example: device maxTransceiveLength = 259 → effectiveMailboxMaxBytes = 255
     *   maxFirstChunk      = 255 - 3 - 64 - 1 = 187 bytes
     *   maxSubsequentChunk = 255 - 3 - 1       = 251 bytes
     */
    @Test
    fun `custom mailboxMaxBytes - all frames stay within limit`() {
        val deviceEffectiveMax = 255  // simulates NfcV maxTransceiveLength 259 - 4 overhead
        val acl = aclOf(AclChunker.MAX_ACL_FIRST_CHUNK)  // 188 bytes — exactly 1 chunk at default max
        // With mailboxMaxBytes=255 the max first chunk is 187, so 188 bytes needs 2 chunks
        val chunks = AclChunker.chunk(acl, testSignature, mailboxMaxBytes = deviceEffectiveMax)
        for (chunk in chunks) {
            assertTrue(
                "Frame size ${chunk.size} exceeds device effective max $deviceEffectiveMax",
                chunk.size <= deviceEffectiveMax
            )
        }
    }

    @Test
    fun `custom mailboxMaxBytes - correct chunk count for reduced capacity`() {
        val deviceEffectiveMax = 255  // maxFirstChunk=187, maxSubsequent=251
        // 188 bytes ACL: chunk0 carries 187 bytes, chunk1 carries remaining 1 byte → 2 chunks
        val chunks = AclChunker.chunk(aclOf(188), testSignature, mailboxMaxBytes = deviceEffectiveMax)
        assertEquals(2, chunks.size)
    }

    @Test
    fun `custom mailboxMaxBytes - data integrity preserved`() {
        val deviceEffectiveMax = 255
        // 300-byte ACL: chunk0=187, chunk1=113 (300-187) → 2 chunks
        val aclSize = 300
        val acl = aclOf(aclSize)
        val chunks = AclChunker.chunk(acl, testSignature, mailboxMaxBytes = deviceEffectiveMax)
        assertEquals(2, chunks.size)
        val part0 = chunks[0].copyOfRange(3 + AclChunker.SIGNATURE_SIZE + 1, chunks[0].size)
        val part1 = chunks[1].copyOfRange(4, chunks[1].size)
        assertArrayEquals(acl, part0 + part1)
    }

    @Test
    fun `custom mailboxMaxBytes - default 256 behaviour unchanged`() {
        // Calling with explicit default must produce the same result as omitting the parameter
        val acl = aclOf(100)
        val chunksDefault  = AclChunker.chunk(acl, testSignature)
        val chunksExplicit = AclChunker.chunk(acl, testSignature, mailboxMaxBytes = AclChunker.MAILBOX_MAX_BYTES)
        assertEquals(chunksDefault.size, chunksExplicit.size)
        for (i in chunksDefault.indices) {
            assertArrayEquals(chunksDefault[i], chunksExplicit[i])
        }
    }

    @Test
    fun `custom mailboxMaxBytes too small throws`() {
        assertThrows(IllegalArgumentException::class.java) {
            // Minimum frame capacity = 3 (header) + 64 (sig) + 1 (count) + 1 (ACL byte) = 69
            AclChunker.chunk(aclOf(10), testSignature, mailboxMaxBytes = 68)
        }
    }

    @Test
    fun `custom mailboxMaxBytes above 256 throws to prevent count-byte overflow`() {
        assertThrows(IllegalArgumentException::class.java) {
            AclChunker.chunk(aclOf(10), testSignature, mailboxMaxBytes = 257)
        }
    }

    @Test
    fun `truncated DER signature throws IllegalArgumentException`() {
        // SEQUENCE header claims an R component of 32 bytes but the input ends right after the length byte.
        val truncated = byteArrayOf(0x30, 0x08, 0x02, 0x20, 0x01, 0x02, 0x01, 0x01)
        assertThrows(IllegalArgumentException::class.java) {
            AclChunker.normaliseSignatureBytes(truncated)
        }
    }
}
