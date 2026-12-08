package com.noke.nokemobilelibrary.nfc.domain.unlock

/**
 * Terminal result of the NFC unlock flow as returned by
 * [com.noke.storagesmartentry.nfc.orchestrator.NfcUnlockOrchestrator.unlock].
 *
 * This is a **final** result — the orchestrator emits it once and never
 * re-emits for the same unlock attempt.  UI layers should distinguish this
 * from [NfcUnlockState] which drives the intermediate progress display.
 */
sealed class NfcUnlockResult {

    /**
     * Firmware confirmed the unlock command.  The lock shackle has been
     * mechanically released.
     *
     * @param lockMac The MAC address of the lock that was unlocked.
     */
    data class Success(val lockMac: String) : NfcUnlockResult()

    /**
     * The unlock attempt failed.
     *
     * @param error     Structured [NfcUnlockError] describing the failure.
     * @param lockMac   Lock MAC address if determined before the failure; null otherwise.
     */
    data class Failure(
        val error: NfcUnlockError,
        val lockMac: String? = null
    ) : NfcUnlockResult()
}
