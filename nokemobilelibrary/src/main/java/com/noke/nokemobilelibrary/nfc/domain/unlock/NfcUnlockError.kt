package com.noke.nokemobilelibrary.nfc.domain.unlock

/**
 * Exhaustive error taxonomy for the NFC unlock pipeline.
 *
 * Each variant maps to exactly one failure mode so that call-sites can handle
 * cases explicitly and the UI can derive appropriate copy from the type alone
 * without inspecting raw exception messages.
 *
 * Security note: no variant carries raw tag bytes or any data that a malicious
 * tag could inject into logs or analytics.
 */
sealed class NfcUnlockError {

    // ── ACL errors ──────────────────────────────────────────────────────────

    /** No cached [com.noke.nokemobilelibrary.phonekey.models.BulkAclEnvelope] found for this lock MAC. */
    object AclNotFound : NfcUnlockError()

    /** A cached ACL was found but its [expiresAt] has passed (app-side pre-flight check). */
    object AclExpired : NfcUnlockError()

    /**
     * Firmware status 0x01: ACL parse error.
     * The contents of the ACL could not be parsed, or were parsed and unexpected
     * data was found in one or more fields.
     */
    object AclParseError : NfcUnlockError()

    /**
     * Firmware status 0x02: ACL signature parse error.
     * The signature sent alongside the ACL is malformed.
     */
    object AclSignatureParseError : NfcUnlockError()

    /**
     * Firmware status 0x03: MAC mismatch.
     * The MAC address found inside the ACL does not match the lock.
     */
    object MacMismatch : NfcUnlockError()

    /**
     * Firmware status 0x04: schedule time invalid.
     * A timestamp for one of the schedule ranges in the ACL was invalid.
     */
    object ScheduleTimeInvalid : NfcUnlockError()

    /**
     * Firmware status 0x05: ACL rejected — verification failed.
     * Verification of the ACL against its signature failed; something in the ACL
     * has been modified or the signature does not match the ACL that was sent.
     */
    object AclRejected : NfcUnlockError()

    /**
     * Firmware status 0x06: no key.
     * The lock has no verifying key provisioned, so it cannot validate any ACL
     * signature. Re-sending the ACL will not help — the lock needs to be
     * re-provisioned with a verifying key.
     */
    object NoKey : NfcUnlockError()

    /**
     * Firmware returned an unrecognised or undefined ACL error status byte
     * (including 0xFF — Unknown/Undefined Failure).
     */
    data class AclFirmwareError(val statusByte: Int) : NfcUnlockError()

    // ── Mailbox / connectivity errors ───────────────────────────────────────

    /**
     * The NFC-V tag moved out of range.
     *
     * The orchestrator enters [NfcUnlockState.TagLost] and waits up to
     * [com.noke.storagesmartentry.nfc.orchestrator.NfcUnlockOrchestrator.TAG_LOSS_TIMEOUT_MS]
     * for the tag to reappear before emitting this error.
     */
    object TagLost : NfcUnlockError()

    /** Mailbox readiness polling timed out after all backoff retries were exhausted. */
    object MailboxTimeout : NfcUnlockError()

    /** Mailbox transceive command failed (I/O error, bad response flags, etc.). */
    data class MailboxIoError(val detail: String) : NfcUnlockError()

    /** The lock SRAM mailbox is not enabled (SRAM_ENABLED bit in CONFIG_1 is 0). */
    object MailboxDisabled : NfcUnlockError()

    // ── Firmware command response errors ────────────────────────────────────

    /** CMD_RESP 0x01: the lock mechanism is jammed and cannot actuate. */
    object Jammed : NfcUnlockError()

    /**
     * Lock battery is critically low or dead — the MCU is unresponsive.
     * Reserved for future firmware reporting; triggers "Call Facility Manager" UI.
     */
    object LowBattery : NfcUnlockError()

    /** CMD_RESP 0x02: the lock is already in the unlocked state. */
    object AlreadyUnlocked : NfcUnlockError()

    /** CMD_RESP 0x03: permission denied — the ACL does not have unlock permission enabled. */
    object PermissionDenied : NfcUnlockError()

    /** CMD_RESP 0x04: overlocked — the ACL does not grant overlock override permissions. */
    object Overlocked : NfcUnlockError()

    /**
     * CMD_RESP 0x05: time invalid — the timestamp in the command was outside the
     * allowed tolerance and was rejected by the firmware.
     */
    object InvalidTimestamp : NfcUnlockError()

