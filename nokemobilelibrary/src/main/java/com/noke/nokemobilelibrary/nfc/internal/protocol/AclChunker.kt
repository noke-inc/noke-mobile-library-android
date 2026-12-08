package com.noke.nokemobilelibrary.nfc.internal.protocol

import android.util.Base64

/**
 * Splits an ACL binary + signature into NFC lock SRAM mailbox chunk frames.
 *
 * ### Chunk 0 (always carries the 64-byte R||S ACL signature)
 * ```
 * Byte 0       : 0x01              Message Type = ACL_CHUNK
 * Byte 1       : chunkIndex        0-based (= 0)
 * Byte 2       : totalChunks
 * Bytes 3–66   : R||S signature    64 bytes (ALWAYS in Chunk 0)
 * Byte 67      : aclByteCount      count of ACL bytes in this chunk (≤ 188)
 * Bytes 68–255 : aclData           first slice of aclBinary
 * ```
 * Max ACL bytes in Chunk 0 = 256 − 3 (header) − 64 (sig) − 1 (count) = **188**
 *
 * ### Chunk 1+ (no signature)
 * ```
 * Byte 0   : 0x01              Message Type = ACL_CHUNK
 * Byte 1   : chunkIndex        1-based
 * Byte 2   : totalChunks
 * Byte 3   : aclByteCount      count of ACL bytes in this chunk (≤ 252)
 * Bytes 4+ : aclData           remaining slices of aclBinary
 * ```
 * Max ACL bytes per Chunk 1+ = 256 − 3 (header) − 1 (count) = **252**
 *
 * ## Usage
 * ```kotlin
 * val aclBinary = AclChunker.decodeAclBinary(envelope.aclBinary)
 * val signature = AclChunker.decodeSignature(envelope.aclSignature)   // R||S 64 bytes
 * val chunks    = AclChunker.chunk(aclBinary, signature)
 * chunks.forEach { frame -> mailbox.writeChunk(frame) }
 * ```
 *
 * This class is stateless. Only [decodeAclBinary] and [decodeSignature] use `android.util.Base64`;
 * [chunk] and [normaliseSignatureBytes] are pure Kotlin and run on the JVM without Robolectric.
 */
internal object AclChunker {

    /** Lock SRAM mailbox maximum frame size in bytes. */
    const val MAILBOX_MAX_BYTES = 256

    /** Common header size for every chunk (msgType + chunkIndex + totalChunks). */
    private const val HEADER_BYTES = 3

    /** Fixed size of the R||S ACL signature embedded in Chunk 0. */
    const val SIGNATURE_SIZE = 64

    /**
     * Maximum ACL bytes that can travel in Chunk 0 (signature chunk).
     * 256 − 3 (header) − 64 (sig) − 1 (aclByteCount) = 188
     */
    const val MAX_ACL_FIRST_CHUNK = MAILBOX_MAX_BYTES - HEADER_BYTES - SIGNATURE_SIZE - 1  // 188

    /**
     * Maximum ACL bytes that can travel in Chunk 1+ (no signature).
     * 256 − 3 (header) − 1 (aclByteCount) = 252
     */
    const val MAX_ACL_SUBSEQUENT_CHUNK = MAILBOX_MAX_BYTES - HEADER_BYTES - 1              // 252

    /**
     * Maximum ACL total size per spec.
     *
     * "ACLs are limited to 512 bytes in total so this [three-chunk] limit should never be reached."
     *
     * 512 bytes ≤ MAX_ACL_FIRST_CHUNK + 2 × MAX_ACL_SUBSEQUENT_CHUNK = 188 + 504 = 692 bytes,
     * so the three-chunk capacity comfortably covers the spec maximum.
     */
    const val MAX_ACL_TOTAL_BYTES = 512

    /** Message type byte for an ACL chunk frame. */
    private const val MSG_TYPE_ACL_CHUNK: Byte = 0x01

    // ── Public API ───────────────────────────────────────────────────────────

    /**
     * Decode [aclBinaryBase64] from Base64 to raw bytes.
     *
     * @throws IllegalArgumentException if [aclBinaryBase64] is blank.
     */
    fun decodeAclBinary(aclBinaryBase64: String): ByteArray {
        require(aclBinaryBase64.isNotBlank()) { "aclBinaryBase64 must not be blank" }
        return Base64.decode(aclBinaryBase64, Base64.DEFAULT)
    }

