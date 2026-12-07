package com.noke.nokemobilelibrary.phonekey.internal

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec

class EcSignatureFormatTest {

    private fun der(r: ByteArray, s: ByteArray): ByteArray {
        val body = byteArrayOf(0x02, r.size.toByte()) + r + byteArrayOf(0x02, s.size.toByte()) + s
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    @Test
    fun stripsSignByteAndPadsShortComponents() {
        val r = byteArrayOf(0x00, 0x80.toByte()) + ByteArray(31) { 1 } // 33 bytes with sign byte
        val s = byteArrayOf(0x05) // short component
        val raw = EcSignatureFormat.derToRaw(der(r, s))

        assertEquals(64, raw.size)
        assertArrayEquals(r.copyOfRange(1, 33), raw.copyOfRange(0, 32))
        assertArrayEquals(ByteArray(31) + byteArrayOf(0x05), raw.copyOfRange(32, 64))
    }

    @Test
    fun convertsRealP256Signatures() {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        repeat(20) {
            val sig = Signature.getInstance("SHA256withECDSA").run {
                initSign(kp.private); update(byteArrayOf(1, 2, 3)); sign()
            }
            assertEquals(64, EcSignatureFormat.derToRaw(sig).size)
        }
    }

    @Test
    fun rejectsMalformedInput() {
        assertThrows(IllegalArgumentException::class.java) { EcSignatureFormat.derToRaw(ByteArray(10)) }
        assertThrows(IllegalArgumentException::class.java) {
            EcSignatureFormat.derToRaw(der(ByteArray(33) { 1 }, byteArrayOf(1)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            EcSignatureFormat.derToRaw(byteArrayOf(0x30, 0x06, 0x02, 0x7F, 0x01, 0x02, 0x01, 0x01))
        }
    }
}
