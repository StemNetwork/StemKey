package org.stem.wallet

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlinx.coroutines.CancellationException

@Composable
internal fun QuickSend(model: WalletModel, modifier: Modifier,
    advanced: (RecipientChain?, PaymentDraftScope?, PaymentDraft?) -> Unit, back: () -> Unit) {
    val focus = LocalFocusManager.current
    val slot = rememberSaveable { UUID.randomUUID().toString() }
    var form by rememberSaveable(stateSaver = PaymentDraft.StateSaver) { mutableStateOf(PaymentDraft()) }
    var explicitChain by rememberSaveable { mutableStateOf<RecipientChain?>(null) }
    var checking by remember { mutableStateOf(false) }
    var scanner by remember { mutableStateOf(false) }
    var savedChain by rememberSaveable { mutableStateOf<RecipientChain?>(null) }
    var recipients by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var request by remember { mutableStateOf<PaymentRequest?>(null) }
    val input = form.recipient
    val isLink = PaymentRequest.looksLike(input)
    val candidates = remember(model, model.profile, input) {
        RecipientChain.entries.mapNotNull { chain -> normalizedPaymentAddress(model, chain, input)?.let { chain to it } }.toMap()
    }
    val chain = candidates.keys.singleOrNull() ?: explicitChain?.takeIf(candidates::containsKey)
    val recipient = chain?.let(candidates::get)
    val draftScope = chain?.let { model.paymentDraftScope(it, slot = PaymentDraftSlot(slot, PaymentDraftOrigin.SEND)) }
    val amount = form.amount.capacity()
    val fee = draftScope?.emptyDraft()?.fee?.capacity()?.canonical
    val validForm = if (recipient != null && fee != null) form.copy(recipient = recipient, fee = DecimalInput(fee)) else null
    val sourceAvailable = chain != null && model.paymentBalance(chain) != null
    val maximumRequest = if (form.maximum && sourceAvailable && chain != null && recipient != null && fee != null)
        MaximumPaymentRequest(chain, recipient, fee, emptyList(), CellSelectionMode.EXACT) else null
    val maximumState = rememberMaximumPayment(model, maximumRequest)
    val quote = maximumState.quote
    val ready = if (isLink) !checking else sourceAvailable && validForm != null &&
        (if (form.maximum) quote != null else amount.canonical != null)
    val invalidMessage = stringResource(R.string.quick_send_invalid_recipient)
    val emptyClipboard = stringResource(R.string.quick_send_empty_clipboard)

    fun updateRecipient(value: String) {
        explicitChain = null
        checking = false
        request = null
        error = null
        form = form.copy(recipient = value.take(PaymentRequest.MAX_INPUT + 1))
        model.dismissError()
    }

    fun persistDraft(scope: PaymentDraftScope, draft: PaymentDraft): Boolean {
        if (!model.savePaymentDraft(scope, draft)) return false
        savedChain?.takeIf { it != scope.chain }?.let { previous ->
            model.savePaymentDraft(model.paymentDraftScope(previous, slot = PaymentDraftSlot(slot, PaymentDraftOrigin.SEND)), null)
        }
        savedChain = scope.chain
        return true
    }

    LaunchedEffect(checking, input) {
        if (!checking || !isLink) return@LaunchedEffect
        try {
            request = model.readPaymentLink(input)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: invalidMessage
        } finally { checking = false }
    }
    LaunchedEffect(draftScope, validForm, model.busy) {
        if (draftScope != null && validForm != null && !model.busy) persistDraft(draftScope, validForm)
    }
    Page(modifier.testTag("wallet-quick-send"), footer = {
        Primary(stringResource(when {
            checking -> R.string.checking_payment_request
            model.busy -> R.string.preparing
            isLink -> R.string.review_request
            else -> maximumState.reviewLabel
        }), ready && !model.busy) {
            focus.clearFocus()
            if (isLink) {
                error = null
                checking = true
            } else if (draftScope != null && validForm != null && fee != null &&
                persistDraft(draftScope, validForm)) {
                val id = model.paymentDraft(draftScope)?.id
                if (maximumRequest != null && quote != null) model.reviewMaximumPayment(maximumRequest, quote, id, maximumState::updateAfterReview)
                else model.review(draftScope.chain.payment, validForm.recipient, checkNotNull(amount.canonical), fee, paymentDraftId = id)
            }
        }
    }) {
        PageHeading(stringResource(R.string.send), backLabel = stringResource(R.string.back_assets), enabled = !model.busy, back = back)
        var wasFocused by remember { mutableStateOf(false) }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Field(stringResource(R.string.recipient), input, ::updateRecipient, lines = 2, identifier = true, enabled = !model.busy,
                modifier = Modifier.onFocusChanged {
                    if (wasFocused && !it.isFocused && input.isNotBlank() && !isLink && candidates.isEmpty()) error = invalidMessage
                    wasFocused = it.isFocused
                })
            RecipientActions(!model.busy, { pasted -> if (pasted.isNullOrBlank()) error = emptyClipboard else updateRecipient(pasted) },
                scan = { focus.clearFocus(); scanner = true }, saved = { focus.clearFocus(); recipients = true })
            if (chain != null && recipient != null) RecipientIdentityHint(model, chain, recipient, manageContact = true)
            if (candidates.size > 1) FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (candidate in candidates.keys) WalletFilterChip(chain == candidate, { explicitChain = candidate },
                    label = { Text(candidate.label) })
            }
        }
        if (!isLink) {
            if (chain != null) PaymentSource(model, chain)
            if (form.maximum) {
                val missing = when {
                    chain == null || recipient == null -> R.string.payment_maximum_recipient
                    !sourceAvailable -> model.unavailablePaymentBalance(chain)
                    fee == null -> R.string.payment_maximum_fee_required
                    else -> null
                }
                MaximumPaymentPreview(maximumState, includesAssets = false,
                    missingInput = missing, enabled = !model.busy)
            } else DecimalField(stringResource(R.string.amount_in_ckb), form.amount, amount, { form = form.copy(amount = it) })
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (chain != null || form.maximum) WalletTextButton(onClick = {
                    focus.clearFocus()
                    form = form.copy(maximum = !form.maximum)
                }, enabled = !model.busy, modifier = Modifier.testTag("capacity-maximum")) {
                    Text(stringResource(if (form.maximum) R.string.enter_amount else R.string.max))
                }
                WalletTextButton(onClick = { focus.clearFocus(); advanced(chain, draftScope, validForm) },
                    enabled = !model.busy, modifier = Modifier.testTag("wallet-send-options")) {
                    Text(stringResource(R.string.quick_send_options), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Alert(error ?: model.error)
    }
    if (recipients) RecipientPicker(model, null, input, ::updateRecipient) { recipients = false }
    if (scanner) ScanQrSheet(onDismiss = { scanner = false }, onRead = { scanner = false; updateRecipient(it) })
    request?.let { reviewed ->
        ReviewPaymentRequest(model, Result.success(reviewed), onDismiss = { request = null }, onUse = { selected ->
            request = null
            if (selected.token == null) {
                updateRecipient(selected.recipient)
                explicitChain = selected.chain
                form = form.copy(amount = DecimalInput(selected.amount), maximum = false)
            } else {
                val requestScope = model.paymentDraftScope(selected.chain,
                    slot = PaymentDraftSlot(slot, PaymentDraftOrigin.REQUEST))
                advanced(selected.chain, requestScope, selected.newDraft())
            }
        }, replacement = PaymentRequestReplacement("", form.amount, form.maximum, resetCells = false))
    }
}

private fun WalletModel.paymentBalance(chain: RecipientChain) = when (chain) {
    RecipientChain.CKB -> ckbBalance
    RecipientChain.STEM -> stemBalance
}

private fun WalletModel.paymentBalanceStatus(chain: RecipientChain) =
    if (chain == RecipientChain.CKB) ckbStatus else stemStatus

private fun WalletModel.unavailablePaymentBalance(chain: RecipientChain) = when (paymentBalanceStatus(chain)) {
    null, NODE_CATCHING_UP -> R.string.balance_checking
    else -> R.string.balance_overview_unavailable
}

@Composable
internal fun PaymentSource(model: WalletModel, chain: RecipientChain) {
    val balance = model.paymentBalance(chain)
    val status = model.paymentBalanceStatus(chain)
    val locale = walletLocale()
    val formatter = remember(locale) { capacityNumberFormat(locale) }
    val amount = balance?.let { formatter.format(it.shannons.toBigDecimal().movePointLeft(8)) }
    val detail = when {
        amount != null && status != null -> stringResource(R.string.transfer_last_balance, "$amount CKB")
        amount != null -> stringResource(R.string.payment_asset_available, amount, "CKB")
        else -> stringResource(model.unavailablePaymentBalance(chain))
    }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().testTag("wallet-payment-source").semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(stringResource(R.string.pay_from_network_balance, chain.label), style = MaterialTheme.typography.labelLarge)
        Text(stringResource(R.string.payment_source_detail, model.accounts.selected.displayName(), detail),
            Modifier.testTag("wallet-payment-source-balance"), color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall)
    }
}
