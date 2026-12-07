package com.noke.nokemobilelibrary.nfc.internal

import android.nfc.tech.NfcV
import android.util.Base64
import com.noke.nokemobilelibrary.nfc.domain.unlock.NfcUnlockError
import com.noke.nokemobilelibrary.nfc.domain.unlock.NfcUnlockResult
import com.noke.nokemobilelibrary.nfc.domain.unlock.NfcUnlockState
import com.noke.nokemobilelibrary.nfc.internal.data.mailbox.MailboxException
import com.noke.nokemobilelibrary.nfc.internal.data.mailbox.NfcMailbox
import com.noke.nokemobilelibrary.nfc.internal.security.NfcCommandSigner
import com.noke.nokemobilelibrary.phonekey.PhoneKeyFacade
import com.noke.nokemobilelibrary.phonekey.models.BulkAclEnvelope
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class NfcUnlockOrchestratorTest {

    private class FakeMailbox(private val responses: ArrayDeque<Any>) : NfcMailbox {
        val writes = mutableListOf<ByteArray>()
        override val effectiveMailboxMaxBytes = 128
        override suspend fun writeChunk(frame: ByteArray, readyTimeoutMs: Long) { writes += frame }
        override suspend fun readResponse(timeoutMs: Long): ByteArray {
            val next = responses.removeFirst()
            if (next is Exception) throw next
            return next as ByteArray
        }
    }

    private val facade = mockk<PhoneKeyFacade>()
    private val signer = mockk<NfcCommandSigner>()
    private val nfcV = mockk<NfcV>(relaxed = true)
    private val now = System.currentTimeMillis() / 1000

    private val aclOk = byteArrayOf(0x02, 0x00) + ByteArray(8) { it.toByte() }
    private val cmdOk = byteArrayOf(0x04, 0x00)

    @Before
    fun setUp() {
        mockkStatic(Base64::class)
        every_decode()
        coEvery { signer.sign(any()) } returns Result.success(ByteArray(64))
    }

    @After
    fun tearDown() = unmockkStatic(Base64::class)

    private fun every_decode() {
        io.mockk.every { Base64.decode(any<String>(), any()) } answers {
            java.util.Base64.getMimeDecoder().decode(firstArg<String>())
        }
    }

    private fun acl(expiresAt: Long = now + 3600) = BulkAclEnvelope(
        lockMac = MAC,
        aclBinary = java.util.Base64.getEncoder().encodeToString(ByteArray(40) { 1 }),
        aclSignature = java.util.Base64.getEncoder().encodeToString(ByteArray(64) { 2 }),
        issuedAt = now,
        expiresAt = expiresAt
    )

    private fun run(mailbox: FakeMailbox, states: MutableList<NfcUnlockState> = mutableListOf()) =
        runBlocking {
            NfcUnlockOrchestrator(facade, signer) { mailbox }.unlock(nfcV, MAC, "1", "dev") { states += it }
        }

    @Test
    fun `successful handshake writes acl then command and reports success`() {
        coEvery { facade.getACL("1", "dev", MAC) } returns acl()
        val states = mutableListOf<NfcUnlockState>()
        val mailbox = FakeMailbox(ArrayDeque(listOf(aclOk, cmdOk)))

        val result = run(mailbox, states)

        assertEquals(NfcUnlockResult.Success(MAC), result)
        assertTrue(mailbox.writes.size >= 2)
        assertTrue(states.last() is NfcUnlockState.Success)
    }

    @Test
    fun `missing acl fails with AclNotFound`() {
        coEvery { facade.getACL("1", "dev", MAC) } returns null

        val result = run(FakeMailbox(ArrayDeque()))

        assertEquals(NfcUnlockResult.Failure(NfcUnlockError.AclNotFound, MAC), result)
    }

    @Test
    fun `expired acl fails with AclExpired`() {
        coEvery { facade.getACL("1", "dev", MAC) } returns acl(expiresAt = now - 10)

        val result = run(FakeMailbox(ArrayDeque()))

        assertEquals(NfcUnlockResult.Failure(NfcUnlockError.AclExpired, MAC), result)
    }

    @Test
    fun `mailbox timeout is retried once then succeeds`() {
        coEvery { facade.getACL("1", "dev", MAC) } returns acl()
        val mailbox = FakeMailbox(ArrayDeque(listOf(MailboxException.MailboxTimeout(1000L), aclOk, cmdOk)))

        assertEquals(NfcUnlockResult.Success(MAC), run(mailbox))
    }

    @Test
    fun `tag loss is not retried and reported as TagLost`() {
        coEvery { facade.getACL("1", "dev", MAC) } returns acl()
        val states = mutableListOf<NfcUnlockState>()
        val mailbox = FakeMailbox(ArrayDeque(listOf(MailboxException.TagLost())))

        val result = run(mailbox, states)

        assertEquals(NfcUnlockResult.Failure(NfcUnlockError.TagLost, MAC), result)
        assertTrue(states.last() is NfcUnlockState.TagLost)
    }

    @Test
    fun `signing failure is reported`() {
        coEvery { facade.getACL("1", "dev", MAC) } returns acl()
        coEvery { signer.sign(any()) } returns Result.failure(IllegalStateException("x"))

        val result = run(FakeMailbox(ArrayDeque(listOf(aclOk))))

        assertTrue((result as NfcUnlockResult.Failure).error is NfcUnlockError.SigningFailed)
    }

    private companion object {
        const val MAC = "AA:BB:CC:DD:EE:FF"
    }
}
