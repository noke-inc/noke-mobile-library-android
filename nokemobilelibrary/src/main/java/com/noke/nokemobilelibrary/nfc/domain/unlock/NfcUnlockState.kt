package com.noke.nokemobilelibrary.nfc.domain.unlock

import com.noke.nokemobilelibrary.nfc.domain.device.DeviceIdentification

/**
 * Full lifecycle state machine for the NFC unlock flow.
 *
 * States are emitted in order by
 * [com.noke.storagesmartentry.nfc.orchestrator.NfcUnlockOrchestrator] via a
 * [kotlinx.coroutines.flow.StateFlow] and consumed by
 * [com.noke.storagesmartentry.nfc.ui.unlock.NfcUnlockViewModel].
 *
 * Allowed transitions (simplified):
 * ```
 * Idle / Instructional
 *   → TagDetected (NFC-V tag in RF field)
 *   → ReadingLock (NDEF parsed)
 *   → ValidatingAccess (ACL cache lookup complete)
 *   → SendingAcl (mailbox write in progress)
 *   → Authenticating (ACL accepted, building signed command)
 *   → Unlocking (command sent, awaiting firmware response)
 *   → Success ✅
 *   ↘ TagLost (connection lost mid-flow → wait 5 s for re-contact)
 *   ↘ Error ❌
 * ```
 */
sealed class NfcUnlockState {

    // ── Pre-scan states ──────────────────────────────────────────────────────

    /** Initial state: NFC dispatch is enabled, no tag yet. */
    object Idle : NfcUnlockState()

    /**
     * Instruction screen shown to the user ("Move phone to lock").
     *
     * @param lockMac MAC address pre-known from [UnitDetailActivity] launch.
     *                Null when launched from a passive MainActivity scan.
     */
    data class Instructional(val lockMac: String? = null) : NfcUnlockState()

    // ── Active flow states ───────────────────────────────────────────────────

    /** NFC-V tag has entered the RF field; NDEF read in progress. */
    object TagDetected : NfcUnlockState()

    /**
     * NDEF message parsed → [DeviceIdentification] available.
     * ACL cache lookup is in progress.
     */
    data class ReadingLock(val identification: DeviceIdentification) : NfcUnlockState()

    /**
     * Valid [com.noke.nokemobilelibrary.phonekey.models.BulkAclEnvelope] found
     * in cache; integrity checks in progress.
     */
    data class ValidatingAccess(val lockMac: String) : NfcUnlockState()

    /**
     * ACL chunks are being transmitted over the NFC lock SRAM mailbox.
     *
     * @param progress Fraction of chunks sent [0.0, 1.0] — used to animate a
     *                 progress indicator in the UI.
     */
    data class SendingAcl(val lockMac: String, val progress: Float = 0f) : NfcUnlockState()

    /**
     * Firmware accepted the ACL; the phone is building and signing the unlock
     * command.
     */
    data class Authenticating(val lockMac: String) : NfcUnlockState()

    /**
     * Signed unlock command has been sent to the firmware mailbox.
     * Waiting for the [0x04] CMD_RESP message.
     */
    data class Unlocking(val lockMac: String) : NfcUnlockState()

    // ── Terminal states ──────────────────────────────────────────────────────

    /** Firmware confirmed the unlock command with status 0x00. */
    data class Success(val lockMac: String) : NfcUnlockState()

    /**
     * NFC tag connection lost mid-flow.
     *
     * The UI shows "Keep holding your phone to the lock". If the tag is not
     * re-detected within [timeoutMs] milliseconds the ViewModel transitions
     * to [Error] with [NfcUnlockError.TagLost].
     */
    data class TagLost(
        val lockMac: String,
        val timeoutMs: Long = 5_000L
    ) : NfcUnlockState()

    /**
     * Non-recoverable failure (or [TagLost] timeout elapsed).
     *
     * The UI exposes "Retry" and "Unlock with Bluetooth" actions, except when
     * [nfcOnly] is true — in that case BLE is not available and "Call Facility"
     * is shown instead.
     *
     * @param error    Structured error describing the failure.
     * @param lockMac  Lock MAC if already determined; null for very early failures.
     * @param nfcOnly  True when the lock is configured for NFC-only unlocking;
     *                 all BLE/remote paths are blocked and the UI should direct
     *                 the user to contact their facility manager instead.
     */
    data class Error(
        val error: NfcUnlockError,
        val lockMac: String? = null,
        val nfcOnly: Boolean = false
    ) : NfcUnlockState()
}
