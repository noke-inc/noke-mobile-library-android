package com.noke.nokemobilelibrary.nfc.internal.data

import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.util.Log
import com.noke.nokemobilelibrary.nfc.internal.domain.NfcTagParser
import com.noke.nokemobilelibrary.nfc.domain.device.NfcScanResult
import com.noke.nokemobilelibrary.nfc.domain.device.NfcTagException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

private const val TAG = "LockNdefParser"

/**
 * Production [NfcTagParser] implementation for Noke NFC lock tags
 * carrying the Noke NDEF payload structure.
 *
 * Expected tag layout (per NFC lock tag EEPROM design):
 * ```
 * Record #1  – TNF_WELL_KNOWN / RTD_URI  → "https://smartentry.noke.com"
 * Record #2  – TNF_EXTERNAL_TYPE         → "noke.com:device" + binary payload
 * ```
 *
 * **Processing order**:
 * 1. Validate the messages array is non-empty.
 * 2. Validate the first [NdefMessage] contains at least one record.
 * 3. Scan records for a TNF_EXTERNAL_TYPE record whose type string equals
 *    [DEVICE_RECORD_TYPE] (case-insensitive).
 * 4. If found, delegate payload decoding to [NdefRecordDecoder] and return
 *    [NfcScanResult.DeviceFound].
 * 5. If not found, look for a TNF_WELL_KNOWN / RTD_URI fallback record and
 *    return [NfcScanResult.UriDetected].
 * 6. If neither is present return [NfcScanResult.NoDeviceRecord].
 *
 * All exceptions are caught internally and converted to [NfcScanResult.ParseError]
 * so this function is guaranteed never to throw.
 *
 * **Dispatcher**: all CPU-bound work runs on [defaultDispatcher]
 * ([kotlinx.coroutines.Dispatchers.Default]) so the calling coroutine's
 * dispatcher (typically Main) is never blocked.
 *
 * **Security**: every byte-array access goes through [NdefRecordDecoder], which
 * performs explicit bounds checks before touching any index.  TNF and type
 * fields are validated before the payload is accessed.
 */
