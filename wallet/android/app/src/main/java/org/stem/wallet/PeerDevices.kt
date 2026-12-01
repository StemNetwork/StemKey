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
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64

internal const val MAX_PEER_BOOK_BYTES = 16 * 1024 * 1024

internal data class PeerDelivery(val peer: String, val message: PeerMessage, val frame: String, val digest: String,
    val website: Boolean = false) {
    fun encode() = JSONObject().put("peer", peer).put("message", message.encode()).put("frame", frame).put("digest", digest)
        .apply { if (website) put("website", true) }
    companion object {
        fun read(value: JSONObject) = PeerDelivery(value.getString("peer"), PeerMessage.read(value.getJSONObject("message")),
            value.getString("frame"), value.getString("digest"), value.optBoolean("website"))
    }
}

internal data class PeerClosure(val mailbox: String, val proof: String, val expires: Long) {
    fun encode() = JSONObject().put("mailbox", mailbox).put("proof", proof).put("expires", expires)
    companion object {
        fun read(value: JSONObject) = PeerClosure(value.getString("mailbox"), value.getString("proof"), value.getLong("expires"))
    }
}

internal data class PeerSeen(val peer: String, val message: PeerMessage, val acknowledged: Boolean = false,
    val approval: String? = null, val website: Boolean = false) {
    fun encode() = JSONObject().put("peer", peer).put("message", message.encode()).put("acknowledged", acknowledged)
        .put("approval", approval).apply { if (website) put("website", true) }
    companion object {
        fun read(value: JSONObject) = PeerSeen(value.getString("peer"), PeerMessage.read(value.getJSONObject("message")),
            value.getBoolean("acknowledged"), value.optString("approval").ifBlank { null }, value.optBoolean("website"))
    }
}

internal data class SentPeerProposal(val peer: String, val message: PeerMessage, val proposal: String) {
    fun encode() = JSONObject().put("peer", peer).put("message", message.encode()).put("proposal", proposal)
    companion object {
        fun read(value: JSONObject) = SentPeerProposal(value.getString("peer"), PeerMessage.read(value.getJSONObject("message")),
            value.getString("proposal"))
    }
}

internal data class PeerBook(
    val relay: String = "",
    val pairing: PairSession? = null,
    val peers: List<PairedPeer> = emptyList(),
    val outbox: List<PeerDelivery> = emptyList(),
    val closures: List<PeerClosure> = emptyList(),
    val seen: List<PeerSeen> = emptyList(),
    val sentProposals: List<SentPeerProposal> = emptyList(),
) {
    fun encode() = JSONObject().put("relay", relay).put("pairing", pairing?.encode() ?: JSONObject.NULL)
        .put("peers", peers.map(PairedPeer::encode).asJson()).put("outbox", outbox.map(PeerDelivery::encode).asJson())
        .put("closures", closures.map(PeerClosure::encode).asJson()).put("seen", seen.map(PeerSeen::encode).asJson())
        .put("sent_proposals", sentProposals.map(SentPeerProposal::encode).asJson())

    companion object {
        fun read(value: JSONObject) = PeerBook(value.getString("relay"), value.optJSONObject("pairing")?.let(PairSession::read),
            value.getJSONArray("peers").objects().map(PairedPeer::read), value.getJSONArray("outbox").objects().map(PeerDelivery::read),
            value.getJSONArray("closures").objects().map(PeerClosure::read), value.getJSONArray("seen").objects().map(PeerSeen::read),
            value.optJSONArray("sent_proposals")?.objects().orEmpty().map(SentPeerProposal::read))
    }
}

internal data class PeerInboxItem(val peerId: String, val peerName: String, val message: PeerMessage)
internal data class PeerProposalReview(val item: PeerInboxItem, val proposal: SpaceProposal, val reply: Boolean)
internal data class PeerContractReview(val item: PeerInboxItem, val entry: ExternalContract, val existing: ExternalContract?,
    val signatures: JSONObject?)

internal sealed interface PeerEnvelope
internal data class PeerProposalEnvelope(val packet: String, val replyTo: String?) : PeerEnvelope

