package com.noke.nokemobilelibrary.nfc.internal.data.mailbox

import android.nfc.tech.NfcV
import com.noke.nokemobilelibrary.nfc.internal.config.NfcConfig

/**
 * Common interface for NFC chip mailbox communication layers.
 *
 * Implemented by [Ntp53x2Mailbox] (NXP NTP53x2, NTAG 5 link) and [St25dvMailbox]
 * (STMicroelectronics ST25DV). The active implementation is selected at runtime by
 * [NfcConfig.USE_NXP_MAILBOX] via [createMailbox].
 *
 * Switching hardware: set [NfcConfig.USE_NXP_MAILBOX] to `false` to revert to ST25DV.
 */
internal interface NfcMailbox {
    /** Maximum bytes that can be written in a single [writeChunk] call. */
    val effectiveMailboxMaxBytes: Int
    suspend fun writeChunk(frame: ByteArray, readyTimeoutMs: Long = 3_000L)
    suspend fun readResponse(timeoutMs: Long = 3_000L): ByteArray
}

/**
 * Instantiates the mailbox implementation selected by [NfcConfig.USE_NXP_MAILBOX].
 *
 * `true`  → [Ntp53x2Mailbox] (NXP NTP53x2)
 * `false` → [St25dvMailbox]  (ST25DV)
 */
internal fun createMailbox(nfcV: NfcV): NfcMailbox =
    if (NfcConfig.USE_NXP_MAILBOX) Ntp53x2Mailbox(nfcV)
    else St25dvMailbox(nfcV, ExponentialBackoff())
