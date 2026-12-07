package com.noke.nokemobilelibrary

import com.noke.nokemobilelibrary.enums.NokeEncryptionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NokeDeviceTypeTest {

    private fun device(version: String) = NokeDevice("lock", "AA:BB:CC:DD:EE:FF").apply { setVersion(version) }

    @Test
    fun infiniteIsDetectedFromHardwareVersion3A() {
        val noke = device("3A-1.2.3")
        assertTrue(noke.isInfinite)
        assertTrue(noke.isSigningDevice)
        assertFalse(noke.isNokeIon2)
        assertEquals(NokeEncryptionType.SIGNING, noke.encryptionType)
    }

    @Test
    fun ion2RemainsASigningDevice() {
        listOf("5E-1.0.0", "E5-1.0.0").forEach {
            val noke = device(it)
            assertTrue(noke.isNokeIon2)
            assertFalse(noke.isInfinite)
            assertTrue(noke.isSigningDevice)
            assertEquals(NokeEncryptionType.SIGNING, noke.encryptionType)
        }
    }

    @Test
    fun legacyLocksAreNotSigningDevices() {
        listOf("1A-1.0.0", "2P-1.0.0", "4K-1.0.0").forEach {
            val noke = device(it)
            assertFalse(noke.isInfinite)
            assertFalse(noke.isSigningDevice)
            assertEquals(NokeEncryptionType.ENCRYPTION, noke.encryptionType)
        }
    }

    @Test
    fun missingOrShortVersionIsNotInfinite() {
        assertFalse(NokeDevice.isInfiniteHardware(null))
        assertFalse(NokeDevice.isInfiniteHardware("3"))
    }
}
