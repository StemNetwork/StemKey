package org.stem.wallet

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

@Composable
internal fun ReceiveContractTransfer(model: WalletModel, modifier: Modifier, back: () -> Unit) {
    val kind = TransferKind.CONTRACT
    val hub = model.transfers
    val inbox = hub?.incoming(kind)
    val valid = inbox?.let { activeTransfer(it.invitation) } ?: false
    val review = model.transferContractReview.takeIf { valid }
    val now = rememberAppTime()
    val expired = review?.let { it.signatures == null && it.entry.expired(now) } == true
    var address by rememberSaveable { mutableStateOf(model.peerDevices?.relay.orEmpty()) }
    val focus = LocalFocusManager.current

    Page(modifier.testTag("wallet-receive-contract-transfer"), footer = {
        when {
            review != null -> Primary(stringResource(incomingContractAction(review.signatures, review.existing?.result != null)),
                !expired && !model.busy, R.drawable.stemkey_ic_check, model::saveTransferredContract)
            !valid -> Primary(stringResource(R.string.contract_transfer_create_code),
                hub != null && model.appStoreError == null && !model.busy && (address.isNotBlank() || inbox != null),
                R.drawable.stemkey_ic_qr_code) {
                focus.clearFocus()
                model.createTransferInvitation(kind, inbox?.invitation?.relay ?: address)
            }
            inbox?.frame != null -> Primary(stringResource(R.string.contract_transfer_review), !model.busy,
                R.drawable.stemkey_ic_clipboard_text, model::openTransferredContract)
            else -> Primary(stringResource(if (model.busy) R.string.contract_transfer_checking else R.string.contract_transfer_check),
                !model.busy, R.drawable.stemkey_ic_arrows_clockwise) { model.checkTransfer(kind) }
        }
    }) {
        val heading = when {
            review == null -> R.string.contract_transfer_receive
            review.signatures != null -> R.string.contract_transfer_review_signatures
            else -> R.string.contract_transfer_review
        }
        PageHeading(stringResource(heading), review?.entry?.title, stringResource(R.string.back_contract_requests),
            !model.busy, back)
        when {
            review != null -> IncomingContractFacts(review.entry, review.signatures, review.existing?.result != null)
            inbox == null -> {
                Text(stringResource(R.string.contract_transfer_receive_help), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Field(stringResource(R.string.contract_transfer_relay), address, { address = it.take(301); model.dismissError() },
                    type = KeyboardType.Uri)
            }
            !valid -> Text(stringResource(R.string.contract_transfer_expired), color = MaterialTheme.colorScheme.onSurfaceVariant)
            inbox.frame == null -> {
                TransferInvitationQr(inbox.invitation.code, !model.busy, Modifier.align(Alignment.CenterHorizontally))
                ReviewRow(stringResource(R.string.contract_transfer_relay), inbox.invitation.relay, identifier = true)
                if (model.transferWaiting) Text(stringResource(R.string.contract_transfer_waiting),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (inbox != null && review == null) WalletTextButton(onClick = { model.cancelTransferInvitation(kind) }, enabled = !model.busy) {
            Text(stringResource(R.string.contract_transfer_cancel_code))
        }
        Alert(if (expired) stringResource(R.string.contract_expired) else model.error ?: model.appStoreError ?: model.transferStoreError)
    }
}

@Composable
private fun TransferInvitationQr(code: String, enabled: Boolean, modifier: Modifier) {
    val bitmap = remember(code) { WalletQr.bitmap(code).asImageBitmap() }
    val context = LocalContext.current
    val label = stringResource(R.string.contract_transfer_code_label)
    var copied by remember(code) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) { delay(1400); copied = false }
    }
    Image(bitmap, stringResource(R.string.contract_transfer_qr), modifier.size(210.dp))
    Text(stringResource(R.string.contract_transfer_code_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
    Secondary(stringResource(if (copied) R.string.wallet_copied else R.string.contract_transfer_copy_code),
        enabled, if (copied) R.drawable.stemkey_ic_check else R.drawable.stemkey_ic_copy) {
        val clip = ClipData.newPlainText(label, code)
        if (Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        copied = true
    }
}

@Composable
internal fun SendContractTransfer(model: WalletModel, entry: ExternalContract, modifier: Modifier, back: () -> Unit) {
    val kind = TransferKind.CONTRACT
    val subject = remember(entry.id, entry.result) { entry.transferSubject() }
    val hub = model.transfers
    val delivery = hub?.outgoing(kind, subject)
    val valid = delivery?.let { activeTransfer(it.invitation) } ?: false
    val expired = entry.result == null && entry.expired(rememberAppTime())
    var address by rememberSaveable(subject) { mutableStateOf(model.peerDevices?.relay.orEmpty()) }
    var code by remember(subject) { mutableStateOf("") }
    var scanning by remember(subject) { mutableStateOf(false) }
    val focus = LocalFocusManager.current

    LaunchedEffect(delivery?.uploaded) {
        if (delivery?.uploaded == true) code = ""
    }

    Page(modifier.testTag("wallet-send-contract-transfer"), footer = {
        if (delivery?.received == true) Primary(stringResource(R.string.done), !model.busy, back)
        else if (delivery == null) Primary(stringResource(if (model.busy) R.string.contract_transfer_preparing else R.string.contract_transfer_send),
            hub != null && address.isNotBlank() && code.isNotBlank() && !expired && !model.busy, R.drawable.stemkey_ic_arrow_up_right) {
            focus.clearFocus()
            model.sendContractTransfer(entry.id, subject, address, code)
        }
    }) {
        PageHeading(stringResource(if (entry.result == null) R.string.contract_transfer_request_title else R.string.contract_transfer_signatures_title),
            entry.title, stringResource(R.string.contract_transfer_back_contract), !model.busy, back)
        if (delivery == null) {
            Text(stringResource(R.string.contract_transfer_send_help), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Field(stringResource(R.string.contract_transfer_relay), address, { address = it.take(301); model.dismissError() }, type = KeyboardType.Uri)
            Field(stringResource(R.string.contract_transfer_code_label), code, { code = it.take(512); model.dismissError() }, lines = 3, identifier = true)
            Secondary(stringResource(R.string.contract_transfer_scan), !model.busy, R.drawable.stemkey_ic_scan) {
                focus.clearFocus()
                scanning = true
            }
        } else {
            val status = when {
                delivery.received -> R.string.contract_transfer_received
                !delivery.uploaded && !valid -> R.string.contract_transfer_expired_delivery
                !valid -> R.string.contract_transfer_expired_receipt
                delivery.uploaded -> R.string.contract_transfer_uploaded
                else -> R.string.contract_transfer_queued
            }
            Text(stringResource(status), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.titleMedium)
            if (delivery.received || !valid) Secondary(stringResource(R.string.contract_transfer_new), !model.busy) {
                model.clearSentTransfer(kind, subject)
            }
        }
        Alert(if (expired && delivery == null) stringResource(R.string.contract_expired) else
            model.error ?: model.transferStoreError ?: hub?.error)
    }
    if (scanning) ScanQrSheet({ scanning = false }, { code = it; scanning = false }, QrScanTarget.TRANSFER)
}