internal data class PeerContractEnvelope(val document: ExternalContractDocument, val expires: Long,
    val result: JSONObject?) : PeerEnvelope {
    init {
        require(result == null || result.toString().toByteArray(Charsets.UTF_8).size <= MAX_APP_MESSAGE_BYTES) {
            "The signature file exceeds 512 KiB"
        }
    }

    fun encode() = JSONObject().put("format", FORMAT).put("document", document.encode()).put("expires", expires).apply {
        result?.let { put("result", it) }
    }

    companion object {
        const val FORMAT = "stem-peer-contract-1"

        fun read(value: JSONObject): PeerContractEnvelope {
            value.appFields(setOf("format", "document", "expires"), setOf("result"))
            require(value.get("format") == FORMAT) { "Unknown contract transfer format." }
            val document = ExternalContractDocument.read(value.getJSONObject("document").toString())
            val expires = value.get("expires")
            require(expires is Int || expires is Long) { "Invalid contract expiry" }
            val result = if (value.has("result")) value.getJSONObject("result") else null
            return PeerContractEnvelope(document, (expires as Number).toLong(), result)
        }
    }
}

internal data class PeerInboxPreview(val title: String? = null, val space: String? = null,
    val chain: RecipientChain? = null, val reply: Boolean = false, val contract: Boolean = false)

internal class PeerDevices(private val storage: WalletFiles, initial: PeerBook) {
    private val lock = Mutex()
    private val encode = Base64.getUrlEncoder().withoutPadding()
    private val decode = Base64.getUrlDecoder()
    private var book by mutableStateOf(initial)
    private var active = true
    private var closingNotice by mutableStateOf<String?>(null)
    val relay get() = book.relay
    val pairing get() = book.pairing
    val peers get() = book.peers
    val pendingDeliveries get() = book.outbox.size
    val pendingRemovals get() = book.closures.size
    val removedNotice get() = closingNotice
    val returnedApprovals get() = book.seen.asReversed().mapNotNull { entry ->
        entry.approval?.let { proposal -> book.peers.firstOrNull { it.id == entry.peer }?.let { proposal to it.name } }
    }.distinctBy { it.first }.toMap()
    var candidate by mutableStateOf<PairCandidate?>(null)
        private set
    var inbox by mutableStateOf<List<PeerInboxItem>>(emptyList())
        private set
    var websiteInbox by mutableStateOf<List<PeerInboxItem>>(emptyList())
        private set
    var connectionError by mutableStateOf<String?>(null)
        private set
    fun showError(message: String?) { if (active) connectionError = message ?: "The device relay could not be reached." }

    fun close() {
        active = false
        book = PeerBook()
        candidate = null
        inbox = emptyList()
        websiteInbox = emptyList()
        closingNotice = null
    }

    suspend fun configure(text: String) = lock.withLock {
        val address = peerRelayAddress(text)
        if (book.relay == address) return@withLock
        require(book.peers.isEmpty() && book.pairing == null && book.closures.isEmpty()) {
            "Finish pairing or remove existing devices before changing the relay."
        }
        save(PeerBook(relay = address))
        connectionError = null
    }

    suspend fun invite() = lock.withLock {
        requirePairingAvailable()
        save(book.copy(pairing = PeerPairing.start(relay)))
        candidate = null
    }

    suspend fun join(code: String) = lock.withLock {
        requirePairingAvailable()
        val session = PeerPairing.join(code.trim(), relay)
        save(book.copy(pairing = session))
        synchronizePair(PeerRelay(relay), PeerPairing.invite(session.invitation, relay), session)
    }

    private fun requirePairingAvailable() {
        require(relay.isNotEmpty()) { "Set a transfer relay first." }
        require(book.peers.size < 16) { "This wallet already has 16 paired devices." }
        require(book.pairing == null) { "Continue or cancel the current pairing." }
    }

    suspend fun cancelPairing() = lock.withLock {
        require(book.pairing?.localApproved != true) { "This device has approved. It is waiting for the other device." }
        save(book.copy(pairing = null))
        candidate = null
        connectionError = null
    }

    suspend fun confirm() = lock.withLock {
        val current = book.pairing ?: error("There is no pending device pairing.")
        val offer = PeerPairing.invite(current.invitation, relay)
        check(PeerPairing.candidate(current, offer) != null) { "Wait for the other device to join." }
        val approved = current.copy(localApproved = true)
        save(book.copy(pairing = approved))
        synchronizePair(PeerRelay(relay), offer, approved)
    }

    suspend fun rename(id: String, name: String) = lock.withLock {
        val label = name.trim()
        require(label.length in 1..40 && label.none { it.isISOControl() }) { "Enter a device name of up to 40 characters." }
        val peer = peer(id)
        val updated = PairedPeer(peer.id, label, peer.root, peer.role)
        save(book.copy(peers = book.peers.map { if (it.id == id) updated else it }))
        inbox = inbox.map { if (it.peerId == id) it.copy(peerName = label) else it }
        websiteInbox = websiteInbox.map { if (it.peerId == id) it.copy(peerName = label) else it }
    }