    /**
     * Decode [aclSignatureBase64] from Base64 to raw R||S bytes (always 64 bytes).
     *
     * Accepts two formats:
     * - **Raw R||S** – already 64 bytes; returned as-is.
     * - **DER-encoded** – starts with 0x30; R and S are extracted and each
     *   normalised to 32 bytes (leading zero-padding bytes stripped, short
     *   values left-padded).
     *
     * @throws IllegalArgumentException if input is blank or cannot be decoded.
     */
    fun decodeSignature(aclSignatureBase64: String): ByteArray {
        require(aclSignatureBase64.isNotBlank()) { "aclSignatureBase64 must not be blank" }
        val decoded = Base64.decode(aclSignatureBase64, Base64.DEFAULT)
        return normaliseSignatureBytes(decoded)
    }

    /**
     * Normalise a decoded signature byte array to raw 64-byte R||S.
     *
     * Accepts:
     * - **Raw R||S** – exactly 64 bytes; returned as-is.
     * - **DER-encoded** – starts with 0x30; converted via [derToRaw].
     *
     * Exposed as `internal` so JVM unit tests can call it directly without
     * going through `android.util.Base64` (which is a stub in JVM tests).
     */
    internal fun normaliseSignatureBytes(bytes: ByteArray): ByteArray = when {
        bytes.size == SIGNATURE_SIZE -> bytes
        bytes.isNotEmpty() && bytes[0] == 0x30.toByte() -> derToRaw(bytes)
        else -> throw IllegalArgumentException(
            "ACL signature must be a 64-byte raw R||S or DER-encoded ECDSA signature, got ${bytes.size} bytes"
        )
    }

    /**
     * Convert a DER-encoded ECDSA signature to raw 64-byte R||S.
     *
     * DER layout: `0x30 <totalLen> 0x02 <rLen> <rBytes> 0x02 <sLen> <sBytes>`
     */
    private fun derToRaw(der: ByteArray): ByteArray {
        require(der.size >= 8 && der[0] == 0x30.toByte()) { "Not a valid DER ECDSA signature" }
        var offset = 2  // skip SEQUENCE tag + total-length byte
        require(offset < der.size && der[offset] == 0x02.toByte()) { "Expected INTEGER tag for R in DER signature" }
        offset++
        require(offset < der.size) { "Truncated DER ECDSA signature" }
        val rLen = der[offset++].toInt() and 0xFF
        require(offset + rLen < der.size) { "Truncated DER ECDSA signature" }
        val rBytes = der.copyOfRange(offset, offset + rLen)
        offset += rLen
        require(offset < der.size && der[offset] == 0x02.toByte()) { "Expected INTEGER tag for S in DER signature" }
        offset++
        require(offset < der.size) { "Truncated DER ECDSA signature" }
        val sLen = der[offset++].toInt() and 0xFF
        require(offset + sLen <= der.size) { "Truncated DER ECDSA signature" }
        val sBytes = der.copyOfRange(offset, offset + sLen)
        return integerToFixed32(rBytes) + integerToFixed32(sBytes)
    }

