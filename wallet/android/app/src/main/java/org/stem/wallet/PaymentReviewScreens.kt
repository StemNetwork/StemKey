package org.stem.wallet

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import java.math.BigInteger
import org.json.JSONObject

@Composable
internal fun PaymentToolbar(backLabel: String, network: String, enabled: Boolean, back: () -> Unit,
    networkSettings: (() -> Unit)?, networkStatus: Int?) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { UpLink(backLabel, enabled, back) }
        if (network.isNotBlank()) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                val style = MaterialTheme.typography.labelMedium
                if (networkSettings == null) Text(network, textAlign = TextAlign.End, style = style)
                else {
                    val settings = stringResource(R.string.network_settings)
                    val status = networkStatus?.let { stringResource(it) }
                    WalletTextButton(onClick = networkSettings, enabled = enabled, contentPadding = PaddingValues(start = 8.dp),
                        modifier = Modifier.semantics {
                            contentDescription = "$settings, $network"
                            if (status != null) stateDescription = status
                        }) {
                        Text(network, textAlign = TextAlign.End, style = style)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReviewSigningAccount(model: WalletModel, signer: ReviewedSigner) {
    val account = model.accounts.entries.firstOrNull { it.index == signer.accountIndex }
    val name = account?.displayName() ?: stringResource(R.string.account_number, (signer.accountIndex + 1).toString())
    val wallet = model.walletLibrary.current?.displayName().orEmpty()
    val network = "${signer.networkName} · ${signer.chain.label}"
    val title = stringResource(R.string.review_signing_account)
    var expanded by remember(signer) { mutableStateOf(false) }
    PreferenceRow(stringResource(R.string.review_from_account), "$name · ${signer.chain.label}", !model.busy,
        "review-signing-account", R.drawable.stemkey_ic_user_circle) { expanded = true }
    if (expanded) ModalBottomSheet(onDismissRequest = { expanded = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().testTag("review-signer-details").padding(start = 24.dp, end = 24.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(title, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                    Heading(name, listOf(wallet, network).filter(String::isNotBlank).joinToString(" · "), compact = true)
                }
                WalletTextButton(onClick = { expanded = false }, icon = R.drawable.stemkey_ic_x) { Text(stringResource(R.string.wallet_close_picker)) }
            }
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ReviewRow(stringResource(R.string.wallet_address), signer.address, identifier = true)
                DetailsDisclosure(stringResource(R.string.review_network_details)) {
                    ReviewRow(stringResource(R.string.review_network_genesis), signer.genesis, identifier = true)
                }
            }
        }
    }
}

@Composable
internal fun PaymentReviewOverview(model: WalletModel, plan: Plan, payment: PaymentAccounting) {
    val locale = walletLocale()
    fun ckb(units: String) = "${localizedDecimal(capacity(units), locale)} CKB"
    val colors = MaterialTheme.colorScheme
    PaymentDebitSummary(payment, modifier = Modifier.testTag("review-net-debit"))
    HorizontalDivider(color = colors.outlineVariant)
    val batch = plan.review.optJSONObject("batch")
    if (batch == null) {
        val token = plan.review.optJSONObject("token")?.let { JSONObject(it.toString()).put("kind", "token") }
        val amounts = paymentRecipientAmounts(plan.review.getString("amount"), listOfNotNull(token), payment.assets)
        val columns = rememberAmountColumns(amounts.values(showCarriedCapacity = true), MaterialTheme.typography.bodySmall)
        PaymentRecipientSummary(plan.recipient, stringResource(R.string.recipient), recipientIdentity(model, plan.signer.chain, plan.recipient),
            amounts, columns, plan.recipient in payment.returnsToSigner, "review-recipient-address-1", Modifier.testTag("review-recipient-1"),
            showContentRules = true)
    } else {
        if (batch.getJSONArray("recipients").length() > 1) {
            val output = WalletAmount(localizedDecimal(capacity(plan.review.getString("amount")), locale), "CKB",
                MaterialTheme.typography.titleMedium)
            WalletAmountRow(stringResource(R.string.review_output_capacity), output,
                rememberAmountColumns(listOf(output), MaterialTheme.typography.bodySmall))
        }
        PaymentOutputIncludesSigningAccount(payment)
        BatchPaymentSummary(batch, payment, "review", showCarriedCapacity = true) { address ->
            recipientIdentity(model, plan.signer.chain, address)
        }
    }
    HorizontalDivider(color = colors.outlineVariant)
    val funding = checkNotNull(payment.funding)
    funding.details?.mode?.let { ReviewRow(stringResource(R.string.funding_selection_method), stringResource(it.label)) }
    DetailsDisclosure(stringResource(R.string.transaction_details)) {
        ReviewRow(stringResource(R.string.change_returned), ckb(funding.change))
        PaymentFundingSection(funding, expanded = true)
        if (batch != null) {
            PaymentBatchChange(batch)
            BatchAssetIdentifiers(batch, payment.assets)
        } else {
            PaymentTokenDetails(plan.review.optJSONObject("token")?.let(TokenTransfer::read), payment)
        }
    }
}

@Composable
internal fun PaymentOutputIncludesSigningAccount(payment: PaymentAccounting?) {
    if (payment?.returnsToSigner?.isNotEmpty() == true) {
        Text(stringResource(R.string.review_output_includes_signer), color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun PaymentBatchChange(batch: JSONObject) {
    val locale = walletLocale()
    val changes = batch.getJSONArray("token_change").objects().mapNotNull { paymentAssetLabel(it, locale) }
    if (changes.isNotEmpty()) ReviewRow(stringResource(R.string.token_change), changes.joinToString("\n"))
}

@Composable
internal fun PaymentTokenDetails(token: TokenTransfer?, payment: PaymentAccounting) {
    val locale = walletLocale()
    token?.let {
        val change = localizedDecimal(decimalUnits(it.change, it.decimals), locale)
        ReviewRow(stringResource(R.string.token_change), "$change ${it.symbol}")
    }
    for (asset in payment.assets.values) {
        ReviewRow(stringResource(R.string.review_named_type_hash, asset.label), asset.typeHash, identifier = true)
        if (asset.id != asset.typeHash) {
            ReviewRow(stringResource(R.string.review_original_type_hash, asset.label), asset.id, identifier = true)
        }
    }
}

@Composable
internal fun PaymentFundingSection(funding: PaymentFunding, expanded: Boolean = false) {
    val count = funding.inputOutpoints.size
    val summary = pluralStringResource(R.plurals.funding_used_count, count, count)
    val details = funding.details
    val locale = walletLocale()
    fun ckb(units: BigInteger) = "${localizedDecimal(capacity(units.toString()), locale)} CKB"
    val facts: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit = {
        if (details != null) {
            val method = stringResource(details.mode?.label ?: R.string.funding_automatic)
            ReviewRow(stringResource(R.string.funding_selection_method), method)
            if (details.maximum) Text(stringResource(R.string.funding_maximum_used),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            ReviewRow(stringResource(R.string.funding_input_capacity), ckb(details.totalCapacity))
        }
        funding.inputOutpoints.forEachIndexed { index, point ->
            val input = details?.inputs?.get(index)
            val label = if (input == null) stringResource(R.string.input_outpoint) else {
                val kind = stringResource(if (input.typed) R.string.funding_asset_cell else R.string.funding_capacity_cell)
                "$kind · ${ckb(input.capacity)}"
            }
            ReviewRow(label, point, identifier = true, copySubject = stringResource(R.string.funding_input_numbered, index + 1))
        }
        val excluded = details?.excluded.orEmpty()
        if (excluded.isNotEmpty()) {
            val excludedCount = pluralStringResource(R.plurals.funding_excluded_count, excluded.size, excluded.size)
            DetailsDisclosure(stringResource(R.string.funding_exclusions), excludedCount) {
                excluded.forEachIndexed { position, point ->
                    val hash = point.take(66)
                    val index = point.takeLast(8).chunked(2).asReversed().joinToString("").toLong(16)
                    ReviewRow(stringResource(R.string.funding_excluded_outpoint), "$hash:$index", identifier = true,
                        copySubject = stringResource(R.string.funding_excluded_numbered, position + 1))
                }
            }
        }
    }
    if (expanded) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(summary, style = MaterialTheme.typography.titleSmall)
            facts()
        }
    } else DetailsDisclosure(stringResource(R.string.funding_cells), summary, content = facts)
}

@Composable
internal fun PaymentDebitSummary(payment: PaymentAccounting, modifier: Modifier = Modifier, reviewedOnly: Boolean = false) {
    val locale = walletLocale()
    val typography = MaterialTheme.typography
    val relatedFee = "${localizedDecimal(capacity(payment.fee.toString()), locale)} CKB"
    val total = WalletAmount("−${localizedDecimal(capacity(payment.capacityDebit.toString()), locale)}", "CKB", typography.headlineMedium)
    val assets = payment.assetDebits.map { debit ->
        val asset = debit.asset
        val number = localizedDecimal(decimalUnits(debit.units.toString(), debit.decimals), locale)
        paymentAssetAmount(asset.kind, asset.label, "−$number", asset.typeHash, typography.titleMedium, asset.id)
    }
    val columns = rememberAmountColumns(listOf(total) + assets.map { it.amount }, typography.bodySmall)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val label = stringResource(if (reviewedOnly) R.string.receipt_reviewed_debit else R.string.review_account_debit)
        WalletAmountRow(label, total, columns, labelStyle = typography.labelLarge)
        for (asset in assets) {
            PaymentAssetSummary(asset, columns, Modifier.testTag("review-asset-debit-${asset.id}"), labelStyle = typography.titleMedium)
        }
        Text(stringResource(R.string.review_includes_fee, relatedFee), color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = typography.bodySmall)
    }
}

internal data class PaymentAssetAmount(val kind: PaymentAssetKind, val label: String, val amount: WalletAmount,
    val typeHash: String?, val id: String)

internal data class PaymentRecipientAmounts(
    val plain: WalletAmount?,
    val carried: WalletAmount?,
    val totalOnly: WalletAmount?,
    val assets: List<PaymentAssetAmount>,
) {
    fun visibleCarried(showCarriedCapacity: Boolean) = carried?.takeIf { showCarriedCapacity || plain != null }

    fun values(showCarriedCapacity: Boolean) = listOfNotNull(plain, visibleCarried(showCarriedCapacity), totalOnly) + assets.map { it.amount }
}

private fun paymentAssetAmount(kind: PaymentAssetKind, label: String, number: String, hash: String?, style: TextStyle, id: String) =
    PaymentAssetAmount(kind, label, WalletAmount(number, if (kind.quantity) label else "", style), hash, id)

@Composable
internal fun paymentRecipientAmounts(outputCapacity: String, outputs: List<JSONObject>,
    catalog: Map<Pair<PaymentAssetKind, String>, PaymentAssetOption>): PaymentRecipientAmounts {
    val locale = walletLocale()
    val numbers = MaterialTheme.typography.titleMedium
    fun ckb(units: BigInteger) = WalletAmount(localizedDecimal(capacity(units.toString()), locale), "CKB", numbers)
    val breakdown = PaymentRecipientCapacity.read(outputCapacity, outputs)
    val assets = outputs.mapNotNull { output ->
        val key = output.paymentAssetKey() ?: return@mapNotNull null
        val (kind, id) = key
        val asset = catalog[key] ?: output.nativePaymentOption()
        val label = asset?.label ?: output.getString(if (kind.quantity) "symbol" else "label")
        val number = if (kind.quantity) decimalUnits(output.getString("amount"), output.getInt("decimals")) else "1"
        paymentAssetAmount(kind, label, localizedDecimal(number, locale), asset?.typeHash, numbers, id)
    }
    return PaymentRecipientAmounts(
        plain = breakdown.plain?.takeIf { it.signum() > 0 }?.let(::ckb),
        carried = breakdown.carried?.takeIf { it.signum() > 0 }?.let(::ckb),
        totalOnly = breakdown.total.takeIf { breakdown.plain == null }?.let(::ckb),
        assets = assets,
    )
}

@Composable
internal fun PaymentRecipientSummary(address: String, label: String, identity: String?, amounts: PaymentRecipientAmounts,
    columns: AmountColumns, returnsToSigner: Boolean, addressTag: String, modifier: Modifier = Modifier,
    showCarriedCapacity: Boolean = true, showContentRules: Boolean = false,
    addressActions: @Composable () -> Unit = {}, assetFacts: @Composable () -> Unit = {}) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (identity != null) {
            Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
        }
        Text(identity ?: label, style = MaterialTheme.typography.titleMedium)
        if (returnsToSigner) Text(stringResource(R.string.review_return_to_signer),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        amounts.plain?.let {
            WalletAmountRow(stringResource(if (amounts.carried == null) R.string.amount else R.string.payment_recipient_ckb_transfer),
                it, columns, Modifier.testTag("recipient-plain-capacity"))
        }
        amounts.visibleCarried(showCarriedCapacity)?.let {
            WalletAmountRow(stringResource(R.string.carried_capacity), it, columns, Modifier.testTag("recipient-carried-capacity"))
        }
        amounts.totalOnly?.let {
            WalletAmountRow(stringResource(R.string.review_output_capacity), it, columns)
        }
        for (asset in amounts.assets) {
            PaymentAssetSummary(asset, columns, showContentRules = showContentRules)
        }
        assetFacts()
        PaymentRecipientAddress(address, label, addressTag, addressActions)
    }
}

@Composable
private fun PaymentAssetSummary(asset: PaymentAssetAmount, columns: AmountColumns, modifier: Modifier = Modifier,
    labelStyle: TextStyle = MaterialTheme.typography.bodyMedium, showContentRules: Boolean = false) {
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    val style = MaterialTheme.typography.bodySmall
    val category = if (asset.kind.quantity) null else stringResource(asset.kind.uniqueLabel)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        WalletAmountRow(asset.label, asset.amount, columns, labelStyle = labelStyle, labelIsPrimary = true,
            spokenAmount = "${asset.amount.number} ${category ?: asset.amount.unit}")
        if (category != null || asset.typeHash != null) {
            val metadata = buildAnnotatedString {
                if (category != null) append(category)
                asset.typeHash?.let { hash ->
                    if (category != null) append(" · ")
                    withStyle(style.toSpanStyle().copy(fontFamily = FontFamily.Monospace)) { append(shortPaymentAssetHash(hash)) }
                }
            }
            Text(metadata, color = secondary, style = style)
        }
        if (showContentRules && asset.kind == PaymentAssetKind.COLLECTIBLE) {
            Text(stringResource(R.string.payment_collectible_content_control), color = secondary, style = style)
        }
    }
}

