package com.noke.nokemobilelibrary.nfc.internal.domain

import android.nfc.NdefMessage
import com.noke.nokemobilelibrary.nfc.domain.device.NfcScanResult

/**
 * Contract for NDEF message parsing targeted at Noke NFC lock device tags.
 *
 * Implementations receive raw [NdefMessage] instances already extracted
 * from the Android NFC intent and return a strongly-typed [NfcScanResult].
 *
 * This interface lives in the domain layer so that:
 * - Use cases remain free of Android framework and NFC library dependencies.
 * - Alternative parsers (future tag formats, Robolectric test doubles) can
 *   be substituted via Hilt without touching any business logic.
 *
 * **Threading**: implementations must be coroutine-safe.  They may switch
 * dispatchers internally (e.g. to [kotlinx.coroutines.Dispatchers.Default]
 * for CPU-bound decoding); callers must not assume any particular dispatcher.
 *
 * **Security**: implementations must treat every [NdefMessage] as untrusted
 * input and validate all byte-array lengths before indexing into them.
 */
internal interface NfcTagParser {

    /**
     * Parse the supplied NDEF [messages] and return the interpreted result.
     *
     * Only the first element of [messages] is processed; subsequent entries
     * are ignored (the NFC Forum specifies at most one NDEF message per NFC lock
     * tag application).
     *
     * @param messages Non-null array of [NdefMessage] from the NFC intent's
     *                 [android.nfc.NfcAdapter.EXTRA_NDEF_MESSAGES] extra.
     *                 Passing an empty array yields [NfcScanResult.EmptyMessage].
     * @return         A [NfcScanResult]; never null and never throws.
     */
    suspend fun parse(messages: Array<NdefMessage>): NfcScanResult
}
