package com.noke.nokemobilelibrary.nfc.internal

import android.nfc.tech.NfcV
import android.util.Log
import com.noke.nokemobilelibrary.nfc.domain.unlock.NfcUnlockError
import com.noke.nokemobilelibrary.nfc.domain.unlock.NfcUnlockResult
import com.noke.nokemobilelibrary.nfc.domain.unlock.NfcUnlockState
import com.noke.nokemobilelibrary.nfc.internal.data.mailbox.MailboxException
import com.noke.nokemobilelibrary.nfc.internal.data.mailbox.NfcMailbox
import com.noke.nokemobilelibrary.nfc.internal.data.mailbox.createMailbox
import com.noke.nokemobilelibrary.nfc.internal.protocol.AclChunker
import com.noke.nokemobilelibrary.nfc.internal.protocol.AclResponseParser
import com.noke.nokemobilelibrary.nfc.internal.protocol.CommandResponseParser
import com.noke.nokemobilelibrary.nfc.internal.protocol.UnlockCommandBuilder
import com.noke.nokemobilelibrary.nfc.internal.security.NfcCommandSigner
import com.noke.nokemobilelibrary.phonekey.PhoneKeyAccessService
import com.noke.nokemobilelibrary.phonekey.PhoneKeyFacade
import com.noke.nokemobilelibrary.phonekey.internal.AclElapsedTime
import com.noke.nokemobilelibrary.phonekey.isValid
import com.noke.nokemobilelibrary.phonekey.models.BulkAclEnvelope
import kotlinx.coroutines.CancellationException

/**
 * Runs the INFINITE NFC unlock handshake (ACL transfer, nonce exchange, signed unlock command)
 * over an already-connected [NfcV] tag. ACLs are resolved through [PhoneKeyFacade] and refreshed
 * from the backend through [PhoneKeyAccessService] when missing or expired.
 */