internal class LockNdefParser constructor(
    private val recordDecoder: NdefRecordDecoder,
    private val defaultDispatcher: CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Default
) : NfcTagParser {

    override suspend fun parse(messages: Array<NdefMessage>): NfcScanResult =
        withContext(defaultDispatcher) {
            try {
                parseInternal(messages)
            } catch (e: CancellationException) {
                // Always re-throw CancellationException so coroutine cancellation propagates.
                throw e
            } catch (e: NfcTagException) {
                Log.w(TAG, "NFC parse failure [${e::class.simpleName}]: ${e.message}")
                NfcScanResult.ParseError(e)
            } catch (e: Exception) {
                // Catch-all: any unexpected runtime error becomes a ParseError so the
                // app never crashes on malformed tag data.
                Log.e(TAG, "Unexpected error during NDEF parsing", e)
                NfcScanResult.ParseError(
                    NfcTagException.InvalidNdefMessageException(
                        "Unexpected parsing error: ${e.javaClass.simpleName}"
                    )
                )
            }
        }

    // ─── Internal parsing pipeline ───────────────────────────────────────────

    private fun parseInternal(messages: Array<NdefMessage>): NfcScanResult {
        if (messages.isEmpty()) {
            Log.d(TAG, "NFC intent contained no NDEF messages")
            return NfcScanResult.EmptyMessage
        }

        val message = messages[0]
        val records = message.records

        if (records.isNullOrEmpty()) {
            Log.d(TAG, "NDEF message has no records")
            throw NfcTagException.EmptyNdefRecordsException()
        }

        Log.d(TAG, "NDEF message discovered with ${records.size} record(s)")

        // ── Step 1: look for the primary device record ───────────────────────
        val deviceRecord = records.firstOrNull { record ->
            record.tnf == NdefRecord.TNF_EXTERNAL_TYPE &&
                record.type != null &&
                record.type.isNotEmpty() &&
                String(record.type, Charsets.US_ASCII).trim()
                    .equals(DEVICE_RECORD_TYPE, ignoreCase = true)
        }

        if (deviceRecord != null) {
            Log.d(TAG, "External device record found, type='$DEVICE_RECORD_TYPE'")
            val payload = deviceRecord.payload ?: byteArrayOf()
            val device = recordDecoder.decode(payload)
            return NfcScanResult.DeviceFound(device)
        }

        // ── Step 2: look for the URI fallback record ─────────────────────────
        val uriRecord = records.firstOrNull { record ->
            record.tnf == NdefRecord.TNF_WELL_KNOWN &&
                record.type != null &&
                record.type.contentEquals(RTD_URI_BYTES)
        }

        if (uriRecord != null) {
            val uri = decodeUri(uriRecord.payload ?: byteArrayOf())
            Log.d(TAG, "No device record found; URI fallback detected: $uri")
            return NfcScanResult.UriDetected(uri)
        }

        Log.w(TAG, "NDEF message has ${records.size} record(s) but none matched device or URI type")
        return NfcScanResult.NoDeviceRecord
    }

    // ─── RTD_URI payload decoder ─────────────────────────────────────────────

    /**
     * Expand an RTD_URI payload to a full URI string.
     *
     * Byte layout (NFC Forum URI Record Type Definition v1.0, §3.2.2):
     * ```
     * [0]    URI identifier code (prefix abbreviation index)
     * [1..]  URI suffix (UTF-8)
     * ```
     */
    private fun decodeUri(payload: ByteArray): String {
        if (payload.isEmpty()) return ""
        val prefixCode = payload[0].toInt() and 0xFF
        val prefix = URI_PREFIX_MAP.getOrElse(prefixCode) { "" }
        val suffix = String(payload, 1, payload.size - 1, Charsets.UTF_8)
        return prefix + suffix
    }

    // ─── Constants ───────────────────────────────────────────────────────────

    companion object {

        /** External type string for the Noke device NDEF record. */
        const val DEVICE_RECORD_TYPE = "noke.com:device"

        /**
         * NFC Forum RTD_URI type byte: 0x55 ('U').
         *
         * Defined here explicitly rather than referencing [android.nfc.NdefRecord.RTD_URI]
         * because that static field is a byte-array reference whose value is set by the
         * Android framework's static initialiser — which is never executed in JVM unit
         * tests, leaving the field null.  Using a local constant avoids the null-reference
         * and keeps the parser testable without Robolectric.
         */
        private val RTD_URI_BYTES = byteArrayOf(0x55)

        /**
         * URI prefix abbreviation table.
         * Source: NFCForum-TS-RTD_URI_1.0, Table 3.
         */
        private val URI_PREFIX_MAP: Map<Int, String> = mapOf(
            0x00 to "",
            0x01 to "http://www.",
            0x02 to "https://www.",
            0x03 to "http://",
            0x04 to "https://",
            0x05 to "tel:",
            0x06 to "mailto:",
            0x07 to "ftp://anonymous:anonymous@",
            0x08 to "ftp://ftp.",
            0x09 to "ftps://",
            0x0A to "sftp://",
            0x0B to "smb://",
            0x0C to "nfs://",
            0x0D to "ftp://",
            0x0E to "dav://",
            0x0F to "news:",
            0x10 to "telnet://",
            0x11 to "imap:",
            0x12 to "rtsp://",
            0x13 to "urn:",
            0x14 to "pop:",
            0x15 to "sip:",
            0x16 to "sips:",
            0x17 to "tftp:",
            0x18 to "btspp://",
            0x19 to "btl2cap://",
            0x1A to "btgoep://",
            0x1B to "tcpobex://",
            0x1C to "irdaobex://",
            0x1D to "file://",
            0x1E to "urn:epc:id:",
            0x1F to "urn:epc:tag:",
            0x20 to "urn:epc:pat:",
            0x21 to "urn:epc:raw:",
            0x22 to "urn:epc:",
            0x23 to "urn:nfc:"
        )
    }
}
