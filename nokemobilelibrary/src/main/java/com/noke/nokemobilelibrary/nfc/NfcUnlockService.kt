package com.noke.nokemobilelibrary.nfc

import android.content.Context
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.nfc.tech.NfcV
import android.util.Log
import com.noke.nokemobilelibrary.nfc.domain.device.NfcScanResult
import com.noke.nokemobilelibrary.nfc.domain.unlock.NfcUnlockError
import com.noke.nokemobilelibrary.nfc.domain.unlock.NfcUnlockResult
import com.noke.nokemobilelibrary.nfc.domain.unlock.NfcUnlockState
import com.noke.nokemobilelibrary.nfc.internal.NfcUnlockOrchestrator
import com.noke.nokemobilelibrary.nfc.internal.data.LockNdefParser
import com.noke.nokemobilelibrary.nfc.internal.data.NdefRecordDecoder
import com.noke.nokemobilelibrary.nfc.internal.security.NfcCommandSigner
import com.noke.nokemobilelibrary.phonekey.PhoneKeyAccessService
import com.noke.nokemobilelibrary.phonekey.PhoneKeyFacade
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext

/**
 * Public entry point for NFC unlock of INFINITE (3A) smart locks.
 *
 * The host app owns NFC dispatch (foreground dispatch, reader mode or an intent filter) and hands
 * the discovered [Tag] to this service:
 * ```kotlin
 * val nfc = NfcUnlockService.getInstance(context)
 * val lockMac = (nfc.identifyLock(tag) as? NfcScanResult.DeviceFound)?.device?.macAddress
 * val result = nfc.unlock(tag, userId, deviceId)
 * ```
 *
 * Prerequisites: [PhoneKeyAccessService.setSharedClient] has been called and the user's phone key
 * has been provisioned, so an ACL can be fetched for the lock. [unlock] never throws except for
 * coroutine cancellation; every failure is reported as [NfcUnlockResult.Failure].
 */
class NfcUnlockService private constructor(private val context: Context) {

    private val parser = LockNdefParser(NdefRecordDecoder())
    private val orchestrator by lazy {
        NfcUnlockOrchestrator(PhoneKeyFacade.getInstance(context), NfcCommandSigner(PhoneKeyFacade.getInstance(context)))
    }

    /** True when the device has NFC hardware. */
    fun isNfcSupported(): Boolean = NfcAdapter.getDefaultAdapter(context) != null

    /** True when the device has NFC hardware and it is switched on. */
    fun isNfcEnabled(): Boolean = NfcAdapter.getDefaultAdapter(context)?.isEnabled == true

    /**
     * Reads the lock identity from the tag's NDEF data. Uses the message cached at discovery and
     * falls back to reading the tag when no cached message exists.
     */
    suspend fun identifyLock(tag: Tag): NfcScanResult = withContext(Dispatchers.IO) {
        val ndef = Ndef.get(tag) ?: return@withContext NfcScanResult.EmptyMessage
        try {
            val message = ndef.cachedNdefMessage ?: run {
                ndef.connect()
                try { ndef.ndefMessage } finally { runCatching { ndef.close() } }
            }
            if (message == null) NfcScanResult.EmptyMessage else parser.parse(arrayOf(message))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "identifyLock failed: ${e::class.simpleName}")
            NfcScanResult.EmptyMessage
        }
    }

    /**
     * Unlocks the lock behind [tag].
     *
     * @param userId SDK user id (numeric string, as used for phone key provisioning)
     * @param deviceId device identifier used when provisioning ([PhoneKeyAccessService.getDeviceUdid])
     * @param lockMac lock MAC; resolved from the tag's NDEF data when null
     * @param onState optional progress callback, invoked on the calling coroutine's context
     */
    suspend fun unlock(
        tag: Tag,
        userId: String,
        deviceId: String,
        lockMac: String? = null,
        onState: (NfcUnlockState) -> Unit = {}
    ): NfcUnlockResult {
        if (!isNfcSupported()) return NfcUnlockResult.Failure(NfcUnlockError.NfcHardwareUnavailable, lockMac)

        val mac = lockMac ?: (identifyLock(tag) as? NfcScanResult.DeviceFound)?.device?.macAddress
            ?: return NfcUnlockResult.Failure(NfcUnlockError.MacMismatch, null)

        val nfcV = NfcV.get(tag) ?: return NfcUnlockResult.Failure(NfcUnlockError.TagLost, mac)
        return withContext(Dispatchers.IO) {
            try {
                nfcV.connect()
            } catch (e: Exception) {
                runCatching { nfcV.close() }
                return@withContext NfcUnlockResult.Failure(NfcUnlockError.TagLost, mac)
            }
            try {
                orchestrator.unlock(nfcV, mac, userId, deviceId, onState)
            } finally {
                runCatching { nfcV.close() }
            }
        }
    }

    /** Flow variant of [unlock]: emits progress states, ending with Success, Error or TagLost. */
    fun unlockFlow(tag: Tag, userId: String, deviceId: String, lockMac: String? = null): Flow<NfcUnlockState> =
        channelFlow {
            unlock(tag, userId, deviceId, lockMac) { trySend(it) }
        }

    /** Downloads the lock's ACL ahead of time so a later tap can unlock without network access. */
    suspend fun prefetchAcl(userId: String, deviceId: String, lockMac: String) {
        orchestrator.prefetchAcl(userId, deviceId, lockMac)
    }

    companion object {
        private const val TAG = "NfcUnlockService"

        @Volatile
        private var instance: NfcUnlockService? = null

        @JvmStatic
        fun getInstance(context: Context): NfcUnlockService =
            instance ?: synchronized(this) {
                instance ?: NfcUnlockService(context.applicationContext).also { instance = it }
            }
    }
}
