package com.noke.nokemobilelibrary.phonekey.models

import android.os.SystemClock

/**
 * Simplified ACL envelope from bulk ACL fetch API
 * Contains only essential fields without permissions/schedule/trackingId
 * The aclBinary contains all the actual ACL data needed for lock operations
 *
 * [storedElapsedRealtimeMs] is the monotonic `SystemClock.elapsedRealtime()` at storage time. Unlike
 * [storedAt] it is unaffected by wall-clock changes, so it can be used to measure how long an ACL
 * has been held (it resets on device reboot).
 */
data class BulkAclEnvelope(
    val lockMac: String,
    val aclBinary: String,
    val aclSignature: String,
    val issuedAt: Long,  // Unix epoch seconds
    val expiresAt: Long,  // Unix epoch seconds
    val storedAt: Long = System.currentTimeMillis(),
    val storedElapsedRealtimeMs: Long = SystemClock.elapsedRealtime()
)
