package org.stem.wallet

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import java.util.Locale

internal data class CappedToken(val id: String, val name: String, val symbol: String, val decimals: Int, val uri: String,
    val cap: String, val issued: String, val burned: String, val circulating: String, val balance: String, val controlled: Boolean,
    val controllerTypeHash: String?, val seed: AssetSeed?) {
    val mintAllowance: String get() = (cap.toBigInteger() - issued.toBigInteger()).toString()

    fun format(units: String, locale: Locale = Locale.ROOT) =
        "${localizedDecimal(decimalUnits(units, decimals), locale)} $symbol"

    companion object {
        fun read(row: JSONObject) = with(row) {
            CappedToken(getString("id"), getString("name"), getString("symbol"), getInt("decimals"), getString("uri"),
                getString("cap"), getString("issued"), getString("burned"), getString("circulating"),
                optString("balance", "0"), optBoolean("controlled"), parseActivityId(optString("controller_type_hash")),
                AssetSeed.read(optJSONObject("issuance_seed")))
        }
    }
}

internal enum class CappedOperation(val wire: String, val action: Action, @get:StringRes val heading: Int, @get:StringRes val review: Int) {
    CREATE("create", Action.STEM_TOKEN_CREATE, R.string.capped_create, R.string.capped_review_creation),
    MINT("mint", Action.STEM_TOKEN_MINT, R.string.capped_mint_title, R.string.capped_review_mint),
    BURN("burn", Action.STEM_TOKEN_BURN, R.string.capped_burn_title, R.string.capped_review_burn),
    SEND("send", Action.STEM_TOKEN_SEND, R.string.capped_send_title, R.string.capped_review_send),
}

internal data class CappedForm(val operation: CappedOperation, val units: String, val fee: String,
    val id: String? = null, val recipient: String = "", val definition: JSONObject? = null)

