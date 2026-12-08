package com.noke.nokemobilelibrary.nfc.internal.data.mailbox

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/**
 * Unit tests for [ExponentialBackoff] verifying polling-delay behaviour used
 * by [Ntp53x2Mailbox] when waiting for SRAM_DATA_READY and PT_TRANSFER_DIR transitions.
 */
class ExponentialBackoffTest {

    // ── Default construction ──────────────────────────────────────────────────

    @Test
    fun `default delays are 30 60 100 ms`() {
        val backoff = ExponentialBackoff()
        assertEquals(listOf(30L, 60L, 100L), backoff.delaysMs)
    }

    @Test
    fun `default maxRetries equals number of delay entries`() {
        val backoff = ExponentialBackoff()
        assertEquals(3, backoff.maxRetries)
    }

    // ── delayFor ─────────────────────────────────────────────────────────────

    @Test
    fun `delayFor attempt 0 returns 30 ms`() {
        assertEquals(30L, ExponentialBackoff().delayFor(0))
    }

    @Test
    fun `delayFor attempt 1 returns 60 ms`() {
        assertEquals(60L, ExponentialBackoff().delayFor(1))
    }

    @Test
    fun `delayFor attempt 2 returns 100 ms`() {
        assertEquals(100L, ExponentialBackoff().delayFor(2))
    }

    @Test
    fun `delayFor beyond list size repeats last delay`() {
        val backoff = ExponentialBackoff()
        assertEquals(100L, backoff.delayFor(3))
        assertEquals(100L, backoff.delayFor(10))
        assertEquals(100L, backoff.delayFor(99))
    }

    @Test
    fun `delayFor works with custom delays`() {
        val backoff = ExponentialBackoff(delaysMs = listOf(10L, 50L, 500L))
        assertEquals(10L, backoff.delayFor(0))
        assertEquals(50L, backoff.delayFor(1))
        assertEquals(500L, backoff.delayFor(2))
        assertEquals(500L, backoff.delayFor(3))  // repeats last
    }

    // ── hasRetry ─────────────────────────────────────────────────────────────

    @Test
    fun `hasRetry returns true for attempts within budget`() {
        val backoff = ExponentialBackoff()  // maxRetries = 3
        assertTrue(backoff.hasRetry(0))
        assertTrue(backoff.hasRetry(1))
        assertTrue(backoff.hasRetry(2))
    }

    @Test
    fun `hasRetry returns false at and beyond maxRetries`() {
        val backoff = ExponentialBackoff()  // maxRetries = 3
        assertFalse(backoff.hasRetry(3))
        assertFalse(backoff.hasRetry(4))
    }

    @Test
    fun `hasRetry with custom maxRetries`() {
        val backoff = ExponentialBackoff(delaysMs = listOf(100L), maxRetries = 5)
        assertTrue(backoff.hasRetry(4))
        assertFalse(backoff.hasRetry(5))
    }

    // ── wait precondition and timing ─────────────────────────────────────────

    @Test
    fun `wait throws for negative attempt`() = runTest {
        val backoff = ExponentialBackoff()
        assertThrows(IllegalArgumentException::class.java) {
            // runTest virtualises time so delay() completes instantly;
            // but the require() guard fires before delay() is reached
            kotlinx.coroutines.runBlocking { backoff.wait(-1) }
        }
    }

    @Test
    fun `wait completes without exception for valid attempts`() = runTest {
        val backoff = ExponentialBackoff()
        // runTest virtualises time so delay() completes instantly
        backoff.wait(0)
        backoff.wait(1)
        backoff.wait(2)
        backoff.wait(99)  // beyond list size — repeats last delay, no exception
    }

    // ── Data class equality ───────────────────────────────────────────────────

    @Test
    fun `two ExponentialBackoff instances with same params are equal`() {
        val a = ExponentialBackoff(listOf(50L, 100L, 200L), 3)
        val b = ExponentialBackoff(listOf(50L, 100L, 200L), 3)
        assertEquals(a, b)
    }

    @Test
    fun `ExponentialBackoff instances with different delays are not equal`() {
        val a = ExponentialBackoff(listOf(50L, 100L))
        val b = ExponentialBackoff(listOf(100L, 200L))
        assertNotEquals(a, b)
    }
}
