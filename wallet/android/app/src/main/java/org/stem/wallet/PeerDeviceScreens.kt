package org.stem.wallet

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
internal fun PeerDevicePage(model: WalletModel, modifier: Modifier, back: () -> Unit, review: (PeerInboxItem) -> Unit) {
    val hub = model.peerDevices
    if (hub == null) {
        Page(modifier) {
            PageHeading(stringResource(R.string.paired_devices), backLabel = stringResource(R.string.back_link), back = back)
            Alert(model.peerStoreError)
        }
        return
    }
    val focus = LocalFocusManager.current
    val context = LocalContext.current
    val pending = hub.pairing
    val candidate = hub.candidate
    var configuring by rememberSaveable { mutableStateOf(false) }
    var joining by rememberSaveable { mutableStateOf(false) }
    var address by rememberSaveable(hub.relay) { mutableStateOf(hub.relay) }
    var code by remember { mutableStateOf("") }
    var scanning by remember { mutableStateOf(false) }
    var forgetting by remember { mutableStateOf<PairedPeer?>(null) }
    var renaming by remember { mutableStateOf<PairedPeer?>(null) }
    var label by remember { mutableStateOf("") }
    var discarding by remember { mutableStateOf<PeerInboxItem?>(null) }

    LaunchedEffect(pending, hub.relay) {
        if (pending != null) {
            joining = false
            code = ""
        }
        if (hub.relay.isNotEmpty()) configuring = false
    }

    Page(modifier, footer = {
        when {
            hub.relay.isEmpty() || configuring -> Primary("Save relay", address.isNotBlank() && !model.busy) {
                focus.clearFocus()
                model.configurePeerRelay(address)
            }
            pending?.localApproved == true -> Unit
            pending != null && candidate != null -> Primary("Codes match", !model.busy, R.drawable.stemkey_ic_check, model::confirmPeerPairing)
            pending != null -> Unit
            joining -> Primary("Join device", code.isNotBlank() && !model.busy, R.drawable.stemkey_ic_link_simple) { focus.clearFocus(); model.joinPeerPairing(code) }
            else -> Primary("Create pairing code", !model.busy, R.drawable.stemkey_ic_link_simple, model::startPeerPairing)
        }
    }) {
        val subheading = when {
            pending != null && candidate != null -> "Confirm on both devices"
            pending != null -> "Waiting for another device"
            else -> null
        }
        PageHeading(stringResource(R.string.paired_devices), subheading, stringResource(R.string.back_link), !model.busy, back)
        Alert(model.error ?: hub.connectionError)
        if (hub.relay.isEmpty() || configuring) {
            Field("HTTPS relay address", address, { address = it.take(301); model.dismissError() })
            if (configuring) Secondary("Cancel", !model.busy) { configuring = false }
        } else if (pending != null) {
            when {
                candidate != null -> {
                    ReviewRow("Matching code", candidate.code, emphasized = true)
                    Text("Check that the code is the same on the other device.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (pending.localApproved) Text("Waiting for the other device to confirm.", style = MaterialTheme.typography.titleMedium)
                }
                pending.role == PeerRole.INVITER -> {
                    val qr = remember(pending.invitation) { WalletQr.bitmap(pending.invitation).asImageBitmap() }
                    Image(qr, "Device pairing QR", Modifier.align(Alignment.CenterHorizontally).size(218.dp))
                    Text("Scan from Paired devices on the other wallet. The code expires in 10 minutes.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Secondary("Copy pairing code", !model.busy, R.drawable.stemkey_ic_copy) {
                        context.getSystemService(ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText("Stem device pairing", pending.invitation))
                    }
                }
            }
            if (!pending.localApproved) Secondary("Cancel pairing", !model.busy, R.drawable.stemkey_ic_x, model::cancelPeerPairing)
        } else if (joining) {
            Field("Pairing code", code, { code = it.take(512); model.dismissError() }, lines = 3, identifier = true)
            Secondary("Scan pairing QR", !model.busy, R.drawable.stemkey_ic_scan) { scanning = true }
            WalletTextButton(onClick = { joining = false; code = ""; model.dismissError() }, enabled = !model.busy) { Text("Cancel") }
        } else {
            if (hub.pendingDeliveries > 0) Text("Queued deliveries · ${hub.pendingDeliveries}")
            if (hub.pendingRemovals > 0) Text("Pending device removals · ${hub.pendingRemovals}")
            hub.removedNotice?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Secondary("Enter a pairing code", !model.busy) { joining = true; model.dismissError() }
            val incoming = model.pendingPeerApprovals
            if (incoming.isNotEmpty()) Text(stringResource(R.string.from_paired_devices), style = MaterialTheme.typography.titleMedium)
            incoming.forEach { item ->
                PeerRequestRow(item, model.peerInboxPreviews[item], !model.busy,
                    review = { review(item) }, dismiss = { discarding = item })
            }
            if (hub.peers.isEmpty()) Text("No paired devices yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            else {
                Text("Connected devices", style = MaterialTheme.typography.titleMedium)
                hub.peers.forEach { peer ->
                    ReviewRow("Device", peer.name)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        WalletTextButton(onClick = { label = peer.name; renaming = peer }, enabled = !model.busy,
                            modifier = Modifier.testTag("rename-peer-${peer.id}").semantics { contentDescription = "Rename ${peer.name}" }) {
                            Text("Rename")
                        }
                        WalletTextButton(onClick = { forgetting = peer }, enabled = !model.busy,
                            modifier = Modifier.testTag("forget-peer-${peer.id}").semantics { contentDescription = "Forget ${peer.name}" }) {
                            Text("Forget")
                        }
                    }
                }
            }
            DetailsDisclosure("Transfer relay") {
                Text(hub.relay, fontFamily = FontFamily.Monospace)
                if (hub.peers.isEmpty() && hub.pendingRemovals == 0) WalletTextButton(onClick = { configuring = true }) { Text("Change relay") }
            }
        }
    }
    if (scanning) ScanQrSheet({ scanning = false }, { code = it; scanning = false })
    renaming?.let { peer ->
        AlertDialog(onDismissRequest = { renaming = null }, title = { Text("Rename device") }, text = {
            Field("Device name", label, { label = it.take(40) })
        }, confirmButton = {
            WalletTextButton(onClick = { renaming = null; model.renamePeerDevice(peer.id, label) }, enabled = label.isNotBlank()) { Text("Save name") }
        }, dismissButton = { WalletTextButton(onClick = { renaming = null }) { Text("Cancel") } })
    }
    forgetting?.let { peer ->
        AlertDialog(onDismissRequest = { forgetting = null }, title = { Text("Forget this device?") },
            text = { Text("The pairing will be removed here and ${peer.name} will be notified through the relay.") },
            confirmButton = { WalletDestructiveButton(icon = R.drawable.stemkey_ic_trash, onClick = { forgetting = null; model.forgetPeerDevice(peer.id) }) { Text("Forget device") } },
            dismissButton = { WalletTextButton(onClick = { forgetting = null }) { Text("Cancel") } })
    }
    discarding?.let { item ->
        DismissPeerRequestDialog(cancel = { discarding = null }, confirm = {
            discarding = null
            model.dismissPeerRequest(item)
        })
    }
}

