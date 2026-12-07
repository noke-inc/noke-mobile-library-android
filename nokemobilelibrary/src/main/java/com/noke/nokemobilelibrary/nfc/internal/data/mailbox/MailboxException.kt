package com.noke.nokemobilelibrary.nfc.internal.data.mailbox

/**
 * Typed exception hierarchy for NFC lock SRAM mailbox failures.
 *
 * All subclasses extend [RuntimeException] (unchecked) so callers do not
 * need [throws] declarations; Coroutine catch blocks handle them naturally.
 *
 * Security note: no subclass surfaces raw tag bytes or RF-layer internals in
 * its message — only counts, timeouts, and protocol-level descriptions.
 */
internal sealed class MailboxException(message: String) : RuntimeException(message) {

    /**
     * The NFC-V tag left the RF field during a mailbox operation.
     *
     * Maps to [android.nfc.TagLostException] from the NFC stack.
     */
    class TagLost : MailboxException("NFC-V tag connection lost (tag moved out of RF field)")

    /**
     * The mailbox polling loop exceeded the maximum retry count.
     *
     * Thrown by either:
     * - [Ntp53x2Mailbox.waitForTurn]: PT_TRANSFER_DIR did not set — lock has not
     *   yet returned write ownership to the phone.
     * - [Ntp53x2Mailbox.waitForSramDataReady]: SRAM_DATA_READY did not set — firmware
     *   has not yet written a response.
     *
     * @param retries Number of polling attempts before giving up.
     */
    class MailboxBusy(retries: Int) :
        MailboxException("Mailbox still busy after $retries retries")

    /**
     * The polling loop waited longer than the configured deadline for
     * the mailbox to become ready.
     *
     * @param timeoutMs Configured deadline in milliseconds.
     */
    class MailboxTimeout(timeoutMs: Long) :
        MailboxException("Mailbox timed out after ${timeoutMs}ms waiting for readiness")

    /**
     * An NfcV [android.nfc.tech.NfcV.transceive] write command failed.
     *
     * @param detail Human-readable description of the failure (never raw tag data).
     */
    class WriteError(detail: String) : MailboxException("Mailbox write failed: $detail")

    /**
     * An NfcV transceive read command failed or returned an unexpected response.
     *
     * @param detail Human-readable description of the failure.
     */
    class ReadError(detail: String) : MailboxException("Mailbox read failed: $detail")

    /**
     * The lock SRAM mailbox is not enabled (SRAM_ENABLED = 0 in CONFIG_1).
     *
     * This can happen if the lock firmware has not provisioned the SRAM mailbox or
     * if the lock did not enter pass-through mode within the allowed time budget.
     */
    class MailboxDisabled : MailboxException(
        "Lock SRAM mailbox not available — SRAM_ENABLED=0 in CONFIG_1 or pass-through mode timed out"
    )

    /**
     * The firmware returned an unexpected response to an ACL chunk or command.
     *
     * @param detail Description of the unexpected response.
     */
    class UnexpectedResponse(detail: String) : MailboxException("Unexpected firmware response: $detail")
}
