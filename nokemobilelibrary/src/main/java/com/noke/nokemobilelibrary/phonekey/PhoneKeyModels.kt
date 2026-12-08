package com.noke.nokemobilelibrary.phonekey

import com.noke.nokemobilelibrary.phonekey.internal.AclElapsedTime
import com.noke.nokemobilelibrary.phonekey.models.BulkAclEnvelope

/**
 * Extension functions and convenience helpers for phone key models.
 *
 * Provides computed properties similar to iOS PhoneKeyModels extensions:
 * - `isValid`: Check if ACL is currently valid (not expired)
 * - `isExpired`: Check if ACL has passed expiration time
 * - `timeUntilExpiration`: Calculate milliseconds until expiration
 *
 * ## Design Philosophy
 *
 * These extensions follow the TIDY Architecture principle of making common
 * patterns simple and explicit. Rather than repeating expiration checks,
 * developers can use `acl.isValid` for clarity.
 *
 * ## Usage Example
 *
 * ```kotlin
 * val acls = phoneKeyFacade.listValidACLs()
 * acls.forEach { acl ->
 *     if (acl.isValid) {
 *         println("${acl.lockMac} expires in ${acl.timeUntilExpiration} ms")
 *     }
 * }
 * ```
 */

// MARK: - BulkAclEnvelope Extensions

/**
 * Check if ACL is currently valid (not expired).
 *
 * Validity is measured as (expiresAt - issuedAt) against the monotonic time elapsed since the ACL was
 * stored, so changing the device clock has no effect.
 *
 * @return true if the ACL validity window has not yet elapsed, false otherwise
 */
val BulkAclEnvelope.isValid: Boolean
    get() {
        val aclValidDuration = expiresAt - issuedAt
        val secondsElapsed = AclElapsedTime.secondsSinceStored(storedElapsedRealtimeMs, storedAt)
        return aclValidDuration > secondsElapsed
    }

/**
 * Check if ACL has expired.
 *
 * @return true if current time >= expiresAt, false otherwise
 */
val BulkAclEnvelope.isExpired: Boolean
    get() = !isValid

/**
 * Calculate time until expiration.
 *
 * @return milliseconds until expiration, or 0 if already expired
 */
val BulkAclEnvelope.timeUntilExpiration: Long
    get() {
        val aclValidDuration = expiresAt - issuedAt
        val secondsElapsed = AclElapsedTime.secondsSinceStored(storedElapsedRealtimeMs, storedAt)
        val remainingSeconds = aclValidDuration - secondsElapsed
        return if (remainingSeconds > 0) remainingSeconds * 1000 else 0
    }

/**
 * Human-readable status message for ACL.
 *
 * @return Status string indicating validity or expiration
 */
val BulkAclEnvelope.statusMessage: String
    get() = when {
        isValid -> "Valid until ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(java.util.Date(expiresAt * 1000))}"
        else -> "Expired at ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(java.util.Date(expiresAt * 1000))}"
    }

// MARK: - Type Aliases (iOS Parity)

/**
 * Type aliases to match iOS PhoneKeyModels for cross-platform consistency.
 *
 * These provide familiar naming for developers working across both platforms.
 */

/** Short alias for BulkAclEnvelope (matches iOS `Acl = BulkPhoneKeyAcl`) */
typealias Acl = BulkAclEnvelope

/** Alias for provisioning response (matches iOS `PhoneKeyProvisionResponse = PhoneKeyInfoResponse`) */
typealias PhoneKeyProvisionResponse = com.noke.nokemobilelibrary.phonekey.models.PhoneKeyInfoResponse