    /**
     * Normalise a DER ASN.1 INTEGER component to exactly 32 bytes.
     *
     * DER INTEGER values may carry a leading `0x00` byte to indicate a positive
     * number when the high bit is set.  That extra byte is stripped here; values
     * shorter than 32 bytes are left-padded with zeros.
     */
    private fun integerToFixed32(bytes: ByteArray): ByteArray {
        val stripped = if (bytes.size > 32 && bytes[0] == 0x00.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
        require(stripped.size <= 32) { "ECDSA component too large: ${stripped.size} bytes" }
        return if (stripped.size == 32) stripped else ByteArray(32 - stripped.size) + stripped
    }

    /**
     * Split [aclBinary] and [signature] into ordered chunk frames per spec.
     *
     * - Chunk 0 includes [signature] at bytes 3–66 then ACL data from byte 68.
     * - Chunk 1+ contains only ACL data (no signature).
     *
     * @param aclBinary       Raw ACL binary from [decodeAclBinary].
     * @param signature       64-byte R||S signature from [decodeSignature].
     * @param mailboxMaxBytes Maximum bytes per frame.  Defaults to [MAILBOX_MAX_BYTES] (256).
     *                        Pass [com.noke.nokemobilelibrary.nfc.internal.data.mailbox.NfcMailbox.effectiveMailboxMaxBytes]
     *                        to account for the NfcV transceive overhead on the current device.
     * @return Ordered list of chunk frames; never empty.
     * @throws IllegalArgumentException if sizes are invalid.
     */
    fun chunk(
        aclBinary: ByteArray,
        signature: ByteArray,
        mailboxMaxBytes: Int = MAILBOX_MAX_BYTES
    ): List<ByteArray> {
        require(aclBinary.isNotEmpty()) { "aclBinary must not be empty" }
        require(signature.size == SIGNATURE_SIZE) {
            "signature must be exactly $SIGNATURE_SIZE bytes, got ${signature.size}"
        }
        // Minimum frame capacity: header(3) + sig(64) + count(1) + at least 1 ACL byte = 69
        val minCapacity = HEADER_BYTES + SIGNATURE_SIZE + 1 + 1
        require(mailboxMaxBytes in minCapacity..MAILBOX_MAX_BYTES) {
            "mailboxMaxBytes $mailboxMaxBytes must be between $minCapacity and $MAILBOX_MAX_BYTES"
        }

        // Effective per-chunk ACL limits derived from the caller-supplied frame capacity.
        val maxFirstChunk      = mailboxMaxBytes - HEADER_BYTES - SIGNATURE_SIZE - 1
        val maxSubsequentChunk = mailboxMaxBytes - HEADER_BYTES - 1

        val frames = mutableListOf<ByteArray>()
        var offset = 0

        // Pre-compute total chunk count so every frame carries the correct totalChunks
        val firstSlice = minOf(aclBinary.size, maxFirstChunk)
        val remaining  = aclBinary.size - firstSlice
        val subsequent = ceilDiv(remaining, maxSubsequentChunk)
        val totalChunks = 1 + subsequent
        require(totalChunks <= 255) {
            "ACL data too large: would need $totalChunks chunks (max 255)"
        }

        // ── Chunk 0 ────────────────────────────────────────────────────────
        val firstAcl = aclBinary.copyOfRange(0, firstSlice)
        // Layout: [msgType][idx][total][sig_64][aclCount][aclData]
        val chunk0 = ByteArray(HEADER_BYTES + SIGNATURE_SIZE + 1 + firstAcl.size)
        chunk0[0] = MSG_TYPE_ACL_CHUNK
        chunk0[1] = 0
        chunk0[2] = totalChunks.toByte()
        signature.copyInto(chunk0, destinationOffset = HEADER_BYTES)                    // bytes 3-66
        chunk0[HEADER_BYTES + SIGNATURE_SIZE] = firstAcl.size.toByte()                  // byte 67
        firstAcl.copyInto(chunk0, destinationOffset = HEADER_BYTES + SIGNATURE_SIZE + 1) // byte 68+
        frames.add(chunk0)
        offset = firstSlice

        // ── Chunk 1+ ───────────────────────────────────────────────────────
        var chunkIdx = 1
        while (offset < aclBinary.size) {
            val sliceSize = minOf(aclBinary.size - offset, maxSubsequentChunk)
            val aclSlice  = aclBinary.copyOfRange(offset, offset + sliceSize)
            // Layout: [msgType][idx][total][aclCount][aclData]
            val chunkN = ByteArray(HEADER_BYTES + 1 + sliceSize)
            chunkN[0] = MSG_TYPE_ACL_CHUNK
            chunkN[1] = chunkIdx.toByte()
            chunkN[2] = totalChunks.toByte()
            chunkN[3] = sliceSize.toByte()                                              // byte 3
            aclSlice.copyInto(chunkN, destinationOffset = HEADER_BYTES + 1)             // byte 4+
            frames.add(chunkN)
            offset   += sliceSize
            chunkIdx++
        }

        return frames
    }

    // ── Internal helpers ─────────────────────────────────────────────────────

    /** Integer ceiling division without floating-point conversions. */
    private fun ceilDiv(a: Int, b: Int): Int = if (b == 0) 0 else (a + b - 1) / b
}
