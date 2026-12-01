package org.stem.wallet

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal data class MaximumPaymentRequest(
    val chain: RecipientChain,
    val recipient: String,
    val fee: String,
    val selection: List<String>,
    val selectionMode: CellSelectionMode,
    val assets: List<PaymentAsset>? = null,
    val separateCapacity: Boolean = false,
) {
    val funding get() = FundingChoice(true, selection.takeIf { it.isNotEmpty() },
        if (selection.isEmpty()) CellSelectionMode.EXACT else selectionMode)
}

internal data class MaximumAssetChange(val kind: String, val id: String, val symbol: String, val quantity: String)

internal data class MaximumPaymentQuote(val amount: String, val fee: String, val change: String,
    val tokenChange: List<MaximumAssetChange>, val plainTransfer: String? = null) {
    companion object {
        fun read(plan: Plan): MaximumPaymentQuote = with(plan.review) {
            val batch = optJSONObject("batch")
            val changes = batch?.getJSONArray("token_change")?.objects().orEmpty().map {
                MaximumAssetChange(it.getString("kind"), it.getString("id"), it.getString("symbol"),
                    decimalUnits(it.getString("amount"), it.getInt("decimals")))
            }.sortedWith(compareBy(MaximumAssetChange::kind, MaximumAssetChange::id))
            val breakdown = batch?.optJSONArray("recipients")?.objects()?.singleOrNull()?.let {
                PaymentRecipientCapacity.read(it.getString("capacity"), it.getJSONArray("outputs").objects())
            }
            val plain = breakdown?.plain?.takeIf { it.signum() > 0 && it < breakdown.total }
            MaximumPaymentQuote(getString("amount"), getString("fee"), getString("change"), changes, plain?.toString())
        }
    }
}

internal class MaximumPaymentState {
    var quote by mutableStateOf<MaximumPaymentQuote?>(null)
        private set
    var previousQuote by mutableStateOf<MaximumPaymentQuote?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var attempt by mutableIntStateOf(0)
        private set

    fun show(value: MaximumPaymentQuote) {
        quote = value
        previousQuote = null
        error = null
    }

    fun failed(reason: String) {
        quote = null
        previousQuote = null
        error = reason
    }

    fun updateAfterReview(result: Result<MaximumPaymentQuote>) {
        result.fold({ updated ->
            val previous = quote
            show(updated)
            previousQuote = previous?.takeUnless { it == updated }
        }, { failed(it.message.orEmpty()) })
    }

    val reviewLabel: Int get() = if (previousQuote == null) R.string.review_transaction else R.string.payment_maximum_review_updated

    fun refresh() {
        quote = null
        previousQuote = null
        error = null
        attempt++
    }
}

@Composable
internal fun maximumPaymentRecipient(model: WalletModel, chain: RecipientChain?, address: String, enabled: Boolean): String? {
    if (!enabled || chain == null || address.isBlank() || PaymentRequest.looksLike(address)) return null
    return remember(model, model.profile, chain, address) {
        runCatching { model.normalizeRecipient(chain, address.trim()) }.getOrNull()
    }
}

@Composable
internal fun rememberMaximumPayment(model: WalletModel, request: MaximumPaymentRequest?): MaximumPaymentState {
    val state = remember(model, model.walletLibrary.active, model.account, model.profile, request) { MaximumPaymentState() }
    LaunchedEffect(state, state.attempt) {
        if (request == null) return@LaunchedEffect
        // Fee and quantity fields can change several times while typing.
        delay(180)
        try {
            state.show(model.previewMaximumPayment(request))
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            state.failed(failure.message ?: "")
        }
    }
    return state
}

