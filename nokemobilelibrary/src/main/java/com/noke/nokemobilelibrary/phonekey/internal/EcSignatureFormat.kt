package com.noke.nokemobilelibrary.phonekey.internal

/**
 * Converts ECDSA signatures between the ASN.1 DER form produced by the Android Keystore and the
 * raw fixed-width R||S form required by the lock firmware command protocol.
 */
internal object EcSignatureFormat {

    private const val P256_COMPONENT_LENGTH = 32

    /**
     * Convert a DER-encoded ECDSA P-256 signature to raw 64-byte R||S (big-endian, zero-padded).
     *
     * @throws IllegalArgumentException if [der] is not a well-formed DER ECDSA signature.
     */
    fun derToRaw(der: ByteArray): ByteArray {
        require(der.size >= 8 && der[0] == 0x30.toByte()) { "Not a DER SEQUENCE" }
        var pos = 2 // skip SEQUENCE tag + (single-byte) length

        require(der[pos] == 0x02.toByte()) { "Expected INTEGER tag for R" }
        pos++
        val rLen = der[pos++].toInt() and 0xFF
        require(rLen > 0 && pos + rLen < der.size) { "Invalid R length" }
        val r = der.copyOfRange(pos, pos + rLen)
        pos += rLen

        require(der[pos] == 0x02.toByte()) { "Expected INTEGER tag for S" }
        pos++
        val sLen = der[pos++].toInt() and 0xFF
        require(sLen > 0 && pos + sLen <= der.size) { "Invalid S length" }
        val s = der.copyOfRange(pos, pos + sLen)

        return padToFixedWidth(r) + padToFixedWidth(s)
    }

    private fun padToFixedWidth(value: ByteArray): ByteArray {
        // DER adds a leading 0x00 when the high bit is set
        val trimmed = if (value.size > 1 && value[0] == 0x00.toByte()) value.copyOfRange(1, value.size) else value
        require(trimmed.size <= P256_COMPONENT_LENGTH) { "ECDSA component too large for P-256" }
        return ByteArray(P256_COMPONENT_LENGTH - trimmed.size) + trimmed
    }
}
