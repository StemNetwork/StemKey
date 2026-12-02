package org.stem.wallet

import androidx.compose.material3.AlertDialog
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import java.io.Serializable

internal data class PaymentDraft(
    val recipient: String = "",
    val amount: DecimalInput = DecimalInput(),
    val tokens: DecimalInput = DecimalInput(),
    val fee: DecimalInput = DecimalInput("0.001"),
    val recipients: List<PaymentDraftRecipient>? = null,
    val maximum: Boolean = false,
    val selectedCells: List<String> = emptyList(),
    val cellMode: CellSelectionMode = CellSelectionMode.EXACT,
) {
    fun withRequest(request: PaymentRequest, index: Int = 0, directTokenId: String? = null): PaymentDraft {
        val requestedAmount = DecimalInput(request.amount)
        val token = request.token
        val rows = recipients
        if (rows == null && directTokenId != null) {
            require(token?.matches(PaymentAssetKind.TOKEN, directTokenId) == true)
            return copy(recipient = request.recipient, tokens = requestedAmount, maximum = false)
        }
        if (rows == null && token == null) return copy(recipient = request.recipient, amount = requestedAmount, maximum = false)
        val replacement = PaymentDraftRecipient(request.recipient, if (token == null) requestedAmount else DecimalInput(),
            listOfNotNull(token?.draft()))
        val next = rows?.mapIndexed { position, row -> if (position == index) replacement else row } ?: listOf(replacement)
        require(next.sumOf { it.assets.size } <= MAX_PAYMENT_ASSETS) { "This draft has too many assets for the request" }
        val resetFunding = token != null || rows?.get(index)?.assets?.isNotEmpty() == true
        return copy(
            recipients = next,
            maximum = false,
            selectedCells = if (resetFunding) emptyList() else selectedCells,
            cellMode = if (resetFunding) CellSelectionMode.EXACT else cellMode,
        )
    }

    fun encode() = JSONObject().put("recipient", recipient)
        .put("capacity", JSONObject().putDraftAmount(amount)).put("tokens", JSONObject().putDraftAmount(tokens))
        .put("fee", JSONObject().putDraftAmount(fee)).put("maximum", maximum)
        .put("recipients", recipients?.let { JSONArray(PaymentDraftRecipient.encode(it)) })
        .put("selected_cells", JSONArray(selectedCells)).put("cell_mode", cellMode.name)

    companion object {
        fun read(value: JSONObject) = with(value) {
            val rows = optJSONArray("recipients")?.let { PaymentDraftRecipient.read(it.toString()) }
            require(rows == null || (rows.size in 1..MAX_PAYMENT_RECIPIENTS && rows.sumOf { it.assets.size } <= MAX_PAYMENT_ASSETS))
            val cells = getJSONArray("selected_cells")
            PaymentDraft(getString("recipient"), getJSONObject("capacity").draftAmount(), getJSONObject("tokens").draftAmount(),
                getJSONObject("fee").draftAmount(), rows, getBoolean("maximum"), List(cells.length()) { cells.getString(it) },
                CellSelectionMode.valueOf(getString("cell_mode")))
        }

        val StateSaver = Saver<PaymentDraft, String>(save = { it.encode().toString() }, restore = { read(JSONObject(it)) })
    }
}

internal data class PaymentDraftScope(val network: String, val account: Int, val chain: RecipientChain,
    val asset: String?, val fundingRecipient: String?, val slot: PaymentDraftSlot? = null,
    val assetKind: PaymentAssetKind? = null) : Serializable {
    fun emptyDraft(): PaymentDraft {
        val recipient = fundingRecipient.orEmpty()
        return when (assetKind) {
            PaymentAssetKind.CAPPED, PaymentAssetKind.SPORE, PaymentAssetKind.TOKEN -> PaymentDraft(
                fee = DecimalInput(if (assetKind == PaymentAssetKind.CAPPED) "0.01" else "0.001"),
                recipients = listOf(PaymentDraftRecipient(address = recipient, assets = listOf(PaymentDraftAsset(assetKind, checkNotNull(asset))))))
            PaymentAssetKind.COLLECTIBLE -> PaymentDraft(recipient = recipient, fee = DecimalInput("0.01"))
            else -> PaymentDraft(recipient = recipient)
        }
    }
}

