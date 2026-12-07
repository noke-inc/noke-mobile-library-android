package com.noke.nokemobilelibrary.phonekey

import com.noke.nokemobilelibrary.phonekey.models.BulkAclEnvelope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests return 0 from SystemClock.elapsedRealtime(), so the anchor below sets the elapsed seconds. */
class AclElapsedValidityTest {

    private fun envelope(validForSeconds: Long, elapsedSeconds: Long, issuedAt: Long = 1_000L) = BulkAclEnvelope(
        lockMac = "AA:BB:CC:DD:EE:FF",
        aclBinary = "",
        aclSignature = "",
        issuedAt = issuedAt,
        expiresAt = issuedAt + validForSeconds,
        storedElapsedRealtimeMs = -elapsedSeconds * 1000,
    )

    @Test
    fun validWhileElapsedTimeIsWithinWindow() {
        assertTrue(envelope(validForSeconds = 3_600, elapsedSeconds = 3_599).isValid)
    }

    @Test
    fun expiredOnceElapsedTimeReachesWindow() {
        assertFalse(envelope(validForSeconds = 3_600, elapsedSeconds = 3_600).isValid)
    }

    @Test
    fun wallClockExpiryInThePastDoesNotInvalidateAnAcl() {
        // expiresAt (epoch 4600s) is long past by the device clock, yet the window has not elapsed.
        assertTrue(envelope(validForSeconds = 3_600, elapsedSeconds = 10).isValid)
    }

    @Test
    fun timeUntilExpirationIsRemainingWindow() {
        assertEquals(3_000_000L, envelope(validForSeconds = 3_600, elapsedSeconds = 600).timeUntilExpiration)
        assertEquals(0L, envelope(validForSeconds = 60, elapsedSeconds = 600).timeUntilExpiration)
    }
}
