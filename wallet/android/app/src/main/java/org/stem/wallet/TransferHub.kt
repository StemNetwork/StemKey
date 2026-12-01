package org.stem.wallet

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class TransferHub(private val storage: WalletFiles, initial: TransferBook) {
    private val mutex = Mutex()
    private var active = true
    private var book by mutableStateOf(initial)
    var error by mutableStateOf<String?>(null)
        private set

    fun incoming(kind: TransferKind) = book.incoming.firstOrNull { it.invitation.kind == kind }
    fun outgoing(kind: TransferKind, subject: String? = null) = book.outgoing.firstOrNull {
        it.invitation.kind == kind && (kind != TransferKind.CONTRACT || it.subject == subject)
    }

    fun close() {
        active = false
        book = TransferBook()
        error = null
    }

    suspend fun invite(kind: TransferKind, relay: String) = mutex.withLock {
        val address = peerRelayAddress(relay)
        val offer = DeviceTransfer.create(kind, address)
        save(book.copy(incoming = book.incoming.filterNot { it.invitation.kind == kind } + TransferInbox(offer)))
    }

    suspend fun cancelReceive(kind: TransferKind) = mutex.withLock {
        save(book.copy(incoming = book.incoming.filterNot { it.invitation.kind == kind }))
    }

    suspend fun check(kind: TransferKind): Boolean = mutex.withLock {
        val inbox = incoming(kind) ?: error("Create a receiving code first.")
        val fetched = withContext(Dispatchers.IO) {
            DeviceTransfer.parse(inbox.invitation).use { channel ->
                val frame = PeerRelay(channel.relay).transfer(channel) ?: return@withContext null
                checkedPayload(channel, frame).fill(0)
                DeviceTransfer.encodeFrame(frame)
            }
        }
        if (fetched != null) save(book.copy(incoming = book.incoming.map { if (it == inbox) inbox.copy(frame = fetched) else it }))
        fetched != null
    }

    suspend fun open(kind: TransferKind): Pair<ByteArray, TransferReceipt> = mutex.withLock {
        val inbox = incoming(kind) ?: error("Create a receiving code first.")
        withContext(Dispatchers.Default) {
            val frame = DeviceTransfer.decodeFrame(inbox.frame ?: error("Check for a transfer first."))
            DeviceTransfer.parse(inbox.invitation).use { channel -> checkedPayload(channel, frame) to channel.receipt(frame) }
        }
    }

    suspend fun accept(kind: TransferKind, receipt: TransferReceipt, store: suspend () -> Unit = {}) = mutex.withLock {
        val inbox = incoming(kind) ?: error("Create a receiving code first.")
        val frame = DeviceTransfer.decodeFrame(inbox.frame ?: error("Check for a transfer first."))
        DeviceTransfer.parse(inbox.invitation).use { channel ->
            check(channel.receipt(frame) == receipt) { "The received transfer changed. Open it again." }
        }
        require(book.receipts.size < 16) { "Wait for earlier transfer receipts to be delivered." }
        check(active) { "The wallet changed during the transfer." }
        store()
        save(book.copy(incoming = book.incoming.filterNot { it.invitation.kind == kind },
            receipts = book.receipts + receipt))
    }

    suspend fun send(invite: TransferInvite, subject: String?, create: suspend () -> ByteArray) = mutex.withLock {
        val previous = book.outgoing.firstOrNull { it.invitation == invite }
        if (previous != null) {
            check(previous.subject == subject) { "This invitation already carries a different request." }
            if (!previous.received) deliver(previous)
            return@withLock
        }
        if (invite.kind == TransferKind.CONTRACT) {
            check(subject != null)
            require(outgoing(invite.kind, subject) != null ||
                book.outgoing.count { it.invitation.kind == invite.kind } < 2 * MAX_EXTERNAL_CONTRACTS) {
                "Clear an earlier contract delivery before starting another."
            }
        }
        val delivery = DeviceTransfer.parse(invite).use { channel ->
            val payload = create()
            try {
                val frame = withContext(Dispatchers.Default) { channel.seal(payload) }
                TransferDelivery(invite, subject, DeviceTransfer.encodeFrame(frame))
            } finally { payload.fill(0) }
        }
        replaceOutgoing(delivery)
        deliver(delivery)
    }

    suspend fun clearSent(kind: TransferKind, subject: String? = null) = mutex.withLock {
        val previous = outgoing(kind, subject) ?: return@withLock
        save(book.copy(outgoing = book.outgoing - previous))
    }

    suspend fun poll() = mutex.withLock {
        if (!active) return@withLock
        try {
            val now = peerNow()
            val valid = book.copy(receipts = book.receipts.filter { it.deadline > now },
                outgoing = book.outgoing.filter { runCatching {
                    DeviceTransfer.parse(it.invitation, now, receipt = true).close()
                }.isSuccess })
            if (valid != book) save(valid)
            for (receipt in book.receipts) {
                withContext(Dispatchers.IO) { PeerRelay(receipt.relay).sendTransferReceipt(receipt) }
                save(book.copy(receipts = book.receipts - receipt))
            }
            for (transfer in book.outgoing.filterNot { it.received }) deliver(transfer)
            error = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (active) error = failure.message?.take(240) ?: "The transfer relay could not be reached."
        }
    }

    private suspend fun deliver(delivery: TransferDelivery) {
        val current = withContext(Dispatchers.IO) {
            DeviceTransfer.parse(delivery.invitation, receipt = true).use { channel ->
                val remote = PeerRelay(channel.relay)
                val frame = DeviceTransfer.decodeFrame(delivery.frame)
                val proof = remote.transferReceipt(channel.mailbox)
                when {
                    proof != null -> {
                        check(channel.verifies(frame, proof)) { "The transfer receipt could not be verified." }
                        delivery.copy(uploaded = true, received = true, frame = "")
                    }
                    !delivery.uploaded && peerNow() < channel.expires -> {
                        remote.transfer(channel, frame)
                        delivery.copy(uploaded = true)
                    }
                    else -> delivery
                }
            }
        }
        if (current != delivery) replaceOutgoing(current)
    }

    private suspend fun replaceOutgoing(delivery: TransferDelivery) {
        val previous = outgoing(delivery.invitation.kind, delivery.subject)
        save(book.copy(outgoing = book.outgoing.filterNot { it == previous } + delivery))
    }

    private fun checkedPayload(channel: DeviceTransfer.Channel, frame: ByteArray): ByteArray = try {
        channel.open(frame)
    } catch (_: javax.crypto.AEADBadTagException) {
        error("The encrypted transfer could not be verified.")
    }

    private suspend fun save(updated: TransferBook) {
        check(active) { "The wallet changed during the transfer." }
        withContext(NonCancellable) {
            withContext(Dispatchers.IO) { storage.transfers(updated) }
            if (active) book = updated
        }
    }
}