internal enum class PaymentDraftOrigin { RECEIPT, REQUEST, SEND }

internal data class PaymentDraftSlot(val id: String, val origin: PaymentDraftOrigin) : Serializable {
    fun encode() = JSONObject().put("id", id).put("origin", origin.name)

    companion object {
        fun read(value: JSONObject) = PaymentDraftSlot(value.getString("id"), PaymentDraftOrigin.valueOf(value.getString("origin")))
    }
}

internal data class SavedPaymentDraft(val id: String, val form: PaymentDraft) {
    fun encode(scope: PaymentDraftScope) = JSONObject().put("id", id).put("form", form.encode())
        .put("network", scope.network).put("account", scope.account).put("chain", scope.chain.name)
        .put("asset", scope.asset).put("funding_recipient", scope.fundingRecipient).put("slot", scope.slot?.encode())
        .put("asset_kind", scope.assetKind?.name)

    companion object {
        fun read(value: JSONObject) = with(value) {
            val scope = PaymentDraftScope(getString("network"), getInt("account"), RecipientChain.valueOf(getString("chain")),
                optString("asset").ifEmpty { null }, optString("funding_recipient").ifEmpty { null }, optJSONObject("slot")?.let(PaymentDraftSlot::read),
                optString("asset_kind").takeIf(String::isNotEmpty)?.let(PaymentAssetKind::valueOf))
            require(scope.assetKind == null || scope.asset != null &&
                (scope.assetKind == PaymentAssetKind.SPORE || scope.assetKind.native && scope.chain == RecipientChain.STEM ||
                    scope.assetKind == PaymentAssetKind.TOKEN && scope.chain == RecipientChain.CKB))
            scope to SavedPaymentDraft(getString("id"), PaymentDraft.read(getJSONObject("form")))
        }
    }
}