@Composable
internal fun PeerRequestRow(item: PeerInboxItem, preview: PeerInboxPreview?, enabled: Boolean, review: () -> Unit, dismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val textStyle = MaterialTheme.typography.bodySmall
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        Surface(onClick = review, modifier = Modifier.weight(1f).testTag("peer-message-${item.message.id}"),
            enabled = enabled, shape = MaterialTheme.shapes.medium, color = colors.surfaceContainer) {
            Column(Modifier.padding(CardInsets), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(preview?.title ?: stringResource(R.string.peer_device_request), style = MaterialTheme.typography.titleMedium)
                if (preview?.chain != null) {
                    val kind = stringResource(when {
                        preview.contract && preview.reply -> R.string.peer_contract_signatures
                        preview.contract -> R.string.peer_contract_request
                        preview.reply -> R.string.peer_approval_update
                        else -> R.string.peer_approval_request
                    })
                    val detail = listOfNotNull(kind, preview.space, preview.chain.label).joinToString(" · ")
                    Text(detail, color = colors.onSurfaceVariant, style = textStyle)
                }
                Text(stringResource(R.string.peer_request_from, item.peerName), color = colors.onSurfaceVariant, style = textStyle)
                Text(stringResource(R.string.peer_expires_on, peerDate(item.message.expires)), color = colors.onSurfaceVariant, style = textStyle)
            }
        }
        WalletTextButton(onClick = dismiss, enabled = enabled) { Text(stringResource(R.string.peer_dismiss)) }
    }
}