internal class NfcUnlockOrchestrator(
    private val phoneKeyFacade: PhoneKeyFacade,
    private val commandSigner: NfcCommandSigner,
    private val mailboxFactory: (NfcV) -> NfcMailbox = ::createMailbox
) {

    suspend fun unlock(
        nfcV: NfcV,
        lockMac: String,
        userId: String,
        deviceId: String,
        onState: (NfcUnlockState) -> Unit
    ): NfcUnlockResult {
        var result = attempt(nfcV, lockMac, userId, deviceId, onState)
        if (result is NfcUnlockResult.Failure && result.error.isRetryable()) {
            Log.w(TAG, "NFC unlock attempt 1 failed (${result.error::class.simpleName}); retrying once")
            onState(NfcUnlockState.ValidatingAccess(lockMac))
            result = attempt(nfcV, lockMac, userId, deviceId, onState)
        }
        if (result is NfcUnlockResult.Failure) {
            onState(
                if (result.error is NfcUnlockError.TagLost) NfcUnlockState.TagLost(lockMac)
                else NfcUnlockState.Error(result.error, lockMac)
            )
        }
        return result
    }

    private fun NfcUnlockError.isRetryable() =
        this is NfcUnlockError.CmdIdMismatch || this is NfcUnlockError.MailboxTimeout

    private suspend fun attempt(
        nfcV: NfcV,
        lockMac: String,
        userId: String,
        deviceId: String,
        onState: (NfcUnlockState) -> Unit
    ): NfcUnlockResult = try {
        runFlow(lockMac, userId, deviceId, mailboxFactory(nfcV), onState)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "NFC unlock attempt failed: ${e::class.simpleName}")
        NfcUnlockResult.Failure(mapException(e), lockMac)
    }

    private suspend fun runFlow(
        lockMac: String,
        userId: String,
        deviceId: String,
        mailbox: NfcMailbox,
        onState: (NfcUnlockState) -> Unit
    ): NfcUnlockResult {
        val acl = resolveAcl(userId, deviceId, lockMac)
            ?: return NfcUnlockResult.Failure(NfcUnlockError.AclNotFound, lockMac)
        if (!acl.isValid) {
            return NfcUnlockResult.Failure(NfcUnlockError.AclExpired, lockMac)
        }

        onState(NfcUnlockState.ValidatingAccess(lockMac))
        val aclBinary = AclChunker.decodeAclBinary(acl.aclBinary)
        val aclSig = AclChunker.decodeSignature(acl.aclSignature)
        val chunks = AclChunker.chunk(aclBinary, aclSig, mailboxMaxBytes = mailbox.effectiveMailboxMaxBytes)

        onState(NfcUnlockState.SendingAcl(lockMac, 0f))
        chunks.forEachIndexed { index, frame ->
            mailbox.writeChunk(frame)
            onState(NfcUnlockState.SendingAcl(lockMac, (index + 1).toFloat() / chunks.size))
        }

        val aclRespBytes = mailbox.readResponse(timeoutMs = ACL_RESP_TIMEOUT_MS)
        AclResponseParser.parseToError(aclRespBytes)?.let {
            return NfcUnlockResult.Failure(it, lockMac)
        }
        val nonce = AclResponseParser.parse(aclRespBytes).nonce
            ?: return NfcUnlockResult.Failure(NfcUnlockError.AclParseError, lockMac)

        onState(NfcUnlockState.Authenticating(lockMac))
        val command = UnlockCommandBuilder.buildCommand(
            commandId = UnlockCommandBuilder.CMD_ID_UNLOCK,
            nonce8 = nonce,
            epochSeconds = commandTimestampSeconds(acl)
        )
        val signature = commandSigner.sign(command).getOrElse {
            return NfcUnlockResult.Failure(NfcUnlockError.SigningFailed(it), lockMac)
        }

        onState(NfcUnlockState.Unlocking(lockMac))
        mailbox.writeChunk(UnlockCommandBuilder.assembleFrame(command, signature))
        val cmdRespBytes = mailbox.readResponse(timeoutMs = CMD_RESP_TIMEOUT_MS)
        CommandResponseParser.parseToError(cmdRespBytes)?.let {
            return NfcUnlockResult.Failure(it, lockMac)
        }

        onState(NfcUnlockState.Success(lockMac))
        return NfcUnlockResult.Success(lockMac)
    }

    /** Returns a cached valid ACL, refreshing from the backend once when it is absent. */
    private suspend fun resolveAcl(userId: String, deviceId: String, lockMac: String): BulkAclEnvelope? {
        val cached = phoneKeyFacade.getACL(userId, deviceId, lockMac)
        if (cached != null) return cached
        refreshAcl(userId, deviceId, lockMac)
        return phoneKeyFacade.getACL(userId, deviceId, lockMac)
    }

    /** Best-effort ACL download so a later [unlock] can run without network. */
    suspend fun prefetchAcl(userId: String, deviceId: String, lockMac: String) {
        val cached = phoneKeyFacade.getACL(userId, deviceId, lockMac)
        if (cached == null) refreshAcl(userId, deviceId, lockMac)
    }

    private suspend fun refreshAcl(userId: String, deviceId: String, lockMac: String) {
        try {
            val service = PhoneKeyAccessService.getInstance()
            service.initialize(userId, deviceId).getOrElse { return }
            val phoneKeyId = service.getPhoneKeyId(userId, deviceId).getOrElse { return }
            val numericUserId = userId.toIntOrNull() ?: return
            service.generateAcl(numericUserId, lockMac, phoneKeyId, deviceId)
                .onFailure { Log.w(TAG, "ACL refresh failed: ${it.message}") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "ACL refresh failed: ${e::class.simpleName}")
        }
    }

    /**
     * Server issue time advanced by the time since the ACL was stored, so the command timestamp
     * is independent of user clock changes. After a reboot the monotonic anchor is meaningless
     * (stored > now), so the wall-clock delta is used instead.
     */
    private fun commandTimestampSeconds(acl: BulkAclEnvelope): Long =
        acl.issuedAt + AclElapsedTime.secondsSinceStored(acl.storedElapsedRealtimeMs, acl.storedAt)

    private fun mapException(e: Exception): NfcUnlockError = when (e) {
        is MailboxException.TagLost -> NfcUnlockError.TagLost
        is MailboxException.MailboxDisabled -> NfcUnlockError.MailboxDisabled
        is MailboxException.MailboxTimeout, is MailboxException.MailboxBusy -> NfcUnlockError.MailboxTimeout
        is MailboxException.WriteError -> NfcUnlockError.MailboxIoError(e.message ?: "write error")
        is MailboxException.ReadError -> NfcUnlockError.MailboxIoError(e.message ?: "read error")
        is MailboxException.UnexpectedResponse -> NfcUnlockError.MailboxIoError(e.message ?: "unexpected response")
        else -> NfcUnlockError.Unknown(e.message ?: "", e)
    }

    private companion object {
        const val TAG = "NfcUnlockOrchestrator"
        const val ACL_RESP_TIMEOUT_MS = 2_000L
        const val CMD_RESP_TIMEOUT_MS = 2_000L
    }
}