    suspend fun forget(id: String) = lock.withLock {
        val peer = peer(id)
        val recipient = peer.role.other
        val closure = PeerClosure(PeerPairing.inbox(peer, recipient), encode.encodeToString(PeerPairing.closure(peer, recipient)),
            peerNow() + PEER_CLOSURE_LIFETIME)
        save(removePeer(id).copy(closures = book.closures + closure))
        inbox = inbox.filterNot { it.peerId == id }
        websiteInbox = websiteInbox.filterNot { it.peerId == id }
    }

    suspend fun queue(id: String, proposal: SpaceProposal, reply: PeerInboxItem? = null) = lock.withLock {
        val peer = peer(id)
        check(!proposal.expired) { "This proposal has expired." }
        if (reply != null) check(reply.peerId == id && contains(reply)) { "This request is no longer in the inbox." }
        val bytes = JSONObject().put("format", "stem-peer-space-1").put("proposal", JSONObject(proposal.packet)).put("reply_to", reply?.message?.id)
            .toString().toByteArray(Charsets.UTF_8)
        val delivery = delivery(peer, bytes, minOf(proposal.deadline, reply?.message?.expires ?: Long.MAX_VALUE)) ?: return@withLock
        val outgoing = book.copy(outbox = book.outbox + delivery)
        if (reply == null) {
            val requests = book.sentProposals.filter { it.message.expires > peerNow() }.takeLast(1023)
            save(outgoing.copy(sentProposals = requests + SentPeerProposal(id, delivery.message, proposal.id)))
        } else {
            save(outgoing.copy(seen = book.seen + PeerSeen(id, reply.message)))
            removeItem(reply)
        }
    }

    suspend fun queueContract(id: String, entry: ExternalContract) = lock.withLock {
        val peer = peer(id)
        val bytes = entry.envelope().encode().toString().toByteArray(Charsets.UTF_8)
        val delivery = delivery(peer, bytes, if (entry.result == null) entry.expires else Long.MAX_VALUE) ?: return@withLock
        save(book.copy(outbox = book.outbox + delivery))
    }

