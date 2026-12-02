package org.stem.wallet

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.Collator

private data class PaymentAmountLimit(val row: Int, val asset: Int, val amount: String)
private data class BatchFieldIssue(val row: Int, val field: PaymentFieldFocus, val label: String, val message: String)

@Composable
internal fun BatchSend(model: WalletModel, chain: RecipientChain, recipients: List<PaymentDraftRecipient>,
    change: (List<PaymentDraftRecipient>) -> Unit, fee: DecimalInput, changeFee: (DecimalInput) -> Unit,
    selection: List<String>, selectionMode: CellSelectionMode, select: (CellSelectionMode, List<String>) -> Unit,
    modifier: Modifier, back: () -> Unit, vault: SharedSpace? = null, maximum: Boolean = false,
    chooseMaximum: (Boolean) -> Unit = {}, paymentDraftId: String? = null, draftActions: @Composable () -> Unit = {},
    applyRequest: ((Int, PaymentRequest) -> Unit)? = null, fromReceipt: Boolean = false) {
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val submittedAddresses = remember(chain) { mutableStateMapOf<Int, String>() }
    val linkInputs = remember(chain) { mutableStateMapOf<Int, PaymentLinkInput>() }
    var assetRow by rememberSaveable { mutableIntStateOf(-1) }
    var scanRow by rememberSaveable { mutableIntStateOf(-1) }
    var savedRow by rememberSaveable { mutableIntStateOf(-1) }
    var selectingCells by rememberSaveable { mutableStateOf(false) }
    var optionsOpen by rememberSaveable { mutableStateOf(selection.isNotEmpty()) }
    var incoming by remember(model.profile, model.account, chain, recipients) { mutableStateOf<Pair<Int, PaymentRequest>?>(null) }
    var checkingRequest by remember(model.profile, model.account, chain, recipients) { mutableStateOf<Pair<Int, String>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val mapped = remember(model.tokens, model.spores, model.ckbPaymentTokens, chain) {
        val standalone = if (chain == RecipientChain.CKB) model.ckbPaymentTokens.map { it.paymentOption() } else emptyList()
        (model.tokens.map { it.paymentOption(chain) } + standalone + model.spores.map { it.paymentOption(chain) })
            .associateBy { it.kind to it.id }
    }
    val nativeKinds = recipients.flatMap { row -> row.assets.map { it.kind } }.filter { it.native }.toSet()
    val reserved = model.balanceReservations(chain)
    var attempt by remember(model.profile, model.account, chain, nativeKinds) { mutableIntStateOf(0) }
    var nativeOptions by remember(model.profile, model.account, chain, nativeKinds, reserved, attempt) {
        mutableStateOf<List<PaymentAssetOption>?>(null)
    }
    LaunchedEffect(model, model.profile, model.account, chain, nativeKinds, reserved, attempt) {
        if (nativeKinds.isNotEmpty()) {
            snapshotFlow { model.stemHead }.conflate().collect {
                nativeOptions = try {
                    model.paymentAssets(chain, nativeOnly = nativeKinds)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    emptyList()
                }
            }
        }
    }
    val catalog = mapped + nativeOptions.orEmpty().associateBy { it.kind to it.id }
    val sporeIds = recipients.flatMap(PaymentDraftRecipient::assets).filter { it.kind == PaymentAssetKind.SPORE }
        .map(PaymentDraftAsset::id).distinct()
    val sporeAvailability = sporeIds.associateWith { id ->
        key(chain, id) {
            if ((PaymentAssetKind.SPORE to id) in mapped) {
                rememberAssetSendAvailability(model, chain, PaymentAsset(PaymentAssetKind.SPORE, id), held = true)
            } else AssetSendAvailability(amount = "0")
        }
    }
    val singleSpore = recipients.singleOrNull()?.assets?.singleOrNull()?.takeIf { it.kind == PaymentAssetKind.SPORE }
    val blockedSpore = recipients.indices.firstNotNullOfOrNull { row ->
        val index = recipients[row].assets.indexOfFirst { it.kind == PaymentAssetKind.SPORE && sporeAvailability[it.id]?.blocked == true }
        if (index < 0) null else row to index
    }
    val missingNativeAssets = nativeOptions != null && recipients.any { row ->
        row.assets.any { it.kind.native && (it.kind to it.id) !in catalog }
    }
    val missingToken = recipients.any { row ->
        row.assets.any { it.kind == PaymentAssetKind.TOKEN && (it.kind to it.id) !in catalog }
    }
    val fundingAssets = recipients.map { row -> PaymentRecipient(assets = row.assets.map { PaymentAsset(it.kind, it.id) }) }
    val assetCount = recipients.sumOf { it.assets.size }
    val hasQuantities = recipients.any { row -> row.assets.any { it.kind.quantity } }
    val funding = rememberFundingCells(model, chain, selectingCells || hasQuantities, fundingAssets, followTip = hasQuantities)
    val usesMaximum = maximum && recipients.size == 1
    val requiresCapacity = recipients.map { it.assets.isEmpty() || it.separateCapacity }
    val capacities = recipients.mapIndexed { index, row -> row.amount.capacity(allowZero = !requiresCapacity[index]) }
    val quantities = recipients.map { row -> row.assets.map { asset ->
        catalog[asset.kind to asset.id]?.decimals?.let { asset.amount.token(it) }
    } }
    val fundedUnits = funding.snapshot?.paymentAssetUnits(selection, selectionMode)
    val unavailableSelection = hasQuantities && funding.snapshot != null && fundedUnits == null
    val limits = paymentQuantityLimits(recipients, quantities, catalog, fundedUnits, automaticSelection = selection.isEmpty())
    val assetRows = recipients.map { row -> row.assets.map { it.kind to it.id } }
    val amountFields = remember(assetRows) { assetRows.map { row -> row.map { PaymentFieldFocus() } } }
    val addressFields = remember(recipients.size) { recipients.map { PaymentFieldFocus() } }
    val capacityFields = remember(recipients.size) { recipients.map { PaymentFieldFocus() } }
    val feeField = remember(chain, model.account) { PaymentFieldFocus() }
    var lastAmountEdit by remember(assetRows) { mutableStateOf<Pair<Int, Int>?>(null) }
    val exceeded = limits.flatMapIndexed { row, amounts ->
        amounts.mapIndexedNotNull { asset, amount ->
            amount?.takeIf { quantities[row][asset]?.exceeds(it) == true }?.let { PaymentAmountLimit(row, asset, it) }
        }
    }
    val firstLimit = exceeded.firstOrNull { (it.row to it.asset) == lastAmountEdit } ?: exceeded.firstOrNull()
    val autoUnits = funding.snapshot?.takeIf { selection.isNotEmpty() && firstLimit != null }
        ?.paymentAssetUnits(emptyList(), CellSelectionMode.EXACT)
    val selectionRestrictsAmount = if (firstLimit != null && autoUnits != null) {
        val auto = paymentQuantityLimits(recipients, quantities, catalog, autoUnits, automaticSelection = true)[firstLimit.row][firstLimit.asset]
        auto != null && quantities[firstLimit.row][firstLimit.asset]?.exceeds(auto) == false
    } else false
    val feeValue = fee.capacity()
    val addresses = recipients.map(PaymentDraftRecipient::address)
    val canonicalAddresses = remember(model, model.profile, chain, addresses, vault) {
        addresses.map { address ->
            when {
                vault != null -> address.takeIf { it == vault.address }
                else -> normalizedPaymentAddress(model, chain, address)
            }
        }
    }
    val otherChains = remember(model, model.profile, chain, addresses, canonicalAddresses, vault) {
        addresses.mapIndexed { index, address ->
            if (vault == null && canonicalAddresses[index] == null) matchingOtherPaymentChain(model, chain, address)
            else null
        }
    }
    val showMissingAmounts = !fromReceipt || recipients.any { row ->
        row.amount.text.isNotBlank() || row.assets.any { it.amount.text.isNotBlank() }
    }
    val firstFieldIssue = if (linkInputs.isEmpty()) recipients.indices.firstNotNullOfOrNull { index ->
        val row = recipients[index]
        val capacity = capacities[index]
        when {
            vault == null && canonicalAddresses[index] == null ->
                BatchFieldIssue(index, addressFields[index], stringResource(R.string.recipient),
                    paymentAddressError(chain, row.address, otherChains[index]))
            !usesMaximum && (capacity.problem != null || showMissingAmounts && capacity.canonical == null && requiresCapacity[index]) ->
                BatchFieldIssue(index, capacityFields[index], stringResource(R.string.amount_in_ckb),
                    capacity.errorMessage() ?: stringResource(R.string.payment_amount_required))
            else -> row.assets.indices.firstNotNullOfOrNull { item ->
                val asset = row.assets[item]
                val option = catalog[asset.kind to asset.id]
                val quantity = quantities[index][item]
                if (!asset.kind.quantity || option == null || quantity == null || quantity.canonical != null ||
                    !showMissingAmounts && quantity.problem == null) null
                else BatchFieldIssue(index, amountFields[index][item], option.label,
                    quantity.errorMessage(option.decimals ?: 8) ?: stringResource(R.string.payment_amount_required))
            }
        }
    } else null
    val ready = linkInputs.isEmpty() && recipients.indices.all { index ->
        val row = recipients[index]
        val capacity = capacities[index]
        canonicalAddresses[index] != null &&
            (usesMaximum || capacity.problem == null && (capacity.canonical != null || !requiresCapacity[index])) &&
            (vault == null || row.address == vault.address && row.assets.isNotEmpty()) &&
            row.assets.indices.all { item ->
                val asset = row.assets[item]
                (asset.kind to asset.id) in catalog &&
                    (asset.kind != PaymentAssetKind.SPORE || sporeAvailability[asset.id]?.blocked != true) &&
                    (!asset.kind.quantity || quantities[index][item]?.let { it.canonical != null && !it.exceeds(limits[index][item]) } == true)
            }
    }
    val preparedRecipients = recipients.mapIndexed { index, row ->
        val amount = if (usesMaximum) "" else capacities[index].canonical.orEmpty()
        PaymentRecipient(canonicalAddresses[index] ?: row.address, amount, row.assets.mapIndexed { assetIndex, asset ->
            PaymentAsset(asset.kind, asset.id, quantities[index][assetIndex]?.canonical.orEmpty())
        }, separateCapacity = row.separateCapacity)
    }
    val maximumRecipient = maximumPaymentRecipient(model, chain, recipients.firstOrNull()?.address.orEmpty(), usesMaximum)
    val maximumRequest = if (usesMaximum && maximumRecipient != null && ready && feeValue.canonical != null && !unavailableSelection) {
        val row = preparedRecipients.single()
        MaximumPaymentRequest(chain, maximumRecipient, feeValue.canonical, selection, selectionMode, row.assets, row.separateCapacity)
    } else null
    val maximumState = rememberMaximumPayment(model, maximumRequest)
    val maxQuote = maximumState.quote

    fun edit(index: Int, row: PaymentDraftRecipient) {
        checkingRequest = null
        change(recipients.mapIndexed { position, value -> if (index == position) row else value })
        error = null
        model.dismissError()
    }

    fun updateAddress(index: Int, value: String) {
        if (checkingRequest?.first == index) checkingRequest = null
        linkInputs.remove(index)
        edit(index, recipients[index].copy(address = value))
    }

    fun typeAddress(index: Int, value: String) {
        if (checkingRequest?.first == index) checkingRequest = null
        if (PaymentRequest.looksLike(value)) {
            linkInputs[index] = PaymentLinkInput(value.take(PaymentRequest.MAX_INPUT + 1))
            error = null
            model.dismissError()
        } else updateAddress(index, value)
    }

    fun accept(index: Int, value: String?) {
        if (value.isNullOrBlank()) {
            error = "Copy an address or request first"
            return
        }
        if (PaymentRequest.looksLike(value)) {
            val link = value.take(PaymentRequest.MAX_INPUT + 1)
            linkInputs[index] = PaymentLinkInput(link)
            focus.clearFocus()
            error = null
            model.dismissError()
            checkingRequest = index to link
        } else {
            val address = runCatching { model.normalizeRecipient(chain, value) }.getOrElse { value.trim() }
            updateAddress(index, address)
            submittedAddresses[index] = address
        }
    }
    LaunchedEffect(checkingRequest, recipients, model.profile, model.account) {
        val pending = checkingRequest ?: return@LaunchedEffect
        val (index, link) = pending
        try {
            val request = model.readPaymentLink(link, chain)
            if (checkingRequest != pending) return@LaunchedEffect
            require(request.token == null || assetCount - recipients[index].assets.size < MAX_PAYMENT_ASSETS) {
                "This draft has too many assets for the request"
            }
            incoming = index to request
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (checkingRequest != pending) return@LaunchedEffect
            linkInputs[index] = PaymentLinkInput(link, failure.message ?: "Invalid payment request link")
        }
        checkingRequest = null
    }

    fun chooseCells() {
        focus.clearFocus()
        selectingCells = true
    }

    Page(modifier, footer = {
        Column(Modifier.fillMaxWidth()) {
            val limitLabel = firstLimit?.let {
                val item = recipients[it.row].assets[it.asset]
                val asset = catalog.getValue(item.kind to item.id)
                val amount = localizedDecimal(it.amount, walletLocale())
                if (recipients.size > 1) stringResource(R.string.payment_numbered_limit, it.row + 1, amount, asset.label)
                else stringResource(R.string.payment_quantity_limit, amount, asset.label)
            }
            if (blockedSpore != null) {
                val (row, index) = blockedSpore
                val item = recipients[row].assets[index]
                val label = catalog[item.kind to item.id]?.label ?: stringResource(R.string.spore_asset_short_id, shortAssetId(item.id))
                val reveal = stringResource(R.string.spore_show_unavailable)
                WalletTextButton(onClick = {
                    focus.clearFocus()
                    scope.launch { amountFields[row][index].location.bringIntoView() }
                }, enabled = !model.busy, icon = R.drawable.stemkey_ic_warning,
                    modifier = Modifier.fillMaxWidth().testTag("batch-find-unavailable-spore").semantics {
                        onClick(label = reveal, action = null)
                    }) {
                    Text(stringResource(R.string.spore_unavailable_on, label, chain.label), Modifier.weight(1f),
                        color = MaterialTheme.colorScheme.error)
                    WalletGlyph(R.drawable.stemkey_ic_caret_right, 16.dp)
                }
            } else if (firstFieldIssue != null) {
                val label = if (recipients.size > 1) stringResource(R.string.numbered_recipient, firstFieldIssue.row + 1)
                    else firstFieldIssue.label
                val message = stringResource(R.string.payment_named_issue, label, firstFieldIssue.message)
                PaymentCorrection(message, firstFieldIssue.field, !model.busy)
            } else if (unavailableSelection || selectionRestrictsAmount) {
                val warning = if (unavailableSelection) stringResource(R.string.payment_selected_cells_unavailable) else limitLabel
                if (warning != null) Text(warning, Modifier.padding(horizontal = 10.dp),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                WalletTextButton(onClick = ::chooseCells, enabled = !model.busy, icon = R.drawable.stemkey_ic_cube,
                    modifier = Modifier.testTag("batch-fix-funding")) {
                    Text(stringResource(R.string.payment_edit_cell_selection))
                }
            } else if (firstLimit != null && limitLabel != null) {
                val editAmount = stringResource(R.string.edit_amount)
                WalletTextButton(onClick = amountFields[firstLimit.row][firstLimit.asset]::request,
                    enabled = !model.busy, modifier = Modifier.fillMaxWidth().testTag("batch-fix-amount").semantics {
                    onClick(label = editAmount, action = null)
                }) {
                    Text(limitLabel, Modifier.weight(1f).padding(end = 8.dp), color = MaterialTheme.colorScheme.error)
                    Text(editAmount)
                }
            } else if (ready && feeValue.canonical == null) {
                PaymentCorrection(feeCorrectionMessage(feeValue), feeField, !model.busy) { optionsOpen = true }
            }
            Primary(stringResource(if (model.busy) R.string.preparing else maximumState.reviewLabel),
                ready && !unavailableSelection && (!usesMaximum || maxQuote != null) && feeValue.canonical != null && !model.busy) {
                focus.clearFocus()
                error = null
                if (maximumRequest != null && maxQuote != null) {
                    model.reviewMaximumPayment(maximumRequest, maxQuote, paymentDraftId, maximumState::updateAfterReview)
                } else {
                    val choice = selection.takeIf { it.isNotEmpty() }?.let { FundingChoice(false, it, selectionMode) }
                    model.reviewBatch(chain, preparedRecipients, checkNotNull(feeValue.canonical), choice, paymentDraftId)
                }
            }
        }
    }) {
        val title = when {
            vault != null -> stringResource(R.string.space_fund_with_assets)
            singleSpore != null -> stringResource(R.string.spore_send_on, chain.label)
            else -> stringResource(R.string.batch_send_chain, chain.label)
        }
        val subtitle = vault?.name ?: if (singleSpore != null) stringResource(R.string.spore_same_chain, chain.label) else null
        PageHeading(title, subtitle,
            stringResource(if (vault == null) R.string.back_link else R.string.back_space), !model.busy, back)
        if (fromReceipt) {
            val guidance = if (assetCount > 0) R.string.payment_reused_assets_prefilled else R.string.payment_reused_recipients_prefilled
            Text(stringResource(guidance), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        Alert(error ?: model.error)
        if (missingNativeAssets || missingToken) {
            Alert(stringResource(R.string.payment_selected_asset_unavailable))
        }
        if (missingNativeAssets) {
            WalletTextButton(onClick = { attempt++ }, enabled = !model.busy, icon = R.drawable.stemkey_ic_arrows_clockwise) {
                Text(stringResource(R.string.payment_asset_refresh))
            }
        }
        recipients.forEachIndexed { index, row ->
            if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(Modifier.fillMaxWidth().testTag("batch-recipient-${index + 1}"),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val assetHeading: @Composable (Int, PaymentDraftAsset) -> Unit = { assetIndex, asset ->
                    val option = catalog[asset.kind to asset.id]
                    val label = asset.label(option)
                    BatchAssetHeading(asset, option, label, index, assetIndex,
                        sporeAvailability[asset.id], amountFields[index][assetIndex].location, !model.busy) {
                        val remaining = row.assets.filterIndexed { position, _ -> position != assetIndex }
                        edit(index, row.copy(assets = remaining, separateCapacity = row.separateCapacity && remaining.isNotEmpty()))
                    }
                }
                if (vault == null && recipients.size > 1) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.numbered_recipient, index + 1), Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.titleMedium)
                    val remove = stringResource(R.string.payment_recipient_remove_numbered, index + 1)
                    WalletTextButton(onClick = {
                        focus.clearFocus()
                        checkingRequest = null
                        submittedAddresses.clear()
                        val remainingLinks = linkInputs.entries.filter { it.key != index }
                            .associate { (key, value) -> (if (key > index) key - 1 else key) to value }
                        linkInputs.clear()
                        linkInputs.putAll(remainingLinks)
                        change(recipients.filterIndexed { position, _ -> index != position })
                        model.dismissError()
                    }, modifier = Modifier.testTag("batch-remove-recipient-${index + 1}")
                        .semantics { contentDescription = remove }, enabled = !model.busy) {
                        Text(stringResource(R.string.remove), Modifier.clearAndSetSemantics {})
                    }
                }
                if (singleSpore != null) assetHeading(0, singleSpore)
                if (vault != null) ReviewRow("Vault address", vault.address, identifier = true)
                else {
                    val link = linkInputs[index]
                    val displayedAddress = link?.value ?: row.address
                    var addressFocused by remember { mutableStateOf(false) }
                    val invalid = canonicalAddresses[index] == null
                    val otherChain = otherChains[index]
                    val addressError = when {
                        link != null -> link.problem?.let { localizedWalletError(it) }
                        invalid && (otherChain != null || addressFields[index].requested ||
                            row.address.isNotBlank() && submittedAddresses[index] == row.address) ->
                            paymentAddressError(chain, row.address, otherChain)
                        else -> null
                    }
                    Field(stringResource(if (chain == RecipientChain.CKB) R.string.ckb_recipient else R.string.stem_recipient), displayedAddress,
                        { typeAddress(index, it) }, lines = 2, identifier = true,
                        modifier = addressFields[index].modifier().onFocusChanged {
                            if (addressFocused && !it.isFocused) submittedAddresses[index] = row.address
                            addressFocused = it.isFocused
                        }, isError = addressError != null, supportingText = addressError)
                    if (link != null) KeepPaymentDraft {
                        focus.clearFocus()
                        if (checkingRequest?.first == index) checkingRequest = null
                        linkInputs.remove(index)
                        model.dismissError()
                    }
                    else canonicalAddresses[index]?.let { RecipientIdentityHint(model, chain, it, manageContact = true) }
                    RecipientActions(!model.busy, paste = { accept(index, it) }, scan = {
                        focus.clearFocus()
                        scanRow = index
                    }, saved = {
                        focus.clearFocus()
                        savedRow = index
                    })
                    if (PaymentRequest.looksLike(displayedAddress) && link?.problem == null) WalletTextButton(enabled = checkingRequest == null, onClick = {
                        focus.clearFocus()
                        accept(index, displayedAddress)
                    }) {
                        Text(stringResource(if (checkingRequest?.first == index) R.string.checking_payment_request else R.string.review_request))
                    }
                }
                if (row.assets.isNotEmpty() && vault == null) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("batch-separate-ckb-${index + 1}")
                        .toggleable(row.separateCapacity, enabled = !model.busy, role = Role.Checkbox) {
                            focus.clearFocus()
                            edit(index, row.copy(separateCapacity = it))
                        }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Checkbox(row.separateCapacity, onCheckedChange = null, enabled = !model.busy)
                        Text(stringResource(R.string.payment_separate_ckb), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (!usesMaximum) {
                    DecimalField(stringResource(R.string.amount_in_ckb), row.amount, capacities[index],
                        { edit(index, row.copy(amount = it)) }, modifier = capacityFields[index].modifier(),
                        amountError = if (capacityFields[index].requested && capacities[index].canonical == null && requiresCapacity[index])
                            capacities[index].errorMessage() ?: stringResource(R.string.payment_amount_required) else null)
                    if (row.assets.isNotEmpty()) {
                        val hint = when {
                            row.separateCapacity -> R.string.payment_separate_ckb_hint
                            row.assets.singleOrNull()?.kind == PaymentAssetKind.SPORE -> R.string.spore_payment_capacity_hint
                            else -> R.string.payment_asset_amount_hint
                        }
                        Text(stringResource(hint), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                } else MaximumPaymentPreview(maximumState, includesAssets = row.assets.isNotEmpty(), missingInput = when {
                    maximumRecipient == null -> R.string.payment_maximum_recipient
                    feeValue.canonical == null -> R.string.payment_maximum_fee_required
                    unavailableSelection -> R.string.payment_selected_cells_unavailable
                    !ready -> R.string.payment_maximum_assets
                    else -> null
                }, enabled = !model.busy)
                if (recipients.size == 1 && vault == null) WalletTextButton(onClick = {
                    focus.clearFocus()
                    chooseMaximum(!maximum)
                    model.dismissError()
                }, enabled = !model.busy) { Text(stringResource(if (usesMaximum) R.string.enter_amount else R.string.max)) }

                row.assets.forEachIndexed { assetIndex, asset ->
                    val option = catalog[asset.kind to asset.id]
                    val label = option?.label ?: asset.id
                    if (singleSpore == null) assetHeading(assetIndex, asset)
                    if (asset.kind.quantity) {
                        fun changeAmount(value: DecimalInput) {
                            lastAmountEdit = index to assetIndex
                            edit(index, row.copy(assets = row.assets.mapIndexed { position, item ->
                                if (position == assetIndex) item.copy(amount = value) else item
                            }))
                        }
                        val limit = limits[index][assetIndex]
                        val entered = quantities[index][assetIndex] ?: DecimalValue()
                        val exceeds = entered.exceeds(limit)
                        DecimalField(stringResource(R.string.amount_named, label), asset.amount, entered, ::changeAmount,
                            decimals = option?.decimals ?: 8,
                            modifier = amountFields[index][assetIndex].modifier(),
                            amountError = when {
                                exceeds -> stringResource(R.string.payment_asset_amount_exceeds_limit)
                                option != null && amountFields[index][assetIndex].requested && entered.canonical == null ->
                                    stringResource(R.string.payment_amount_required)
                                else -> null
                            })
                        if (option != null && !unavailableSelection) {
                            PaymentAvailableAmount(limit, option.label, !model.busy, remaining = recipients.size > 1,
                                refresh = if (funding.error != null && limit == null) funding::refresh else null) {
                                changeAmount(DecimalInput(it))
                            }
                        }
                    }
                }
                if (model.hasPaymentAssets(chain) && assetCount < MAX_PAYMENT_ASSETS) WalletTextButton(onClick = {
                    focus.clearFocus()
                    assetRow = index
                }, modifier = Modifier.testTag("batch-add-asset-${index + 1}"), enabled = !model.busy, icon = R.drawable.stemkey_ic_plus) {
                    Text(stringResource(R.string.add_asset))
                }
            }
        }
        if (vault == null && recipients.size < MAX_PAYMENT_RECIPIENTS) Secondary(stringResource(R.string.add_recipient), enabled = !model.busy,
            icon = R.drawable.stemkey_ic_plus) {
            focus.clearFocus()
            checkingRequest = null
            chooseMaximum(false)
            model.dismissError()
            change(recipients + PaymentDraftRecipient())
        }
        val selectionLabel = fundingSelectionLabel(selection.size, selectionMode)
        DetailsDisclosure(stringResource(R.string.quick_send_options), selectionLabel.takeIf { selection.isNotEmpty() },
            expanded = optionsOpen, onExpandedChange = { optionsOpen = it }) {
            WalletTextButton(onClick = ::chooseCells, enabled = !model.busy, icon = R.drawable.stemkey_ic_cube) { Text(selectionLabel) }
            NetworkFee(fee, feeValue, changeFee, !model.busy, feeField)
        }
        if (unavailableSelection) Alert(stringResource(R.string.payment_selected_cells_unavailable))
        draftActions()
    }

    if (assetRow in recipients.indices) {
        val row = recipients[assetRow]
        val omitted = row.assets.map { it.kind to it.id }.toSet() +
            recipients.flatMap(PaymentDraftRecipient::assets).filterNot { it.kind.quantity }.map { it.kind to it.id }
        val recipient = if (recipients.size > 1) stringResource(R.string.numbered_recipient, assetRow + 1) else null
        PaymentAssetPicker(model, chain, omitted, recipient, pick = { option ->
            edit(assetRow, row.copy(assets = row.assets + PaymentDraftAsset(option.kind, option.id)))
            assetRow = -1
        }) { assetRow = -1 }
    }
    if (scanRow in recipients.indices) ScanQrSheet(onDismiss = { scanRow = -1 }, onRead = { value ->
        accept(scanRow, value)
        scanRow = -1
    })
    if (savedRow in recipients.indices) RecipientPicker(model, chain, recipients[savedRow].address, choose = { value ->
        updateAddress(savedRow, value)
    }) { savedRow = -1 }
    if (selectingCells) FundingCellPicker(chain, funding, selectionMode, selection, apply = { mode, cells ->
        select(mode, cells)
        selectingCells = false
        model.dismissError()
    }) { selectingCells = false }
    incoming?.takeIf { it.first in recipients.indices && applyRequest != null }?.let { (index, request) ->
        val row = recipients[index]
        fun closeRequest() {
            linkInputs.remove(index)
            incoming = null
        }
        ReviewPaymentRequest(model, Result.success(request), onDismiss = ::closeRequest, onUse = {
            applyRequest?.invoke(index, it)
            error = null
            model.dismissError()
            closeRequest()
        }, recipientNumber = (index + 1).takeIf { recipients.size > 1 },
            replacement = PaymentRequestReplacement(
                recipient = row.address.takeUnless(PaymentRequest::looksLike).orEmpty(),
                amount = row.amount,
                maximum = usesMaximum,
                removedAssets = row.assets.filterNot { request.token?.matches(it.kind, it.id) == true }
                    .map { it.label(catalog[it.kind to it.id]) },
                resetCells = (row.assets.isNotEmpty() || request.token != null) && selection.isNotEmpty(),
                tokenAmount = row.assets.firstOrNull { request.token?.matches(it.kind, it.id) == true }?.amount,
            ))
    }
}

@Composable
private fun PaymentDraftAsset.label(option: PaymentAssetOption?): String = option?.label ?: if (kind == PaymentAssetKind.SPORE) {
    stringResource(R.string.spore_asset_short_id, shortAssetId(id))
} else id

@Composable
private fun BatchAssetHeading(asset: PaymentDraftAsset, option: PaymentAssetOption?, label: String, recipientIndex: Int,
    assetIndex: Int, availability: AssetSendAvailability?, location: BringIntoViewRequester, enabled: Boolean, remove: () -> Unit) {
    val isSpore = asset.kind == PaymentAssetKind.SPORE
    Column(if (isSpore) Modifier.bringIntoViewRequester(location).testTag("batch-spore-${asset.id}") else Modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.titleMedium)
                option?.let { PaymentAssetIdentity(it.typeHash) }
            }
            val description = stringResource(R.string.payment_asset_remove_named, label)
            WalletTextButton(onClick = remove, modifier = Modifier.testTag("batch-remove-asset-${recipientIndex + 1}-${assetIndex + 1}"),
                enabled = enabled) {
                Text(stringResource(R.string.remove), Modifier.semantics { contentDescription = description })
            }
        }
        if (isSpore && availability != null) AssetSendAvailabilityLine(availability, enabled = enabled)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PaymentAssetPicker(model: WalletModel, chain: RecipientChain, omitted: Set<Pair<PaymentAssetKind, String>>,
    recipient: String? = null, pick: (PaymentAssetOption) -> Unit, dismiss: () -> Unit) {
    val reservations = model.balanceReservations(chain)
    var attempt by remember(model, chain) { mutableIntStateOf(0) }
    var assets by remember(model, model.profile, model.account, chain, reservations, attempt) {
        mutableStateOf<List<PaymentAssetOption>?>(null)
    }
    var failed by remember(model, model.profile, model.account, chain, reservations, attempt) { mutableStateOf(false) }
    var search by rememberSaveable(chain) { mutableStateOf("") }
    var inspected by remember(chain, model.profile, model.account) { mutableStateOf<PaymentAssetOption?>(null) }
    LaunchedEffect(model, model.profile, model.account, chain, reservations, attempt) {
        try {
            assets = model.paymentAssets(chain)
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            failed = true
        }
    }
    val locale = walletLocale()
    val choices = remember(assets, omitted, search, locale) {
        val names = Collator.getInstance(locale)
        assets.orEmpty().filter { (it.kind to it.id) !in omitted && it.matches(search) }
            .sortedWith(compareBy(names, PaymentAssetOption::label).thenBy(PaymentAssetOption::typeHash))
    }
    ModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        val focus = LocalFocusManager.current
        val subtitle = listOfNotNull(chain.label, recipient).joinToString(" · ")
        Column(Modifier.fillMaxWidth().testTag("wallet-payment-asset-picker").padding(start = 24.dp, end = 24.dp, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val details = inspected
            if (details != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Heading(details.label, subtitle, compact = true) }
                    WalletTextButton(onClick = { inspected = null }) { Text(stringResource(R.string.review_back_to_assets)) }
                }
                ReviewRow(stringResource(R.string.review_named_type_hash, details.label), details.typeHash, identifier = true)
                return@Column
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Heading(stringResource(R.string.add_asset), subtitle, compact = true) }
                WalletTextButton(onClick = dismiss, icon = R.drawable.stemkey_ic_x) { Text(stringResource(R.string.wallet_close_picker)) }
            }
            if (assets != null) Field(stringResource(R.string.find_payment_asset), search, { search = it },
                autoCorrect = false, onSearch = { focus.clearFocus() }, leadingIcon = R.drawable.stemkey_ic_magnifying_glass,
                clearSearch = { search = "" })
            when {
                failed -> {
                    Alert(stringResource(R.string.payment_asset_error))
                    Secondary(stringResource(R.string.payment_asset_refresh), icon = R.drawable.stemkey_ic_arrows_clockwise) { attempt++ }
                }
                assets == null -> Text(stringResource(R.string.payment_asset_loading))
                choices.isEmpty() -> {
                    Text(stringResource(if (search.isBlank()) R.string.payment_asset_empty else R.string.payment_asset_no_match),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                else -> {
                    val list = rememberLazyListState()
                    LaunchedEffect(search.trim()) { list.scrollToItem(0) }
                    val balanceStyle = MaterialTheme.typography.titleMedium
                    val unitStyle = MaterialTheme.typography.bodySmall
                    val balances = remember(choices, locale, balanceStyle) {
                        choices.associateWith { option ->
                            option.available?.let { WalletAmount(localizedDecimal(it, locale), option.label, balanceStyle) }
                        }
                    }
                    val columns = rememberAmountColumns(balances.values.filterNotNull(), unitStyle)
                    LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 400.dp), state = list) {
                        if (balances.values.any { it != null }) item(key = "balance-heading") {
                            Box(Modifier.fillMaxWidth().padding(bottom = 6.dp), contentAlignment = Alignment.CenterEnd) {
                                Text(stringResource(R.string.payment_asset_balance_heading), color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        items(choices, key = { it.kind.name + it.id }) { option ->
                            Column(Modifier.fillMaxWidth().testTag("payment-asset-${option.id}")
                                .clickable(role = Role.Button) { focus.clearFocus(); pick(option) }.padding(top = 10.dp)) {
                                val balance = balances[option]
                                if (balance != null) {
                                    WalletAmountRow(option.label, balance, columns, labelStyle = balanceStyle, unitStyle = unitStyle,
                                        labelIsPrimary = true, spokenAmount = stringResource(R.string.payment_asset_available, balance.number, balance.unit))
                                } else {
                                    Text(option.label, style = balanceStyle)
                                    Text(stringResource(option.kind.uniqueLabel), color = MaterialTheme.colorScheme.onSurfaceVariant, style = unitStyle)
                                }
                                val openHash = stringResource(R.string.payment_asset_type_hash, option.typeHash)
                                Box(Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp)
                                    .testTag("payment-asset-hash-${option.id}")
                                    .clickable(role = Role.Button, onClickLabel = openHash) { focus.clearFocus(); inspected = option }
                                    .padding(top = 5.dp)) {
                                    Text(shortPaymentAssetHash(option.typeHash), color = MaterialTheme.colorScheme.primary,
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                                }
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PaymentAssetIdentity(hash: String, chain: RecipientChain? = null) {
    val full = stringResource(R.string.payment_asset_type_hash, hash)
    val label = chain?.label
    val visible = if (label == null) stringResource(R.string.payment_asset_type_hash, shortPaymentAssetHash(hash))
        else "$label · ${shortAssetId(hash)}"
    Text(visible,
        Modifier.semantics { contentDescription = if (label == null) full else "$label · $full" },
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
}

internal fun shortPaymentAssetHash(hash: String) = if (hash.length > 24) "${hash.take(12)}…${hash.takeLast(8)}" else hash

@Composable
internal fun PaymentAvailableAmount(amount: String?, label: String, enabled: Boolean, refresh: (() -> Unit)? = null,
    remaining: Boolean = false, use: (String) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(if (amount != null) stringResource(if (remaining) R.string.payment_asset_remaining else R.string.payment_asset_available,
            localizedDecimal(amount, walletLocale()), label)
            else stringResource(if (refresh != null) R.string.balance_unavailable else R.string.balance_checking),
            Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        if (amount != null && amount != "0") WalletTextButton(onClick = { use(amount) }, enabled = enabled) {
            Text(stringResource(if (remaining) R.string.payment_asset_use_remaining else R.string.payment_asset_use_available))
        }
        if (refresh != null) WalletTextButton(onClick = refresh, enabled = enabled, icon = R.drawable.stemkey_ic_arrows_clockwise) {
            Text(stringResource(R.string.payment_asset_refresh))
        }
    }
}

@Composable
internal fun BatchPaymentSummary(batch: JSONObject, accounting: PaymentAccounting?, tag: String, showCarriedCapacity: Boolean,
    contactActions: @Composable (String) -> Unit = {},
    identity: @Composable (String) -> String?) {
    val colors = MaterialTheme.colorScheme
    val recipients = batch.getJSONArray("recipients").objects()
    val amounts = recipients.map { row ->
        paymentRecipientAmounts(row.getString("capacity"), row.getJSONArray("outputs").objects(), accounting?.assets.orEmpty())
    }
    val columns = rememberAmountColumns(amounts.flatMap { it.values(showCarriedCapacity) }, MaterialTheme.typography.bodySmall)
    recipients.forEachIndexed { index, row ->
        val address = row.getString("recipient")
        val outputs = row.getJSONArray("outputs").objects()
        val onlySpore = outputs.singleOrNull()?.optString("kind") == "spore"
        val label = if (recipients.size == 1) stringResource(R.string.recipient) else stringResource(R.string.numbered_recipient, index + 1)
        if (index > 0) HorizontalDivider(color = colors.outlineVariant)
        PaymentRecipientSummary(address, label, identity(address), amounts[index], columns,
            address in accounting?.returnsToSigner.orEmpty(), "$tag-recipient-address-${index + 1}",
            Modifier.testTag("$tag-recipient-${index + 1}"), showCarriedCapacity = showCarriedCapacity && !onlySpore,
            showContentRules = showCarriedCapacity, addressActions = { contactActions(address) }) {
            for (spore in outputs.filter { it.optString("kind") == "spore" }) {
                val capacity = localizedDecimal(capacity(spore.getString("capacity")), walletLocale())
                val resource = if (onlySpore) R.string.spore_capacity_transferred else R.string.spore_named_capacity_transferred
                val detail = if (onlySpore) stringResource(resource, capacity)
                    else stringResource(resource, spore.getString("label"), capacity)
                Text(detail, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

internal fun JSONObject.singleBatchSpore(): JSONObject? = getJSONArray("recipients").objects().singleOrNull()
    ?.getJSONArray("outputs")?.objects()?.filter { it.paymentAssetKey() != null }?.singleOrNull()
    ?.takeIf { it.optString("kind") == "spore" }

@Composable
internal fun batchSporeTransferTitle(spore: JSONObject, chain: RecipientChain): String =
    stringResource(R.string.spore_transfer_title, spore.getString("label"), chain.label)

@Composable
internal fun BatchAssetIdentifiers(batch: JSONObject, catalog: Map<Pair<PaymentAssetKind, String>, PaymentAssetOption> = emptyMap()) {
    AssetIdentifiers(batch.getJSONArray("recipients").objects().flatMap { it.getJSONArray("outputs").objects() }, catalog)
}

@Composable
internal fun AssetIdentifiers(outputs: List<JSONObject>, catalog: Map<Pair<PaymentAssetKind, String>, PaymentAssetOption> = emptyMap()) {
    val assets = outputs.filter { it.has("id") }
        .distinctBy { it.getString("kind") to it.getString("id") }
    for (asset in assets) {
        val option = asset.paymentAssetKey()?.let(catalog::get) ?: asset.nativePaymentOption()
        val typeHash = option?.typeHash ?: asset.optString("type_hash").takeIf(String::isNotBlank)
        if (typeHash != null) {
            val label = option?.label ?: asset.optString("symbol", asset.optString("label"))
            ReviewRow(stringResource(R.string.review_named_type_hash, label), typeHash, identifier = true)
        }
        val id = asset.getString("id")
        if (typeHash != id) {
            val originalLabel = if (asset.getString("kind") == "token")
                stringResource(R.string.review_original_type_hash, asset.getString("symbol"))
                else stringResource(R.string.review_spore_id, asset.getString("label"))
            ReviewRow(originalLabel, id, identifier = true)
        }
        asset.optJSONObject("spore")?.let { SporeContentFacts(SporeIdentity.read(it)) }
    }
}
