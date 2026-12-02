package org.stem.wallet

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import org.json.JSONObject

@Composable
internal fun ExternalContractRequests(model: WalletModel, modifier: Modifier, back: () -> Unit, setup: () -> Unit,
    open: (ExternalContract) -> Unit, openPeer: (PeerInboxItem) -> Unit, receive: () -> Unit, backLabel: String? = null) {
    var fileError by remember { mutableStateOf<String?>(null) }
    var filter by rememberSaveable { mutableStateOf(RequestFilter.ALL) }
    val picker = rememberWalletFile(MAX_APP_MESSAGE_BYTES, { model.importExternalContract(it, ContractRequestSource.FILE) }) { fileError = it }
    val now = rememberAppTime()
    val recovery = model.signingRecovery.filterIsInstance<AppSigningRecovery.External>()
    val saved = model.externalContracts.filter { entry -> recovery.none { it.id == entry.id } }
    val contracts = saved.filter { filter.matches(it.state(now)) }
    val incoming = model.pendingPeerApprovals.filter { model.peerInboxPreviews[it]?.contract == true }
    var dismissing by remember { mutableStateOf<PeerInboxItem?>(null) }
    Page(modifier, footer = {
        if (model.appStoreError == null) {
            if (model.profile == null) Primary(stringResource(R.string.network_settings), !model.busy, setup)
            else Primary(stringResource(R.string.contract_open_file), !model.busy, R.drawable.stemkey_ic_file_arrow_up, picker)
        }
    }) {
        PageHeading(stringResource(R.string.contract_requests), backLabel = backLabel ?: stringResource(R.string.contract_back_apps), back = back)
        Alert(model.appStoreError ?: fileError ?: model.error)
        recovery.forEach { work ->
            AppCard(stringResource(R.string.signing_recovery_status), work.title, work.request.chain.label,
                Modifier.testTag("external-contract-${work.id}")) { open(work.request) }
        }
        if (model.appStoreError == null) {
            if (model.profile != null) WalletTextButton(onClick = receive, enabled = !model.busy && model.transfers != null,
                icon = R.drawable.stemkey_ic_arrow_down_left) { Text(stringResource(R.string.contract_transfer_receive)) }
            if (incoming.isNotEmpty()) Text(stringResource(R.string.from_paired_devices), style = MaterialTheme.typography.titleLarge)
            incoming.forEach { item ->
                PeerRequestRow(item, model.peerInboxPreviews[item], !model.busy, review = { openPeer(item) }, dismiss = { dismissing = item })
            }
            if (saved.isNotEmpty()) {
                if (incoming.isNotEmpty()) Text(stringResource(R.string.contract_saved_requests), style = MaterialTheme.typography.titleLarge)
                RequestFilters(filter) { filter = it }
                if (contracts.isEmpty()) Text(stringResource(filter.empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (incoming.isEmpty() && recovery.isEmpty()) {
                Text(stringResource(R.string.contracts_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        contracts.forEach { item ->
            AppCard(appState(item.state(now)), item.title, "${item.chain.label} · ${stringResource(item.source.res)}",
                Modifier.testTag("external-contract-${item.id}")) { open(item) }
        }
    }
    dismissing?.let { item ->
        DismissPeerRequestDialog(cancel = { dismissing = null }, confirm = {
            dismissing = null
            model.dismissPeerRequest(item)
        })
    }
}

@Composable
internal fun PeerContractPage(model: WalletModel, review: PeerContractReview, modifier: Modifier, backLabel: String, back: () -> Unit) {
    val entry = review.entry
    val signatures = review.signatures
    val now = rememberAppTime()
    val expired = review.item.message.expires <= now || signatures == null && entry.expired(now)
    val action = incomingContractAction(signatures, review.existing?.result != null)
    Page(modifier, footer = {
        Primary(stringResource(action), !model.busy && !expired && model.appStoreError == null, model::savePeerContract)
    }) {
        PageHeading(entry.title, stringResource(R.string.peer_request_from, review.item.peerName), backLabel, !model.busy, back)
        Alert(if (expired) stringResource(R.string.contract_expired) else model.appStoreError ?: model.error)
        IncomingContractFacts(entry, signatures, review.existing?.result != null)
        ReviewRow(stringResource(R.string.peer_request_expires), peerDate(review.item.message.expires))
    }
}

@Composable
internal fun ExternalContractDetail(model: WalletModel, entry: ExternalContract, modifier: Modifier,
    back: () -> Unit, chooseAccount: () -> Unit, sendWithCode: () -> Unit) {
    val expired = entry.expired(rememberAppTime())
    val reviewed = model.externalContractReview?.takeIf { it.id == entry.id }
    val result = entry.result
    val merge = model.externalContractMerge?.takeIf { it.id == entry.id }
    if (merge != null) {
        ContractSignatureReview(model, entry, merge.preview, modifier, back)
        return
    }
    if (reviewed != null && entry.account == null) {
        val account = model.accounts.entries.firstOrNull { it.index == reviewed.account }?.name.orEmpty()
        ContractTransactionReview(model, entry.title, account, stringResource(entry.source.res), reviewed.summary, entry.content, modifier,
            external = true, expired = expired, back = back) { model.signExternalContract(entry.id) }
        return
    }

    val needsAccount = entry.signer != null && entry.signer != model.account?.getString(entry.chain.profileKey)
    var remove by remember(entry.id) { mutableStateOf(false) }
    var sending by remember(entry.id) { mutableStateOf(false) }
    var fileError by remember(entry.id) { mutableStateOf<String?>(null) }
    val signatures = rememberWalletFile(MAX_APP_MESSAGE_BYTES, { model.inspectExternalContractSignatures(entry.id, it) }) { fileError = it }
    Page(modifier, footer = {
        when {
            entry.account != null || expired && result != null -> Primary(stringResource(R.string.done), !model.busy, back)
            !expired && needsAccount -> Primary(stringResource(R.string.contract_choose_account), !model.busy, chooseAccount)
            !expired -> Primary(stringResource(if (model.busy) R.string.contract_preparing else R.string.contract_review_transaction), !model.busy, R.drawable.stemkey_ic_clipboard_text) {
                model.prepareExternalContract(entry.id)
            }
        }
    }) {
        val heading = when {
            result == null -> entry.title
            entry.account == null -> stringResource(R.string.peer_contract_signatures)
            else -> stringResource(R.string.contract_signed)
        }
        PageHeading(heading, if (result == null) entry.chain.label else entry.title,
            stringResource(R.string.back_contract_requests), !model.busy, back)
        Alert(if (result == null && expired) stringResource(R.string.contract_expired) else fileError ?: model.error)
        ReviewRow(stringResource(R.string.contract_source), stringResource(entry.source.res))
        if (result != null) {
            JsonDocumentActions(stringResource(R.string.contract_save_signed), stringResource(R.string.contract_copy_signed),
                "stem-contract-${entry.id.take(8)}.json", result)
            val signed = JSONObject(result)
            ReviewRow(stringResource(R.string.transaction_id), signed.getString("txId"), identifier = true)
            val groups = signed.optJSONArray("signedGroups")
            if (groups == null) ReviewRow(stringResource(R.string.contract_signed_group), (signed.getInt("signedGroup") + 1).toString())
            else ReviewRow(stringResource(R.string.contract_verified_signatures),
                (0 until groups.length()).joinToString(", ") { (groups.getInt(it) + 1).toString() })
            ContractDataDisclosure(result, signed = true)
        }
        Secondary(stringResource(R.string.contract_open_signatures), !model.busy, R.drawable.stemkey_ic_file_arrow_up) {
            model.dismissError()
            signatures()
        }
        if (model.peerDevices?.peers?.isNotEmpty() == true && (result != null || !expired)) {
            val label = stringResource(if (result == null) R.string.peer_send_to_device else R.string.peer_send_signatures)
            Secondary(label, !model.busy) { sending = true }
            model.peerQueueNotice?.let {
                Text(stringResource(R.string.peer_queued_for, it), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (model.transfers != null && (result != null || !expired)) {
            val label = stringResource(if (result == null) R.string.contract_transfer_send_request else R.string.contract_transfer_send_signatures)
            Secondary(label, !model.busy, R.drawable.stemkey_ic_arrow_up_right, sendWithCode)
        }
        val account = model.accounts.entries.firstOrNull { it.index == entry.account }?.name
            ?: model.accounts.selected.name.takeIf { entry.account == null && (result == null || !expired) }
        account?.let { ReviewRow(stringResource(R.string.contract_signing_account), it) }
        entry.signer?.let { ReviewRow(stringResource(R.string.contract_requested_signer), it, identifier = true) }
        if (entry.account == null) {
            ReviewRow(stringResource(R.string.peer_request_expires), peerDate(entry.expires))
            if (!expired && !needsAccount) WalletTextButton(onClick = chooseAccount, enabled = !model.busy) {
                Text(stringResource(R.string.contract_change_account))
            }
        }
        WalletTextButton(onClick = { remove = true }, enabled = !model.busy) { Text(stringResource(R.string.contract_remove)) }
    }
    if (sending) SendToPeer(model, dismiss = { sending = false }) { model.sendPeerContract(entry.id, it) }
    if (remove) AlertDialog(onDismissRequest = { remove = false }, title = { Text(stringResource(R.string.contract_remove_confirm)) },
        confirmButton = { WalletDestructiveButton(onClick = { remove = false; model.removeExternalContract(entry.id) }) { Text(stringResource(R.string.remove)) } },
        dismissButton = { WalletTextButton(onClick = { remove = false }) { Text(stringResource(R.string.cancel)) } })
}

internal fun incomingContractAction(signatures: JSONObject?, hasSavedSignatures: Boolean): Int = when {
    signatures == null -> R.string.peer_open_contract
    !hasSavedSignatures -> R.string.peer_save_signatures
    signatures.getJSONArray("added").length() == 0 -> R.string.peer_open_contract
    else -> R.string.contract_merge_signatures
}

@Composable
internal fun IncomingContractFacts(entry: ExternalContract, signatures: JSONObject?, hasSavedSignatures: Boolean) {
    if (signatures == null) {
        ReviewRow(stringResource(R.string.network), entry.chain.label)
        entry.signer?.let { ReviewRow(stringResource(R.string.contract_requested_signer), it, identifier = true) }
    } else SignatureFacts(entry, signatures, hasSavedSignatures)
}

@Composable
private fun ContractSignatureReview(model: WalletModel, entry: ExternalContract, preview: JSONObject,
    modifier: Modifier, back: () -> Unit) {
    val existing = entry.result != null
    val changed = preview.getJSONArray("added").length() != 0
    Page(modifier, footer = {
        if (existing && !changed) Primary(stringResource(R.string.contract_back_detail), !model.busy, back)
        else {
            val action = when {
                model.busy -> R.string.contract_saving
                existing -> R.string.contract_merge_signatures
                else -> R.string.peer_save_signatures
            }
            Primary(stringResource(action), !model.busy) { model.mergeExternalContractSignatures(entry.id) }
        }
    }) {
        PageHeading(stringResource(R.string.contract_review_signatures), entry.title, stringResource(R.string.contract_back_link), !model.busy, back)
        Alert(model.error)
        SignatureFacts(entry, preview, hasSavedSignatures = existing)
    }
}

@Composable
private fun SignatureFacts(entry: ExternalContract, preview: JSONObject, hasSavedSignatures: Boolean) {
    val added = preview.getJSONArray("added").objects()
    ReviewRow(stringResource(R.string.network), entry.chain.label)
    ReviewRow(stringResource(R.string.transaction_id), preview.getJSONObject("result").getString("txId"), identifier = true)
    ReviewRow(stringResource(if (hasSavedSignatures) R.string.contract_verified_after_merge else R.string.contract_verified_signatures),
        stringResource(R.string.contract_signature_count, preview.getInt("verified"), preview.getInt("standard")))
    if (added.isEmpty() && hasSavedSignatures) Text(stringResource(R.string.contract_already_included),
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    added.forEach { signature ->
        ReviewRow(stringResource(R.string.contract_new_signature, signature.getInt("index") + 1),
            signature.getString("address"), identifier = true)
    }
}