    /** CMD_RESP 0x06: invalid command — the command type was not recognised by the firmware. */
    object InvalidCommand : NfcUnlockError()

    /** CMD_RESP 0x07: command parse error — the command payload could not be parsed. */
    object CmdParseError : NfcUnlockError()

    /**
     * CMD_RESP 0x08: command signature parse error — the signature sent with the
     * command is malformed.
     */
    object CmdSignatureParseError : NfcUnlockError()

    /** CMD_RESP 0x09: schedule blocked — the schedule in the ACL does not allow unlocking at this time. */
    object ScheduleBlocked : NfcUnlockError()

    /** CMD_RESP 0x0A: ACL expired — the current time is outside of the ACL expiration window. */
    object ExpiredAcl : NfcUnlockError()

    /** CMD_RESP 0x0B: command ID mismatch — the CMD ID/Nonce does not match the one for this session. */
    object CmdIdMismatch : NfcUnlockError()

    /**
     * CMD_RESP 0x0C: command rejected — the command could not be verified against the
     * signature provided.
     */
    object CmdRejected : NfcUnlockError()

    /**
     * Firmware returned an unrecognised or undefined command-response status byte
     * (including 0xFF — Unknown/Undefined Failure).
     */
    data class UnknownFirmwareStatus(val statusByte: Int) : NfcUnlockError()

    // ── Security errors ─────────────────────────────────────────────────────

    /** Android Keystore signing failed (key absent, hardware error, etc.). */
    data class SigningFailed(val cause: Throwable) : NfcUnlockError()

    // ── Generic ─────────────────────────────────────────────────────────────

    /** A failure that does not fit any specific category. */
    data class Unknown(val detail: String = "", val cause: Throwable? = null) : NfcUnlockError()

    // ── Device capability errors ─────────────────────────────────────────

    /**
     * The device has no NFC hardware at all.
     *
     * The NFC unlock flow cannot function on this device.  The UI renders an
     * informational screen explaining the situation and offers BLE unlock as
     * the only alternative.  This error is never retry-able — the hardware
     * cannot appear at runtime.
     */
    object NfcHardwareUnavailable : NfcUnlockError()

    companion object {
        /**
         * Map a raw firmware CMD_RESP status byte to the appropriate [NfcUnlockError].
         *
         * Status byte definitions (per firmware spec):
         * - 0x00: success (not mapped here — callers check [CommandResponseParser.CommandResponse.isSuccess])
         * - 0x01: jammed
         * - 0x02: already unlocked
         * - 0x03: permission denied
         * - 0x04: overlocked
         * - 0x05: time invalid
         * - 0x06: invalid command
         * - 0x07: command parse error
         * - 0x08: command signature parse error
         * - 0x09: schedule blocked
         * - 0x0A: ACL expired
         * - 0x0B: command ID mismatch
         * - 0x0C: command rejected
         * - 0xFF: unknown/undefined failure
         */
        fun fromCmdStatus(status: Int): NfcUnlockError = when (status) {
            0x01 -> Jammed
            0x02 -> AlreadyUnlocked
            0x03 -> PermissionDenied
            0x04 -> Overlocked
            0x05 -> InvalidTimestamp
            0x06 -> InvalidCommand
            0x07 -> CmdParseError
            0x08 -> CmdSignatureParseError
            0x09 -> ScheduleBlocked
            0x0A -> ExpiredAcl
            0x0B -> CmdIdMismatch
            0x0C -> CmdRejected
            0xFF -> UnknownFirmwareStatus(status)
            else -> UnknownFirmwareStatus(status)
        }

        /**
         * Map a raw firmware ACL_RESP status byte to the appropriate [NfcUnlockError].
         *
         * Status byte definitions (per firmware spec):
         * - 0x00: success (not mapped here — callers check [AclResponseParser.AclResponse.isSuccess])
         * - 0x01: ACL parse error
         * - 0x02: ACL signature parse error (malformed signature)
         * - 0x03: MAC mismatch
         * - 0x04: schedule time invalid
         * - 0x05: ACL rejected — verification of ACL against signature failed
         * - 0x06: no key — the lock has no verifying key provisioned
         * - 0xFF: unknown/undefined failure
         */
        fun fromAclStatus(status: Int): NfcUnlockError = when (status) {
            0x01 -> AclParseError
            0x02 -> AclSignatureParseError
            0x03 -> MacMismatch
            0x04 -> ScheduleTimeInvalid
            0x05 -> AclRejected
            0x06 -> NoKey
            0xFF -> AclFirmwareError(status)
            else -> AclFirmwareError(status)
        }
    }
}