@Composable
internal fun DismissPeerRequestDialog(cancel: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = cancel, title = { Text(stringResource(R.string.peer_confirm_dismiss)) },
        confirmButton = { WalletTextButton(onClick = confirm) { Text(stringResource(R.string.peer_dismiss_request)) } },
        dismissButton = { WalletTextButton(onClick = cancel) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun PeerProposalPage(model: WalletModel, item: PeerInboxItem, modifier: Modifier, backLabel: String, back: () -> Unit,
    saved: (SpaceProposal) -> Unit) {
    val review = model.peerReview?.takeIf { it.item == item }
    var saving by remember(item) { mutableStateOf<SpaceProposal?>(null) }
    var returning by remember(item) { mutableStateOf(false) }
    val proposal = review?.proposal
    val member = proposal?.member(model.account?.optString(proposal.space.chain.profileKey))
    val canReturn = review != null && !review.reply && !review.proposal.expired && member != null && member.isNull("ballot") &&
        model.spaceReceipt(review.proposal) == null && model.councilResult(review.proposal) == null
    LaunchedEffect(model.busy, review, saving, returning) {
        val approved = saving
        if (!model.busy && approved != null) {
            saving = null
            if (model.error == null && review == null) saved(approved)
        }
        if (!model.busy && returning) {
            returning = false
            if (model.error == null && review == null) back()
        }
    }
    Page(modifier, footer = {
        when {
            canReturn -> Primary(stringResource(if (member?.getBoolean("approved") == true) R.string.peer_return_approval else R.string.peer_approve_and_return), !model.busy) {
                returning = true
                model.approveAndReturnPeerProposal()
            }
            review != null -> Primary(stringResource(R.string.peer_save_to_spaces), !model.busy && !review.proposal.expired) {
                saving = review.proposal
                model.savePeerProposal()
            }
            !model.busy -> Primary(stringResource(R.string.peer_open_request)) { model.openPeerRequest(item) }
        }
    }) {
        PageHeading(review?.proposal?.title ?: stringResource(R.string.peer_device_request),
            stringResource(R.string.peer_request_from, item.peerName), backLabel, !model.busy, back)
        if (review != null) ProposalFacts(review.proposal)
        else ReviewRow(stringResource(R.string.peer_request_expires), peerDate(item.message.expires))
        if (canReturn && review != null) Secondary(stringResource(R.string.peer_save_to_spaces), !model.busy) {
            saving = review.proposal
            model.savePeerProposal()
        }
        Alert(model.error)
    }
}

@Composable
internal fun SendToPeer(model: WalletModel, dismiss: () -> Unit, send: (String) -> Unit) {
    val peers = model.peerDevices?.peers.orEmpty()
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.peer_send_to_device)) }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            peers.forEach { peer -> Secondary(peer.name, !model.busy) { dismiss(); send(peer.id) } }
        }
    }, confirmButton = {}, dismissButton = { WalletTextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun peerDate(seconds: Long): String {
    val locale = walletLocale()
    return remember(locale, seconds) {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            .withLocale(locale).withZone(ZoneId.systemDefault()).format(Instant.ofEpochSecond(seconds))
    }
}
