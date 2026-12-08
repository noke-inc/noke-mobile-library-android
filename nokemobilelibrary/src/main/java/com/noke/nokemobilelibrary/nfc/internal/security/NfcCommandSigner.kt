package com.noke.nokemobilelibrary.nfc.internal.security

import android.util.Log
import com.noke.nokemobilelibrary.phonekey.PhoneKeyFacade
import com.noke.nokemobilelibrary.nfc.domain.unlock.NfcUnlockError

/**
 * Signs the NFC unlock command payload using the phone's Android Keystore
 * ECC P-256 private key managed by [PhoneKeyFacade].
 *
 * The same key that is used for BLE-based INFINITE unlock signing
 * (`noke_phone_key_pair_{userId}_{udid}`) is reused here — no separate key
 * generation is required.
 *
 * ## Returned signature format
 * A raw 64-byte R||S signature (NOT ASN.1 DER) as required by the lock
 * firmware command protocol.  The conversion is performed inside
 * [PhoneKeyFacade.signForNfcUnlock].
 *
 * ## Thread safety
 * Calling [sign] from any coroutine context is safe; [PhoneKeyFacade] acquires
 * its own Mutex internally.
 *
 * @param phoneKeyFacade [PhoneKeyFacade] used for signing.
 */
internal class NfcCommandSigner constructor(
    private val phoneKeyFacade: PhoneKeyFacade
) {

    /**
     * Sign [payload] with the Android Keystore ECC P-256 key.
     *
     * @param payload Data to sign.  For the unlock flow this is the 17-byte
     *                command payload from [com.noke.nokemobilelibrary.nfc.internal.protocol.UnlockCommandBuilder.buildCommand]
     *                (commandId + 8-byte nonce + 8-byte timestamp).
     * @return [Result.success] with a 64-byte raw R||S signature, or
     *         [Result.failure] on signing error or unexpected output size.
     */
    suspend fun sign(payload: ByteArray): Result<ByteArray> {
        return phoneKeyFacade.signForNfcUnlock(payload)
            .fold(
                onSuccess = { signature ->
                    if (signature.size != EXPECTED_SIGNATURE_SIZE) {
                        // PhoneKeyFacade is required to return a raw 64-byte R||S signature.
                        // A wrong size means DER conversion is not happening inside PhoneKeyFacade,
                        // or a fundamentally different key algorithm is in use.  Fail loudly so
                        // this is caught immediately rather than propagating an obscure crash.
                        val msg = "signForNfcUnlock returned ${signature.size} bytes; " +
                            "expected exactly $EXPECTED_SIGNATURE_SIZE raw R||S bytes. " +
                            "Ensure PhoneKeyFacade performs DER\u2192raw conversion internally."
                        Log.e(TAG, msg)
                        return@fold Result.failure(IllegalStateException(msg))
                    }
                    Result.success(signature)
                },
                onFailure = { cause ->
                    Log.e(TAG, "Signing failed: ${cause.message}", cause)
                    Result.failure(cause)
                }
            )
    }

    companion object {
        private const val TAG = "NfcCommandSigner"

        /** Expected raw R||S signature size for ECC P-256. */
        const val EXPECTED_SIGNATURE_SIZE = 64
    }
}