@Composable
internal fun MaximumPaymentPreview(state: MaximumPaymentState, includesAssets: Boolean, missingInput: Int?, enabled: Boolean) {
    val locale = walletLocale()
    fun ckb(shannons: String) = "${localizedDecimal(capacity(shannons), locale)} CKB"
    val ink = MaterialTheme.colorScheme.onSurfaceVariant
    val quote = state.quote
    val previous = state.previousQuote
    val preview = remember { BringIntoViewRequester() }
    LaunchedEffect(previous, quote) {
        if (previous != null) preview.bringIntoView()
    }
    Column(Modifier.testTag("payment-maximum-preview").bringIntoViewRequester(preview), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        if (quote != null) {
            val label = stringResource(if (includesAssets) R.string.batch_maximum_after_fee else R.string.maximum_after_fee)
            Text(label, style = MaterialTheme.typography.bodySmall, color = ink)
            Text(ckb(quote.amount), Modifier.testTag("payment-maximum-amount"), style = MaterialTheme.typography.headlineSmall)
            if (quote.plainTransfer != null && (previous == null || previous.plainTransfer == quote.plainTransfer)) {
                val transfer = stringResource(R.string.payment_recipient_ckb_transfer)
                Text("$transfer · ${ckb(quote.plainTransfer)}", Modifier.testTag("payment-maximum-plain-transfer"),
                    style = MaterialTheme.typography.bodySmall, color = ink)
            }
            if (previous == null || previous.fee == quote.fee) Text(stringResource(R.string.payment_maximum_fee, ckb(quote.fee)),
                style = MaterialTheme.typography.bodySmall, color = ink)
            if (quote.change != "0" && (previous == null || previous.change == quote.change)) {
                Text(stringResource(R.string.payment_maximum_change, ckb(quote.change)), style = MaterialTheme.typography.bodySmall, color = ink)
            }
            for (asset in quote.tokenChange) {
                if (previous != null && asset !in previous.tokenChange) continue
                val amount = "${localizedDecimal(asset.quantity, locale)} ${asset.symbol}"
                val detail = if (quote.tokenChange.count { it.symbol == asset.symbol } > 1) "$amount · ${shortPaymentAssetHash(asset.id)}"
                    else amount
                Text(stringResource(R.string.payment_maximum_token_change, detail),
                    style = MaterialTheme.typography.bodySmall, color = ink)
            }
            Column(Modifier.testTag("payment-maximum-differences").semantics(mergeDescendants = true) {
                liveRegion = LiveRegionMode.Polite
            }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (previous != null) {
                    val before = previous.tokenChange.associateBy { it.kind to it.id }
                    val after = quote.tokenChange.associateBy { it.kind to it.id }
                    val assets = before + after
                    val symbolCounts = assets.values.groupingBy(MaximumAssetChange::symbol).eachCount()
                    if (previous.amount != quote.amount) MaximumDifference(R.string.max_amount, ckb(previous.amount), ckb(quote.amount))
                    if (previous.plainTransfer != quote.plainTransfer) MaximumDifference(R.string.payment_recipient_ckb_transfer,
                        ckb(previous.plainTransfer ?: "0"), ckb(quote.plainTransfer ?: "0"))
                    if (previous.fee != quote.fee) MaximumDifference(R.string.network_fee, ckb(previous.fee), ckb(quote.fee))
                    if (previous.change != quote.change) MaximumDifference(R.string.payment_maximum_capacity_change_label, ckb(previous.change), ckb(quote.change))
                    for ((key, asset) in assets) {
                        val old = before[key]
                        val current = after[key]
                        if (old == current) continue
                        val symbol = if (symbolCounts.getValue(asset.symbol) > 1) "${asset.symbol} · ${shortPaymentAssetHash(asset.id)}" else asset.symbol
                        fun quantity(entry: MaximumAssetChange?) = "${localizedDecimal(entry?.quantity ?: "0", locale)} ${entry?.symbol ?: asset.symbol}"
                        MaximumDifference(R.string.payment_maximum_token_change_label, quantity(old), quantity(current), symbol)
                    }
                }
            }
        } else {
            val reason = state.error
            val label = when {
                missingInput != null -> missingInput
                reason != null -> R.string.payment_maximum_unavailable
                else -> R.string.calculate
            }
            Text(stringResource(label), style = MaterialTheme.typography.bodyMedium, color = ink)
            if (!reason.isNullOrBlank()) Text(localizedWalletError(reason), style = MaterialTheme.typography.bodySmall, color = ink)
            if (reason != null) WalletTextButton(state::refresh, enabled = enabled, icon = R.drawable.stemkey_ic_arrows_clockwise) {
                Text(stringResource(R.string.payment_maximum_recalculate))
            }
        }
    }
}

@Composable
private fun MaximumDifference(label: Int, previous: String, current: String, symbol: String? = null) {
    val name = if (symbol == null) stringResource(label) else stringResource(label, symbol)
    Text(stringResource(R.string.payment_maximum_difference, name, previous, current),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
}