    private fun delivery(peer: PairedPeer, bytes: ByteArray, deadline: Long): PeerDelivery? {
        val digest = encode.encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))
        if (book.outbox.any { it.peer == peer.id && it.digest == digest }) return null
        require(book.outbox.size < 8) { "Wait for a queued request to be delivered." }
        val standard = PeerPairing.newMessage()
        val message = standard.copy(expires = minOf(standard.expires, deadline))
        check(message.expires > peerNow()) { "This request has expired." }
        return PeerDelivery(peer.id, message, encode.encodeToString(PeerPairing.seal(peer, message, bytes)), digest)
    }

    suspend fun applyReply(item: PeerInboxItem, envelope: PeerProposalEnvelope, proposal: String,
        merge: suspend () -> Boolean?): Boolean = lock.withLock {
        val request = book.sentProposals.firstOrNull {
            it.peer == item.peerId && it.message.id == envelope.replyTo && it.proposal == proposal && it.message.expires > peerNow()
        }
        if (request == null || !contains(item) || item.message.expires <= peerNow()) return@withLock false
        val added = merge() ?: return@withLock false
        rememberSeen(item, proposal.takeIf { added })
        true
    }

    suspend fun fetch(item: PeerInboxItem): PeerEnvelope = lock.withLock {
        val peer = peer(item.peerId)
        check(contains(item)) { "This request is no longer in the inbox." }
        val result = withContext(Dispatchers.IO) {
            val frame = PeerRelay(relay).message(PeerPairing.inbox(peer, peer.role), item.message)
                ?: error("This request is no longer on the relay.")
            val plain = PeerPairing.open(peer, item.message, frame)
            val document = JSONObject(plain.toString(Charsets.UTF_8))
            when (document.getString("format")) {
                "stem-peer-space-1" -> {
                    val reply = document.optString("reply_to").ifBlank { null }
                    require(reply == null || Regex("[0-9a-f]{32}").matches(reply)) { "Invalid approval response." }
                    PeerProposalEnvelope(document.getJSONObject("proposal").toString(), reply)
                }
                PeerContractEnvelope.FORMAT -> PeerContractEnvelope.read(document)
                else -> error("Unknown device request.")
            }
        }
        ensureActive()
        result
    }

    suspend fun seen(item: PeerInboxItem) = lock.withLock { rememberSeen(item, null) }

    suspend fun accept(item: PeerInboxItem, store: suspend () -> Unit) = lock.withLock {
        peer(item.peerId)
        check(contains(item) && item.message.expires > peerNow()) { "This request is no longer in the inbox." }
        store()
        rememberSeen(item, null)
    }

    suspend fun fetchWebsite(item: PeerInboxItem): PeerWebsiteCall = lock.withLock {
        val peer = peer(item.peerId)
        check(item in websiteInbox) { "This browser request is no longer available." }
        val document = withContext(Dispatchers.IO) {
            val frame = PeerRelay(relay).message(PeerPairing.websiteInbox(peer, peer.role), item.message)
                ?: error("This browser request is no longer on the relay.")
            JSONObject(PeerPairing.open(peer, item.message, frame, website = true).toString(Charsets.UTF_8))
        }
        ensureActive()
        PeerWebsiteCall.read(item, document)
    }

    suspend fun replyWebsite(request: PeerWebsiteCall, response: JSONObject) = lock.withLock {
        val item = request.item
        val peer = peer(item.peerId)
        check(item in websiteInbox && item.message.expires > peerNow()) { "This browser request has expired." }
        require(book.outbox.size < 8) { "Wait for queued requests to be delivered." }
        val data = JSONObject().put("format", PEER_WEBSITE_REPLY).put("origin", request.site.origin)
            .put("response", response).toString().toByteArray(Charsets.UTF_8)
        val bytes = if (data.size <= PEER_FRAME_LIMIT - 28) data else JSONObject().put("format", PEER_WEBSITE_REPLY)
            .put("origin", request.site.origin).put("response", request.call.failure("The wallet response is too large."))
            .toString().toByteArray(Charsets.UTF_8)
        val frame = PeerPairing.seal(peer, item.message, bytes, website = true)
        val delivery = PeerDelivery(peer.id, item.message, encode.encodeToString(frame), "", website = true)
        save(book.copy(outbox = book.outbox + delivery, seen = book.seen + PeerSeen(peer.id, item.message, website = true)))
        websiteInbox = websiteInbox - item
    }

    suspend fun discardWebsite(item: PeerInboxItem) = lock.withLock {
        if (item !in websiteInbox) return@withLock
        save(book.copy(seen = book.seen + PeerSeen(item.peerId, item.message, website = true)))
        websiteInbox = websiteInbox - item
    }

    private suspend fun rememberSeen(item: PeerInboxItem, approval: String?) {
        peer(item.peerId)
        if (book.seen.none { !it.website && it.peer == item.peerId && it.message.id == item.message.id }) {
            save(book.copy(seen = book.seen + PeerSeen(item.peerId, item.message, approval = approval)))
        }
        removeItem(item)
    }

    private fun contains(item: PeerInboxItem) = inbox.any { it.peerId == item.peerId && it.message == item.message }

    private fun removeItem(item: PeerInboxItem) {
        inbox = inbox.filterNot { it.peerId == item.peerId && it.message.id == item.message.id }
    }

    suspend fun poll() {
        lock.withLock {
            if (!active || relay.isEmpty()) return
            val adapter = PeerRelay(relay)
            val now = peerNow()
            val pending = book.pairing
            val offer = pending?.let { runCatching { PeerPairing.invite(it.invitation, relay, now) }.getOrNull() }
            val current = book.copy(pairing = pending.takeIf { offer != null },
                outbox = book.outbox.filter { it.message.expires > now }, closures = book.closures.filter { it.expires > now },
                seen = book.seen.filter { it.message.expires > now }, sentProposals = book.sentProposals.filter { it.message.expires > now })
            if (current != book) save(current)
            if (offer == null) candidate = null

            val failures = mutableListOf<String>()
            var transportUnavailable = false
            suspend fun attempt(block: suspend () -> Unit) {
                if (transportUnavailable) return
                try { block() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) {
                    transportUnavailable = error is IOException
                    failures += error.message ?: "The device relay could not be reached."
                }
            }
            if (offer != null) attempt { synchronizePair(adapter, offer, checkNotNull(pending)) }
            for (closure in book.closures) attempt {
                withContext(Dispatchers.IO) { adapter.closure(closure.mailbox, decode.decode(closure.proof), closure.expires) }
                save(book.copy(closures = book.closures - closure))
            }
            for (delivery in book.outbox) attempt {
                val target = peer(delivery.peer)
                withContext(Dispatchers.IO) {
                    val address = if (delivery.website) PeerPairing.websiteInbox(target, target.role.other)
                        else PeerPairing.inbox(target, target.role.other)
                    adapter.message(address, delivery.message, decode.decode(delivery.frame))
                }
                save(book.copy(outbox = book.outbox - delivery))
            }
            val items = inbox.filter { old -> old.message.expires > now && book.peers.any { it.id == old.peerId } }.toMutableList()
            val website = websiteInbox.filter { old -> old.message.expires > now && book.peers.any { it.id == old.peerId } }.toMutableList()
            for (remote in book.peers) attempt {
                val mailbox = PeerPairing.inbox(remote, remote.role)
                val closure = withContext(Dispatchers.IO) { adapter.closure(mailbox) }
                if (closure != null && MessageDigest.isEqual(closure, PeerPairing.closure(remote, remote.role))) {
                    save(removePeer(remote.id))
                    items.removeAll { it.peerId == remote.id }
                    website.removeAll { it.peerId == remote.id }
                    closingNotice = "${remote.name} ended the pairing."
                } else {
                    val appMailbox = PeerPairing.websiteInbox(remote, remote.role)
                    for (ack in book.seen.filter { it.peer == remote.id && !it.acknowledged }) {
                        withContext(Dispatchers.IO) { adapter.acknowledge(if (ack.website) appMailbox else mailbox, ack.message.id) }
                        save(book.copy(seen = book.seen.map { if (it == ack) it.copy(acknowledged = true) else it }))
                    }
                    val list = withContext(Dispatchers.IO) { adapter.list(mailbox) }
                    items.removeAll { it.peerId == remote.id }
                    items += list.filter { item -> book.seen.none { !it.website && it.peer == remote.id && it.message.id == item.id } }
                        .map { PeerInboxItem(remote.id, remote.name, it) }
                    val appList = withContext(Dispatchers.IO) { adapter.list(appMailbox) }
                    website.removeAll { it.peerId == remote.id }
                    website += appList.filter { item -> book.seen.none { it.website && it.peer == remote.id && it.message.id == item.id } }
                        .map { PeerInboxItem(remote.id, remote.name, it) }
                }
            }
            ensureActive()
            inbox = items.sortedBy { it.message.expires }
            websiteInbox = website.sortedBy { it.message.expires }
            connectionError = failures.firstOrNull()
        }
    }

    private suspend fun synchronizePair(adapter: PeerRelay, invite: PairInvite, session: PairSession) {
        var pending = session
        if (pending.role == PeerRole.JOINER) {
            withContext(Dispatchers.IO) { adapter.pairing(invite, "join", decode.decode(checkNotNull(pending.reply))) }
        } else if (pending.reply == null) {
            val reply = withContext(Dispatchers.IO) { adapter.pairing(invite, "join") } ?: return
            pending = pending.copy(reply = encode.encodeToString(reply))
            PeerPairing.candidate(pending, invite)
            save(book.copy(pairing = pending))
        }
        val key = PeerPairing.candidate(pending, invite) ?: return
        ensureActive()
        candidate = key
        if (!pending.localApproved) return
        val verified = withContext(Dispatchers.IO) {
            adapter.pairing(invite, pending.role.wire, PeerPairing.approval(key, pending.role))
            val proof = adapter.pairing(invite, pending.role.other.wire)
            proof != null && MessageDigest.isEqual(proof, PeerPairing.approval(key, pending.role.other))
        }
        if (verified) {
            val peer = PairedPeer(key.id, "Device ${key.id.takeLast(4).uppercase()}", key.root, key.role)
            save(book.copy(pairing = null, peers = book.peers + peer))
            candidate = null
        }
    }

    private fun peer(id: String) = book.peers.firstOrNull { it.id == id } ?: error("This device is no longer paired.")

    private fun removePeer(id: String) = book.copy(peers = book.peers.filterNot { it.id == id },
        outbox = book.outbox.filterNot { it.peer == id }, seen = book.seen.filterNot { it.peer == id },
        sentProposals = book.sentProposals.filterNot { it.peer == id })

    private fun ensureActive() { check(active) { "Unlock your wallet to continue." } }

    private suspend fun save(updated: PeerBook) {
        ensureActive()
        withContext(NonCancellable) {
            withContext(Dispatchers.IO) { storage.peers(updated) }
            if (active) book = updated
        }
    }
}