@Composable
internal fun CappedTokensScreen(model: WalletModel, modifier: Modifier, initialId: String?, flowRevision: Int,
    browse: AssetBrowseCache, inPane: Boolean, fullScreenTask: (Boolean) -> Unit, send: (String) -> Unit,
    openSupplyReceipt: (String) -> Unit, back: () -> Unit) {
    val focus = LocalFocusManager.current
    val available = model.profile?.has("capped_token") == true && model.account != null
    var retry by remember { mutableIntStateOf(0) }
    val listScroll = rememberScrollState()
    var query by rememberSaveable { mutableStateOf("") }
    var id by rememberSaveable(initialId) { mutableStateOf(initialId) }
    var managing by rememberSaveable(id) { mutableStateOf(false) }
    var operation by key(flowRevision) { rememberSaveable { mutableStateOf<CappedOperation?>(null) } }
    var receiving by key(flowRevision) { rememberSaveable { mutableStateOf(false) } }
    var activity by key(flowRevision) { rememberSaveable { mutableStateOf(false) } }
    val activityBrowser = model.assetActivityBrowser
    val activityScroll = key(activityBrowser) { rememberLazyListState() }
    val cache = browse.capped
    val inventory = rememberAssetInventory(model, available && !browse.refreshing, retry, cache, model::cappedTokens)
    val chosen = inventory.rows.firstOrNull { it.id == id }
    val pins = model.pinnedAssets(ShowcaseKind.CAPPED_TOKEN)
    val pinned = id in pins
    val locale = walletLocale()
    val manageScroll = key(id) { rememberScrollState() }
    val detailScroll = key(id) { rememberScrollState() }
    fun edit(next: CappedOperation?) {
        operation = next
        fullScreenTask(next != null || managing)
    }
    fun leave() {
        model.dismissError()
        when {
            activity && activityBrowser.detail != null -> activityBrowser.detail = null
            activity -> {
                activity = false
                model.resetAssetActivity()
                fullScreenTask(false)
            }
            receiving -> { receiving = false; fullScreenTask(false) }
            operation != null -> edit(null)
            managing -> { managing = false; fullScreenTask(false) }
            initialId != null -> back()
            id != null -> id = null
            else -> back()
        }
    }
    BackHandler { if (!model.busy) leave() }

    val draft = operation
    val controllerPending = chosen?.let { asset ->
        model.activeReceipts().firstOrNull {
            it.action.changesCappedSupply && it.reservesInputs && it.paysAsset(PaymentAssetKind.CAPPED, asset.id)
        }
    }
    LaunchedEffect(managing, chosen?.controlled) {
        if (managing && chosen?.controlled == false) {
            managing = false
            edit(null)
        }
    }
    when {
        (initialId != null || managing) && chosen == null -> AssetLookupPage(modifier,
            pending = available && !inventory.loaded && !inventory.failed, failed = inventory.failed, retry = { retry++ }, back = ::leave)
        activity && chosen != null -> key(chosen.id) {
            val scope = ActivityAsset.capped(chosen)
            val detail = activityBrowser.detail
            if (detail == null) WalletActivity(model, activityBrowser, modifier, activityScroll, scope, back = ::leave) {
                activityBrowser.detail = ActivitySelection(it, scope, activityBrowser.allAccounts)
            } else WalletIndexedActivityDetail(model, detail, modifier, back = ::leave)
        }
        receiving && chosen != null -> {
            val address = checkNotNull(model.account).getString("stem")
            ReceiveAddress(RecipientChain.STEM, address, model.profile, model.accounts.selected.displayName(), modifier,
                assetSymbol = chosen.symbol, backLabel = stringResource(R.string.capped_back_token), explorers = model.explorers(),
                assetTypeHash = chosen.id, requestToken = chosen.paymentOption(), back = ::leave)
        }
        draft == CappedOperation.CREATE || (draft != null && chosen != null) -> key(flowRevision, draft, id) {
            CappedEditor(model, modifier, draft, chosen, back = ::leave)
        }
        managing && chosen?.controlled == true -> Page(modifier.testTag("wallet-capped-supply"), scrollState = manageScroll) {
            AssetDetailHeading(stringResource(R.string.capped_manage), "${chosen.name} · ${chosen.symbol}",
                stringResource(R.string.capped_back_token), inPane = false, ::leave, model, browse,
                AssetBrowseSelection(ShowcaseKind.CAPPED_TOKEN, chosen.id))
            Text(stringResource(R.string.capped_manage_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
            CappedSupplyFacts(chosen)
            ReviewRow(stringResource(R.string.capped_mint_allowance), chosen.format(chosen.mintAllowance, locale))
            val checkBurn = chosen.balance != "0" && controllerPending == null
            val availability = rememberAssetSendAvailability(model, RecipientChain.STEM, PaymentAsset(PaymentAssetKind.CAPPED, chosen.id), checkBurn,
                refreshRevision = browse.refreshRevision)
            if (checkBurn) AssetSendAvailabilityLine(availability, chosen.symbol, enabled = !model.busy,
                amountLabel = R.string.capped_burn_available)
            if (inventory.failed || cache.refreshingAfterWrite && controllerPending == null) {
                AssetInventoryUpdateLine(inventory.failed, !model.busy) { retry++ }
            }
            if (controllerPending != null) WalletTextButton(onClick = { openSupplyReceipt(controllerPending.id) },
                enabled = !model.busy, icon = R.drawable.stemkey_ic_clock) { Text(stringResource(R.string.capped_supply_pending)) }
            val canManage = !model.busy && !cache.refreshingAfterWrite && !browse.refreshing && !inventory.failed &&
                controllerPending == null
            val mint = stringResource(R.string.capped_mint)
            val burn = stringResource(R.string.capped_burn)
            WalletActionPair(mint, burn, withIcons = true, first = { width ->
                WalletPrimaryButton(mint, { edit(CappedOperation.MINT) }, width, enabled = chosen.mintAllowance != "0" && canManage,
                    icon = R.drawable.stemkey_ic_plus)
            }, second = { width ->
                WalletDestructiveButton({ edit(CappedOperation.BURN) }, width, enabled = availability.canSend && canManage,
                    icon = R.drawable.stemkey_ic_trash) { Text(burn) }
            })
            Text(stringResource(R.string.capped_burn_notice), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            CappedTokenIdentity(chosen, model.explorers())
        }
        chosen != null -> Page(modifier.testTag("wallet-capped-detail"), compact = inPane,
            scrollState = detailScroll) {
            AssetDetailHeading(chosen.name, "${chosen.symbol} · Stem",
                stringResource(if (initialId == null) R.string.capped_back else R.string.back_assets), inPane, ::leave, model, browse,
                AssetBrowseSelection(ShowcaseKind.CAPPED_TOKEN, chosen.id))
            if (cache.refreshingAfterWrite) AssetInventoryUpdateLine(inventory.failed, !model.busy) { retry++ }
            val held = chosen.balance != "0"
            val availability = rememberAssetSendAvailability(model, RecipientChain.STEM, PaymentAsset(PaymentAssetKind.CAPPED, chosen.id), held,
                refreshRevision = browse.refreshRevision)
            ReviewRow(stringResource(R.string.capped_balance), chosen.format(chosen.balance, locale), emphasized = true,
                modifier = Modifier.testTag("wallet-capped-held"))
            if (held) AssetSendAvailabilityLine(availability, chosen.symbol, enabled = !model.busy)
            val sendLabel = stringResource(R.string.send)
            val receiveLabel = stringResource(R.string.receive)
            WalletActionPair(sendLabel, receiveLabel, withIcons = true, first = { width ->
                WalletPrimaryButton(sendLabel, { send(chosen.id) }, width, enabled = availability.canSend && !model.busy,
                    icon = R.drawable.stemkey_ic_arrow_up_right)
            }, second = { width ->
                WalletSecondaryButton({ receiving = true; fullScreenTask(true) }, width, enabled = !model.busy,
                    icon = R.drawable.stemkey_ic_arrow_down_left) { Text(receiveLabel) }
            })
            if (chosen.controlled) {
                PreferenceRow(stringResource(R.string.capped_manage), enabled = !model.busy,
                    icon = R.drawable.stemkey_ic_gear_six, tag = "wallet-capped-manage") {
                    managing = true
                    fullScreenTask(true)
                }
            } else CappedSupplyFacts(chosen)
            CappedTokenIdentity(chosen, model.explorers(), browseMetadata = true)
            Secondary(stringResource(R.string.collectible_activity), !model.busy, R.drawable.stemkey_ic_list_bullets) {
                model.resetAssetActivity()
                activity = true
                fullScreenTask(true)
            }
            WalletTextButton(onClick = { model.toggleAssetPin(ShowcaseKind.CAPPED_TOKEN, chosen.id) }, enabled = !model.busy,
                icon = if (pinned) R.drawable.stemkey_ic_push_pin_slash else R.drawable.stemkey_ic_push_pin) {
                Text(stringResource(if (pinned) R.string.asset_library_unpin else R.string.asset_library_pin))
            }
            val recent = model.activeReceipts().filter { it.paysAsset(PaymentAssetKind.CAPPED, chosen.id) }.take(6)
            if (recent.isNotEmpty()) {
                Heading(stringResource(R.string.asset_library_activity))
                for (receipt in recent) AssetReceiptRow(receipt) { model.showReceipt(receipt.id) }
            }
            Alert(if (inventory.failed) stringResource(R.string.capped_load_error) else model.showcaseIssue ?: model.error)
        }
        else -> Page(modifier.testTag("wallet-capped-library"), scrollState = listScroll, footer = {
            Primary(stringResource(R.string.capped_create), available && !model.busy, R.drawable.stemkey_ic_plus) { edit(CappedOperation.CREATE) }
        }) {
            PageHeading(stringResource(R.string.capped_title), "Stem · ${model.accounts.selected.displayName()}",
                stringResource(R.string.back_assets), back = ::leave)
            if (available) {
                Field(stringResource(R.string.capped_search), query, { query = it.take(128) },
                    autoCorrect = false, leadingIcon = R.drawable.stemkey_ic_magnifying_glass, clearSearch = { query = "" })
                val matching = inventory.rows.filter { assetMatches(query.trim(), it.name, it.symbol, it.id) }
                for (token in matching) key(token.id) {
                    Column(Modifier.fillMaxWidth().testTag("wallet-capped-${token.id}").clickable(role = Role.Button) {
                        focus.clearFocus()
                        id = token.id
                    }
                        .padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(token.name, style = MaterialTheme.typography.titleMedium)
                        Text(token.format(token.balance, locale), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (token.controlled) Text(stringResource(R.string.capped_issuance_control), color = MaterialTheme.colorScheme.primary)
                    }
                }
                if (matching.isEmpty() && !inventory.failed) Text(stringResource(when {
                    !inventory.loaded -> R.string.capped_loading
                    query.isNotBlank() -> R.string.asset_library_no_match
                    else -> R.string.capped_empty
                }), color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (inventory.failed) {
                    Secondary(stringResource(R.string.capped_refresh), true, R.drawable.stemkey_ic_arrows_clockwise) { retry++ }
                    Alert(stringResource(R.string.capped_load_error))
                }
            } else Alert(stringResource(R.string.capped_missing_network))
        }
    }
}

@Composable
internal fun CappedEditor(model: WalletModel, modifier: Modifier, operation: CappedOperation, token: CappedToken?,
    header: (@Composable ColumnScope.() -> Unit)? = null, back: () -> Unit) {
    val focus = LocalFocusManager.current
    var name by rememberSaveable { mutableStateOf("") }
    var symbol by rememberSaveable { mutableStateOf("") }
    var decimals by rememberSaveable { mutableStateOf("0") }
    var cap by rememberSaveable(stateSaver = DecimalInput.Saver) { mutableStateOf(DecimalInput()) }
    var uri by rememberSaveable { mutableStateOf("") }
    var units by rememberSaveable(stateSaver = DecimalInput.Saver) { mutableStateOf(DecimalInput()) }
    var fee by rememberSaveable(stateSaver = DecimalInput.Saver) { mutableStateOf(DecimalInput("0.01")) }
    val places = decimals.toIntOrNull()?.takeIf { it in 0..38 }
    val create = operation == CappedOperation.CREATE
    val precision = if (create) places else token?.decimals
    val unitsValue = precision?.let(units::token) ?: DecimalValue()
    val availability = if (token != null && operation == CappedOperation.BURN) {
        rememberAssetSendAvailability(model, RecipientChain.STEM, PaymentAsset(PaymentAssetKind.CAPPED, token.id),
            held = true)
    } else null
    val capValue = places?.let(cap::token) ?: DecimalValue()
    val exceeds = unitsValue.exceeds(availability?.amount)
    val exceedsCap = create && unitsValue.exceeds(capValue.canonical)
    val mintLimit = token?.takeIf { operation == CappedOperation.MINT }?.let { decimalUnits(it.mintAllowance, it.decimals) }
    val exceedsMint = unitsValue.exceeds(mintLimit)
    val feeValue = fee.capacity()
    val valid = unitsValue.canonical != null && !exceeds && !exceedsCap && !exceedsMint && feeValue.canonical != null &&
        (!create || name.isNotBlank() && symbol.isNotBlank() && capValue.canonical != null)
    Page(modifier.testTag("wallet-capped-editor"), footer = {
        Primary(stringResource(if (model.busy) R.string.preparing else operation.review), valid && !model.busy) {
            focus.clearFocus()
            val definition = if (create) JSONObject().put("name", name.trim()).put("symbol", symbol.trim().uppercase(Locale.ROOT))
                .put("decimals", places).put("cap", checkNotNull(capValue.canonical)).put("uri", uri.trim()) else null
            model.reviewCapped(CappedForm(operation, checkNotNull(unitsValue.canonical), checkNotNull(feeValue.canonical),
                token?.id, definition = definition))
        }
    }) {
        if (header != null) header()
        else PageHeading(stringResource(operation.heading), token?.name ?: stringResource(R.string.capped_asset_kind),
            stringResource(when (operation) {
                CappedOperation.CREATE -> R.string.capped_back
                CappedOperation.MINT, CappedOperation.BURN -> R.string.capped_manage
                CappedOperation.SEND -> R.string.capped_back_token
            }), !model.busy, back)
        if (create) {
            Field(stringResource(R.string.collectible_name), name, { name = it.take(48) })
            Field(stringResource(R.string.capped_symbol), symbol, { symbol = it.take(12) })
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.capped_issuance_rules), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.capped_cap_help), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
                val decimalsError = decimals.isNotEmpty() && places == null
                Field(stringResource(R.string.capped_decimals), decimals, { decimals = it.take(32); model.dismissError() },
                    type = KeyboardType.Number, isError = decimalsError,
                    supportingText = if (decimalsError) stringResource(R.string.capped_decimals_range) else null)
                DecimalField(stringResource(R.string.capped_initial_amount), units, unitsValue, { units = it; model.dismissError() },
                    places ?: 0, amountError = if (exceedsCap) stringResource(R.string.capped_initial_exceeds_cap) else null)
                DecimalField(stringResource(R.string.capped_cap), cap, capValue, { cap = it; model.dismissError() }, places ?: 0)
            }
            Field(stringResource(R.string.capped_metadata), uri, { uri = it.take(200) }, type = KeyboardType.Uri)
        } else if (operation == CappedOperation.BURN) Text(stringResource(R.string.capped_burn_notice),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (mintLimit != null && token != null) ReviewRow(stringResource(R.string.capped_mint_allowance),
            token.format(token.mintAllowance, walletLocale()))
        if (availability != null && token != null) PaymentAssetIdentity(token.id)
        if (!create) DecimalField(stringResource(R.string.amount_named, checkNotNull(token).symbol), units, unitsValue,
            { units = it; model.dismissError() }, precision ?: 0,
            amountError = when {
                exceedsMint -> stringResource(R.string.capped_mint_exceeds_allowance)
                exceeds -> stringResource(R.string.payment_asset_amount_exceeds_limit)
                else -> null
            })
        if (availability != null && token != null) PaymentAvailableAmount(availability.amount, token.symbol, !model.busy,
            refresh = availability.refresh) {
            focus.clearFocus()
            units = DecimalInput(it)
            model.dismissError()
        }
        NetworkFee(fee, feeValue, { fee = it }, !model.busy)
        Alert(model.error)
    }
}

@Composable
internal fun CappedSupplyFacts(token: CappedToken) {
    val locale = walletLocale()
    val facts = listOf(R.string.capped_issued to "${token.format(token.issued, locale)} / ${token.format(token.cap, locale)}",
        R.string.capped_circulating to token.format(token.circulating, locale), R.string.capped_burned to token.format(token.burned, locale))
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((label, value) in facts) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(label), Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, Modifier.weight(1.4f), textAlign = TextAlign.End)
        }
    }
}
