package org.stem.wallet

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

@Composable
internal fun ReceiveDeviceTransfer(model: WalletModel, kind: TransferKind, modifier: Modifier,
    nameWallet: Boolean = false, addToLibrary: Boolean = false, back: () -> Unit) {
    val wallet = kind == TransferKind.WALLET
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val hub = model.transfers
    val income = hub?.incoming(kind)
    val valid = income?.let { activeTransfer(it.invitation) } ?: false
    val oldReview = model.transferWalletReview.takeIf { wallet && valid }
    val proposal = model.transferProposalReview.takeIf { !wallet && valid }
    var address by rememberSaveable { mutableStateOf(if (wallet) "" else model.peerDevices?.relay.orEmpty()) }
    val backupPassword = rememberPasswordInput(income?.invitation)
    val password = rememberPasswordInput(oldReview?.fileDigest)
    val confirmation = rememberPasswordInput(oldReview?.fileDigest)
    var walletName by remember { mutableStateOf("") }
    var settingPassword by remember(oldReview?.fileDigest) { mutableStateOf(false) }
    fun previousStep() {
        settingPassword = false
        password.clearText()
        confirmation.clearText()
        model.dismissError()
    }
    BackHandler(enabled = settingPassword && oldReview != null && !model.busy, onBack = ::previousStep)
    val title = proposal?.title ?: stringResource(when {
        oldReview != null && settingPassword -> R.string.transfer_set_wallet_password
        oldReview != null -> R.string.transfer_review_transferred_wallet
        income?.frame != null && wallet && valid -> R.string.transfer_wallet_received
        wallet -> R.string.transfer_receive_wallet
        else -> R.string.transfer_receive_proposal
    })
    LaunchedEffect(oldReview, backupPassword.text.isEmpty()) {
        if (oldReview != null && backupPassword.text.isEmpty() && !model.busy) model.resetTransferReview()
    }
    val canRestore = !model.busy && passwordsReady(password, confirmation)
    val canOpen = !model.busy && backupPassword.text.isNotEmpty()
    val restore: () -> Unit = {
        if (canRestore) {
            focus.clearFocus()
            model.restoreTransferredWallet(backupPassword.text.toString(), password.text.toString(), confirmation.text.toString(),
                walletName.takeIf { it.isNotBlank() }, addToLibrary)
        }
    }
    val open: () -> Unit = {
        if (canOpen) {
            focus.clearFocus()
            model.inspectTransferredWallet(backupPassword.text.toString(), addToLibrary)
        }
    }
    val wrongPassword = model.error?.takeIf { it == WRONG_BACKUP_PASSWORD && wallet && oldReview == null && income?.frame != null && valid }
    Page(modifier, footer = {
        when {
            oldReview != null && settingPassword -> Primary(stringResource(if (model.busy) R.string.restoring else R.string.restore_this_wallet),
                canRestore, restore)
            oldReview != null -> Primary(stringResource(R.string.transfer_continue_password), !model.busy) { settingPassword = true }
            proposal != null -> Primary(stringResource(R.string.peer_save_to_spaces), !proposal.expired && !model.busy, model::saveTransferredProposal)
            income == null || !valid -> Primary(stringResource(R.string.transfer_create_receiving_code), hub != null && !model.busy &&
                (address.isNotBlank() || income != null), R.drawable.stemkey_ic_qr_code) {
                focus.clearFocus()
                model.createTransferInvitation(kind, income?.invitation?.relay ?: address, addToLibrary)
            }
            income.frame == null -> Primary(stringResource(if (model.busy) R.string.transfer_checking else R.string.transfer_check),
                !model.busy, R.drawable.stemkey_ic_arrows_clockwise) {
                model.checkTransfer(kind, addToLibrary)
            }
            wallet -> Primary(stringResource(if (model.busy) R.string.opening else R.string.transfer_review_wallet), canOpen,
                R.drawable.stemkey_ic_clipboard_text, open)
            else -> Primary(stringResource(R.string.transfer_review_proposal), !model.busy, R.drawable.stemkey_ic_clipboard_text,
                model::openTransferredProposal)
        }
    }) {
        PageHeading(title, backLabel = stringResource(when {
            settingPassword -> R.string.transfer_review_wallet
            wallet -> R.string.back_restore_wallet
            else -> R.string.spaces
        }), enabled = !model.busy, back = if (settingPassword) ::previousStep else back)
        when {
            oldReview != null && settingPassword -> {
                if (nameWallet) Field(stringResource(R.string.wallet_name), walletName, { walletName = it.take(64) })
                NewWalletPasswordFields(password, confirmation, stringResource(R.string.new_wallet_password_min),
                    stringResource(R.string.confirm_new_wallet_password), !model.busy, restore, onEdit = model::dismissError)
            }
            oldReview != null -> BackupFacts(oldReview)
            proposal != null -> ProposalFacts(proposal)
            income == null -> {
                val hint = if (wallet) stringResource(R.string.transfer_receive_wallet_hint,
                    stringResource(R.string.backups_recovery), stringResource(R.string.backup_wallet_to_device))
                    else stringResource(R.string.transfer_receive_proposal_hint)
                Text(hint,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Field(stringResource(R.string.transfer_relay_address), address, { address = it.take(301); model.dismissError() })
            }
            !valid -> Text(stringResource(R.string.transfer_code_expired), color = MaterialTheme.colorScheme.onSurfaceVariant)
            income.frame == null -> {
                val code = income.invitation.code
                val qr = remember(code) { WalletQr.bitmap(code).asImageBitmap() }
                val codeLabel = stringResource(R.string.transfer_qr)
                Image(qr, codeLabel, Modifier.align(Alignment.CenterHorizontally).size(218.dp))
                Text(stringResource(R.string.transfer_scan_receiving_code), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Secondary(stringResource(R.string.transfer_copy_receiving_code), !model.busy, R.drawable.stemkey_ic_copy) {
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText(codeLabel, code))
                }
                if (model.transferWaiting) Text(stringResource(R.string.transfer_waiting_for_device), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            wallet -> PasswordField(stringResource(R.string.transfer_old_device_password), backupPassword, enabled = !model.busy,
                error = wrongPassword, onDone = open, onEdit = model::dismissError)
        }
        if (income != null && oldReview == null && proposal == null) {
            Secondary(stringResource(R.string.transfer_cancel_receiving_code), !model.busy) { model.cancelTransferInvitation(kind, addToLibrary) }
        }
        Alert(model.error.takeUnless { it == wrongPassword } ?: model.transferStoreError)
    }
}

@Composable
internal fun SendDeviceTransfer(model: WalletModel, kind: TransferKind, modifier: Modifier, back: () -> Unit) {
    val wallet = kind == TransferKind.WALLET
    val proposal = if (wallet) null else model.spaceReview
    val hub = model.transfers
    val delivery = hub?.outgoing(kind)?.takeIf { wallet || proposal != null && it.subject == proposal.id }
    val valid = delivery?.let { activeTransfer(it.invitation) } ?: false
    var address by rememberSaveable { mutableStateOf(model.peerDevices?.relay.orEmpty()) }
    var code by remember { mutableStateOf("") }
    val password = rememberPasswordInput()
    var scanning by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    LaunchedEffect(delivery?.uploaded) {
        if (delivery?.uploaded == true) {
            password.clearText()
            code = ""
        }
    }

    val canSend = hub != null && address.isNotBlank() && code.isNotBlank() && (!wallet || password.text.isNotEmpty()) && !model.busy
    val send: () -> Unit = {
        if (canSend) {
            focus.clearFocus()
            model.sendTransfer(kind, address, code, password.text.toString())
        }
    }
    val wrongPassword = model.error?.takeIf { it == WRONG_WALLET_PASSWORD && wallet && delivery == null }
    Page(modifier, footer = {
        if (delivery?.received == true) Primary("Done", !model.busy, back)
        else if (delivery == null) Primary(if (model.busy) "Preparing transfer…" else if (wallet) "Send encrypted wallet" else "Send proposal",
            canSend, R.drawable.stemkey_ic_arrow_up_right, send)
    }) {
        PageHeading(if (wallet) "Send wallet to another device" else "Send proposal to another device",
            proposal?.title, if (wallet) "Backups" else "Proposal", !model.busy, back)
        if (delivery == null) {
            Text(if (wallet) "Get the receiving code from the new device. It will ask for your current wallet password before you can restore."
                else "Get a receiving code from the other device.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Field("HTTPS relay address", address, { address = it.take(301); model.dismissError() })
            Field("Receiving code", code, { code = it.take(512); model.dismissError() }, lines = 3, identifier = true)
            Secondary("Scan receiving QR", !model.busy, R.drawable.stemkey_ic_scan) { scanning = true }
            if (wallet) {
                PasswordField(stringResource(R.string.transfer_current_wallet_password), password, enabled = !model.busy,
                    error = wrongPassword, onDone = send, onEdit = model::dismissError)
                BackupAppHistoryNotice(model)
            }
        } else {
            val label = when {
                delivery.received -> "Received on the other device"
                !delivery.uploaded && !valid -> "The receiving code expired before delivery."
                !valid -> "The receiving code expired. Checking for a saved receipt."
                delivery.uploaded -> "Waiting for the other device to save the transfer."
                else -> "Encrypted transfer queued."
            }
            Text(label, style = MaterialTheme.typography.titleMedium)
            if (delivery.received || !valid) {
                Secondary("Start a new transfer", !model.busy, R.drawable.stemkey_ic_arrows_clockwise) { model.clearSentTransfer(kind) }
            }
        }
        Alert(model.error.takeUnless { it == wrongPassword } ?: model.transferStoreError ?: hub?.error)
    }
    if (scanning) ScanQrSheet({ scanning = false }, { code = it; scanning = false }, QrScanTarget.TRANSFER)
}

@Composable
internal fun activeTransfer(invite: TransferInvite): Boolean {
    var now by remember { mutableLongStateOf(peerNow()) }
    LaunchedEffect(invite) {
        while (true) {
            delay(1000)
            now = peerNow()
        }
    }
    return remember(invite, now) { runCatching { DeviceTransfer.parse(invite, now).close() }.isSuccess }
}