@Composable
internal fun SavedPaymentDrafts(model: WalletModel, modifier: Modifier, open: (PaymentDraftScope) -> Unit, back: () -> Unit) {
    val drafts = model.activePaymentDrafts()
    var remove by remember { mutableStateOf<PaymentDraftScope?>(null) }
    Page(modifier) {
        PageHeading(stringResource(R.string.payment_drafts), model.accounts.selected.displayName(), stringResource(R.string.back_assets), back = back)
        if (model.paymentDraftStorageIssue) Alert(stringResource(R.string.payment_draft_storage_issue))
        if (drafts.isEmpty() && !model.paymentDraftStorageIssue) {
            Text(stringResource(R.string.payment_drafts_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        for ((scope, draft) in drafts) key(draft.id) {
            val title = stringResource(when (scope.slot?.origin) {
                PaymentDraftOrigin.REQUEST -> R.string.payment_draft_from_request
                PaymentDraftOrigin.RECEIPT -> R.string.payment_draft_from_receipt
                PaymentDraftOrigin.SEND, null -> R.string.payment_draft_new_payment
            })
            val summary = paymentDraftSummary(model, scope, draft.form)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).heightIn(min = ControlHeight).testTag("wallet-draft-${draft.id}")
                    .clickable(enabled = !model.busy, role = Role.Button) { open(scope) }.padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    ChainMark(scope.chain, 20.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("${scope.chain.label} · $title", style = MaterialTheme.typography.titleMedium)
                        Text(summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    WalletGlyph(R.drawable.stemkey_ic_caret_right, 16.dp)
                }
                WalletIconButton(onClick = { remove = scope }, modifier = Modifier.testTag("wallet-remove-draft-${draft.id}"), enabled = !model.busy) {
                    WalletGlyph(R.drawable.stemkey_ic_trash, 18.dp,
                        description = stringResource(R.string.payment_draft_discard_named, "${scope.chain.label} · $title · $summary"))
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
    remove?.let { target ->
        ConfirmDiscardPaymentDraft(dismiss = { remove = null }) {
            if (model.savePaymentDraft(target, null)) remove = null
        }
    }
}

@Composable
private fun paymentDraftSummary(model: WalletModel, scope: PaymentDraftScope, form: PaymentDraft): String {
    val recipients = form.recipients
    if (recipients != null && recipients.size > 1) return stringResource(R.string.payment_draft_recipient_count, recipients.size)
    val row = recipients?.singleOrNull()
    val address = (row?.address ?: form.recipient).trim().takeIf { it.isNotEmpty() }?.let {
        if (it.length <= 24) it else "${it.take(12)}…${it.takeLast(8)}"
    }
    val locale = walletLocale()
    val token = model.tokens.firstOrNull { it.id == scope.asset }
    val ckbToken = model.ckbPaymentTokens.firstOrNull { scope.assetKind == PaymentAssetKind.TOKEN && it.id == scope.asset }
    val amount = when {
        form.maximum -> stringResource(R.string.max)
        ckbToken != null -> row?.assets?.firstOrNull { it.id == ckbToken.id }?.amount?.token(ckbToken.decimals)?.canonical
            ?.let { "${localizedDecimal(it, locale)} ${ckbToken.symbol}" }
        token != null && row == null -> form.tokens.token(token.decimals).canonical?.let { "${localizedDecimal(it, locale)} ${token.symbol}" }
        else -> (row?.amount ?: form.amount).capacity().canonical?.let { "${localizedDecimal(it, locale)} CKB" }
    }
    val assetLabel = when (scope.assetKind) {
        PaymentAssetKind.CAPPED -> stringResource(R.string.capped_asset_kind)
        PaymentAssetKind.COLLECTIBLE -> stringResource(R.string.activity_asset_collectible)
        PaymentAssetKind.SPORE -> model.spores.firstOrNull { it.id == scope.asset }?.label ?: stringResource(R.string.payment_asset_spore)
        PaymentAssetKind.TOKEN -> ckbToken?.symbol
        else -> null
    }
    val scopedAsset = scope.asset?.takeIf { assetLabel != null &&
        (scope.assetKind == PaymentAssetKind.COLLECTIBLE || row?.assets?.any { it.kind == scope.assetKind && it.id == scope.asset } == true)
    }?.let { "$assetLabel · ${shortPaymentAssetHash(it)}" }
    return listOfNotNull(scopedAsset, amount, address).takeIf { it.isNotEmpty() }?.joinToString(" · ")
        ?: stringResource(R.string.payment_draft_incomplete)
}

@Composable
internal fun PaymentDraftActions(hasDraft: Boolean, storageIssue: Boolean, enabled: Boolean, discard: () -> Unit) {
    if (storageIssue) Alert(stringResource(R.string.payment_draft_storage_issue))
    if (!hasDraft) return
    var confirm by remember { mutableStateOf(false) }
    val label = stringResource(R.string.discard_payment_draft)
    WalletTextButton(onClick = { confirm = true }, enabled = enabled, modifier = Modifier.testTag("payment-discard-draft")) {
        Text(label)
    }
    if (confirm) ConfirmDiscardPaymentDraft(dismiss = { confirm = false }) {
        confirm = false
        discard()
    }
}

@Composable
private fun ConfirmDiscardPaymentDraft(dismiss: () -> Unit, discard: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.discard_payment_draft)) }, text = { Text(stringResource(R.string.discard_payment_draft_message)) },
        confirmButton = {
            WalletTextButton(onClick = discard, modifier = Modifier.testTag("payment-confirm-discard")) {
                Text(stringResource(R.string.discard_payment_draft_confirm))
            }
        }, dismissButton = {
            WalletTextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) }
        })
}