@Composable
internal fun PaymentRecipientAddress(address: String, label: String, tag: String, addressActions: @Composable () -> Unit = {}) {
    var addressOpen by remember(address) { mutableStateOf(false) }
    val showAddress = stringResource(R.string.review_recipient_address)
    WalletTextButton(onClick = { addressOpen = true }, contentPadding = PaddingValues(0.dp),
        modifier = Modifier.testTag(tag).semantics { contentDescription = showAddress }) {
        Text(if (address.length > 28) "${address.take(13)}…${address.takeLast(9)}" else address,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
        WalletGlyph(R.drawable.stemkey_ic_caret_right, 16.dp, Modifier.padding(start = 4.dp))
    }
    if (addressOpen) RecipientAddressSheet(address, label, { addressOpen = false }, addressActions)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RecipientAddressSheet(address: String, label: String, close: () -> Unit, addressActions: @Composable () -> Unit) {
    ModalBottomSheet(onDismissRequest = close,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().testTag("recipient-address-sheet").verticalScroll(rememberScrollState())
            .padding(start = 24.dp, end = 24.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Heading(label, compact = true) }
                WalletTextButton(onClick = close, icon = R.drawable.stemkey_ic_x) { Text(stringResource(R.string.wallet_close_picker)) }
            }
            ReviewRow(stringResource(R.string.review_recipient_address), address, identifier = true)
            addressActions()
        }
    }
}
