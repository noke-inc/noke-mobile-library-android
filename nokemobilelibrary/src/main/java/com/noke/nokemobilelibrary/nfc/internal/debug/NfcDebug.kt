package com.noke.nokemobilelibrary.nfc.internal.debug

/** Compile-time diagnostic switches. All off in the SDK; nothing sensitive is ever logged. */
internal object NfcUnlockDebugConfig {
    const val ENABLED = false
    const val DEBUG_RUN_SWEEP = false
}

/** Verbose NFC tracing is intentionally disabled: frames contain ACL and signature material. */
internal object NfcDebugLogger {
    @Suppress("UNUSED_PARAMETER")
    inline fun log(tag: String, message: String) {
    }
}

internal fun ByteArray.toDebugHex(): String =
    joinToString("") { "%02X".format(it.toInt() and 0xFF) }
