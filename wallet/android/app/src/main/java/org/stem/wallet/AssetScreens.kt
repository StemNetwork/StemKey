package org.stem.wallet

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import org.json.JSONObject

internal data class TokenBalanceView(val units: String? = null, val error: String? = null)

internal data class AssetSendAvailability(val amount: String? = null, val refresh: (() -> Unit)? = null) {
    val blocked get() = amount?.toBigDecimalOrNull()?.signum() == 0
    val canSend get() = refresh == null && amount?.toBigDecimalOrNull()?.signum() == 1
}

@Composable
internal fun rememberAssetSendAvailability(model: WalletModel, chain: RecipientChain, asset: PaymentAsset,
    held: Boolean, refreshRevision: Int = 0): AssetSendAvailability {
    val reservations = model.balanceReservations(chain)
    val wallet = model.walletLibrary.active
    val account = model.account
    val profile = model.profile
    var attempt by remember(wallet, profile, account, chain, asset, held) { mutableIntStateOf(0) }
    val refresh = remember(wallet, profile, account, chain, asset, held) { { attempt++; Unit } }
    var result by remember(wallet, profile, account, chain, asset, held, reservations, attempt, refreshRevision) {
        mutableStateOf(AssetSendAvailability())
    }
    if (held && model.foreground) LaunchedEffect(model, wallet, profile, account, chain, asset, reservations, attempt, refreshRevision) {
        snapshotFlow { if (chain == RecipientChain.CKB) model.ckbIndex else model.stemHead }.conflate().collect {
            while (true) {
                try {
                    result = AssetSendAvailability(model.availablePaymentAsset(chain, asset))
                    break
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    result = AssetSendAvailability(refresh = refresh)
                    delay(1_250)
                }
            }
        }
    }
    return result
}

@Composable
internal fun AssetSendAvailabilityLine(availability: AssetSendAvailability, symbol: String? = null, enabled: Boolean = true,
    amountLabel: Int = R.string.asset_send_available_amount) {
    val available = availability.amount?.let { localizedDecimal(it, walletLocale()) }
    val refresh = availability.refresh
    val label = when {
        refresh != null -> stringResource(R.string.asset_send_check_failed)
        available == null -> stringResource(R.string.asset_send_checking)
        symbol != null -> stringResource(amountLabel, available, symbol)
        availability.blocked -> stringResource(R.string.asset_send_unavailable)
        else -> return
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f).testTag("wallet-asset-send-availability").semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (refresh != null) WalletTextButton(refresh, Modifier.testTag("wallet-asset-send-refresh"), enabled,
            icon = R.drawable.stemkey_ic_arrows_clockwise) { Text(stringResource(R.string.asset_send_recheck)) }
    }
}

@Composable
internal fun rememberTokenBalance(model: WalletModel, token: BridgeToken, chain: RecipientChain,
    updateIntervalMillis: Long = 1000, cache: AssetBrowseCache? = null, load: Boolean = true): TokenBalanceView {
    val account = model.accounts.selectedIndex
    val balance = remember(token.id, model.profile, chain, account, cache) {
        cache?.tokenBalance(token.id, chain) ?: AssetTokenBalance()
    }
    val revision = cache?.refreshRevision
    if (load && model.foreground && cache?.refreshing != true) LaunchedEffect(balance, revision) {
        val report: (Throwable) -> Unit = { failure ->
            if (revision == cache?.refreshRevision) {
                balance.value = balance.value.copy(error = failure.message?.take(130) ?: "Couldn’t refresh the token balance.")
            }
        }
        if (chain == RecipientChain.CKB) {
            refreshCkbState(snapshotFlow { model.ckbIndex }.filterNotNull(), balance.ckbTip, 1250,
                load = { at -> model.ckbTokenBalance(token, at) },
                update = { at, value -> if (revision == cache?.refreshRevision) balance.publish(at, value) }, reportFailure = report)
        } else {
            refreshStemState(snapshotFlow { model.stemHead }.filterNotNull(), balance.stemHeight, 1250,
                minimumUpdateIntervalMillis = updateIntervalMillis, load = { model.stemTokenBalance(token) }, heightOf = StemTokenBalance::height,
                update = { if (revision == cache?.refreshRevision) balance.publish(it) }, reportFailure = report)
        }
    }
    return balance.value
}

internal data class AssetInventory<T>(
    val rows: List<T> = emptyList(),
    val loaded: Boolean = false,
    val failed: Boolean = false,
)

internal class AssetInventoryState<T> {
    var value by mutableStateOf(AssetInventory<T>())
    var refresh by mutableIntStateOf(0)
    var refreshingAfterWrite by mutableStateOf(false)
        private set

    fun refreshAfterWrite() {
        refreshingAfterWrite = true
        refresh++
    }

    fun loaded(rows: List<T>) {
        value = AssetInventory(rows, loaded = true)
        refreshingAfterWrite = false
    }

    suspend fun read(generation: Int, load: suspend () -> List<T>): Boolean {
        val success = checkAsset {
            val rows = load()
            if (generation != refresh) return@checkAsset false
            loaded(rows)
            true
        }
        if (!success && generation == refresh) value = value.copy(failed = true)
        return success
    }
}

internal data class AssetBrowseSelection(val kind: ShowcaseKind, val id: String)

@Composable
internal fun <T> rememberAssetInventory(model: WalletModel, enabled: Boolean, retry: Int, cache: AssetInventoryState<T>? = null,
    load: suspend () -> List<T>): AssetInventory<T> {
    val wallet = model.walletLibrary.active
    val profile = model.profile
    val account = model.accounts.selectedIndex
    val inventory = cache ?: remember(wallet, profile, account) { AssetInventoryState<T>() }
    val generation = inventory.refresh
    if (enabled) LaunchedEffect(wallet, profile, account, retry, inventory, generation) {
        do {
            inventory.read(generation, load)
            delay(5_000)
        } while (model.foreground)
    }
    return inventory.value
}

@Composable
internal fun AssetInventoryUpdateLine(failed: Boolean, enabled: Boolean, retry: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(if (failed) R.string.asset_library_incomplete else R.string.asset_library_loading),
            Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (failed) WalletTextButton(retry, enabled = enabled, icon = R.drawable.stemkey_ic_arrows_clockwise) {
            Text(stringResource(R.string.asset_library_retry))
        }
    }
}

@Composable
internal fun AssetWorkspace(selection: AssetBrowseSelection?, detailKey: Any?, compact: Modifier,
    overview: @Composable (Modifier) -> Unit,
    detail: @Composable (Modifier) -> Unit) {
    val currentOverview by rememberUpdatedState(overview)
    val currentDetail by rememberUpdatedState(detail)
    val detailOpen by rememberUpdatedState(detailKey != null)
    val focus = remember { WalletDetailFocus() }
    val moveOverview = remember {
        movableContentOf { pane: Modifier -> WalletDetailList(focus, detailOpen) { currentOverview(pane) } }
    }
    val moveDetail = remember { movableContentOf { pane: Modifier -> currentDetail(pane) } }
    if (selection == null) {
        if (detailKey != null) moveDetail(compact.walletDetailEntrance(detailKey)) else moveOverview(compact)
        return
    }
    Row(Modifier.widthIn(max = 1360.dp).fillMaxSize().testTag("asset-two-pane")) {
        Box(Modifier.weight(.94f).fillMaxHeight().clipToBounds().testTag("asset-list-pane")) {
            moveOverview(Modifier.fillMaxSize())
        }
        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Box(Modifier.weight(1.06f).fillMaxHeight().clipToBounds().testTag("asset-detail-pane")) {
            moveDetail(Modifier.fillMaxSize().walletDetailEntrance(selection))
        }
    }
}

@Composable
internal fun AssetLibrary(model: WalletModel, cache: AssetBrowseCache, selection: AssetBrowseSelection?,
    searching: Boolean, changeSearch: (Boolean) -> Unit, closeDetail: () -> Unit,
    openToken: (BridgeToken) -> Unit, openSpore: (SporeRoute) -> Unit,
    cappedTokens: (String?) -> Unit, nativeCollectibles: (String?) -> Unit, create: (AssetCreationKind) -> Unit,
    createdKind: AssetCreationKind?, consumeCreated: () -> Unit, recentCreationReceipt: String?, consumeCreationReceipt: () -> Unit,
    openCkbTypeActivity: (ActivityAsset) -> Unit, sendCkbToken: (String) -> Unit, receiveCkbToken: (String) -> Unit) {
    var collectibles by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var pinnedOnly by rememberSaveable { mutableStateOf(false) }
    var issuedOnly by rememberSaveable { mutableStateOf(false) }
    var shown by rememberSaveable { mutableIntStateOf(12) }
    val coroutine = key(cache) { rememberCoroutineScope() }
    val focus = LocalFocusManager.current
    val searchFocus = remember { FocusRequester() }
    var focusSearch by remember { mutableStateOf(false) }
    val phrase = query.trim()
    val wrappedPins = model.pinnedAssets(ShowcaseKind.TOKEN)
    val cappedPins = model.pinnedAssets(ShowcaseKind.CAPPED_TOKEN)
    val ckbTypePins = model.pinnedAssets(ShowcaseKind.CKB_TYPE)
    val sporePins = model.pinnedAssets(ShowcaseKind.SPORE)
    val collectiblePins = model.pinnedAssets(ShowcaseKind.NATIVE_COLLECTIBLE)
    val havePins = if (collectibles) sporePins.isNotEmpty() || collectiblePins.isNotEmpty()
        else wrappedPins.isNotEmpty() || cappedPins.isNotEmpty() || ckbTypePins.isNotEmpty()
    val cappedAvailable = AssetCreationKind.TOKEN.supported(model.profile) && model.account != null
    val nativeAvailable = AssetCreationKind.COLLECTIBLE.supported(model.profile) && model.account != null
    val ckbTypesVisible = model.account != null && !collectibles && !issuedOnly && (!pinnedOnly || ckbTypePins.isNotEmpty())
    val ckbTypes = rememberAssetInventory(model, ckbTypesVisible && !cache.refreshing, 0, cache.ckbTypes, model::ckbTypedHoldings)
    val ckbPaymentTokens = model.ckbPaymentTokens.associateBy(CkbPaymentToken::id)
    val visibleCkbTypes = if (ckbTypesVisible) ckbTypes.rows.filter {
        (!pinnedOnly || it.hash in ckbTypePins) &&
            assetMatches(phrase, ckbPaymentTokens[it.hash]?.symbol.orEmpty(), it.hash, it.script.getString("code_hash"), it.script.getString("args"))
    }.sortedByDescending { it.hash in ckbTypePins } else emptyList()
    val capped = rememberAssetInventory(model,
        cappedAvailable && !collectibles && selection?.kind != ShowcaseKind.CAPPED_TOKEN && !cache.refreshing,
        0, cache.capped, model::cappedTokens)
    val native = rememberAssetInventory(model,
        nativeAvailable && collectibles && selection?.kind != ShowcaseKind.NATIVE_COLLECTIBLE && !cache.refreshing,
        0, cache.collectibles, model::nativeCollectibles)
    val routes = if (!collectibles || issuedOnly) emptyList() else model.spores.filter {
        (!pinnedOnly || it.id in sporePins) && assetMatches(phrase, it.label, it.id, it.nativeTypeHash, it.originalTypeHash)
    }
    val detailSpore = selection?.id?.takeIf { selection.kind == ShowcaseKind.SPORE }
    val spores = rememberSporeInventory(model, routes, cache, detailSpore)
    val artwork = if (collectibles) {
        val fromStem = native.rows.filter {
            val pinned = it.id in collectiblePins
            when {
                issuedOnly -> it.controls
                pinnedOnly -> pinned
                else -> it.held || pinned || searching
            } && assetMatches(phrase, it.name, it.id)
        }
        (fromStem.map { LibraryArtwork.Native(it, it.id in collectiblePins) } +
            spores.rows.filterNot { issuedOnly }.map { (route, holding) -> LibraryArtwork.Spore(route, holding, route.id in sporePins) })
            .sortedByDescending(LibraryArtwork::pinned)
    } else emptyList()
    val tokens = if (!collectibles) {
        val wrapped = model.tokens.filter { !issuedOnly && (!pinnedOnly || it.id in wrappedPins) &&
            assetMatches(phrase, it.symbol, it.id, it.wrappedTypeHash) }
        val issued = capped.rows.filter {
            val pinned = it.id in cappedPins
            when {
                issuedOnly -> it.controlled
                pinnedOnly -> pinned
                else -> it.balance != "0" || pinned || searching
            } && assetMatches(phrase, it.name, it.symbol, it.id)
        }
        (wrapped.map { LibraryToken.Bridge(it, it.id in wrappedPins) } +
            issued.map { LibraryToken.Native(it, it.id in cappedPins) }).sortedByDescending(LibraryToken::pinned)
    } else emptyList()
    val visibleArtwork = artwork.take(shown)
    val visibleTokens = tokens.take(shown)
    val showIdentities = searching && phrase.isNotEmpty()
    val count = if (collectibles) artwork.size else tokens.size
    val matchingCount = count + visibleCkbTypes.size
    val closeCurrentDetail by rememberUpdatedState(closeDetail)
    val selectionVisible = when (selection?.kind) {
        ShowcaseKind.TOKEN -> visibleTokens.any { it is LibraryToken.Bridge && it.asset.id == selection.id }
        ShowcaseKind.CAPPED_TOKEN -> !collectibles && (!pinnedOnly || selection.id in cappedPins) &&
            (!capped.loaded || visibleTokens.any { it is LibraryToken.Native && it.asset.id == selection.id })
        ShowcaseKind.NATIVE_COLLECTIBLE -> collectibles && (!pinnedOnly || selection.id in collectiblePins) &&
            (!native.loaded || visibleArtwork.any { it is LibraryArtwork.Native && it.asset.id == selection.id })
        ShowcaseKind.SPORE -> visibleArtwork.any { it is LibraryArtwork.Spore && it.asset.id == selection.id } ||
            (!spores.loaded && selection.id !in cache.spores && routes.any { it.id == selection.id })
        else -> true
    }
    LaunchedEffect(selection, selectionVisible) {
        if (!selectionVisible) closeCurrentDetail()
    }
    val pending = if (collectibles) nativeAvailable && !native.loaded && !native.failed ||
        routes.isNotEmpty() && !spores.loaded && !spores.failed else cappedAvailable && !capped.loaded && !capped.failed ||
        ckbTypesVisible && !ckbTypes.loaded && !ckbTypes.failed
    val failed = if (collectibles) native.failed || spores.failed else capped.failed || ckbTypesVisible && ckbTypes.failed
    val showIssued = issuedOnly || if (collectibles) native.rows.any { it.controls } else capped.rows.any { it.controlled }
    val creationKind = if (collectibles) AssetCreationKind.COLLECTIBLE else AssetCreationKind.TOKEN
    val canCreate = if (collectibles) nativeAvailable else cappedAvailable
    var showMenu by remember { mutableStateOf(false) }
    val refreshing = cache.refreshing && cache.refreshSubject == null
    val refreshStatus = assetRefreshStatus(cache, null)

    fun refreshLibrary() {
        coroutine.launch {
            cache.refresh(model, cappedAvailable, nativeAvailable, routes,
                visibleTokens.filterIsInstance<LibraryToken.Bridge>().map { it.asset }, readCkbTypes = ckbTypesVisible)
        }
    }

    fun closeSearch() {
        focus.clearFocus()
        query = ""
        shown = 12
        changeSearch(false)
    }

    fun chooseType(showCollectibles: Boolean) {
        if (collectibles == showCollectibles) return
        collectibles = showCollectibles
        pinnedOnly = false
        issuedOnly = false
        shown = 12
        if (selection != null) closeDetail()
    }
    LaunchedEffect(createdKind) {
        if (createdKind != null) {
            closeSearch()
            collectibles = createdKind == AssetCreationKind.COLLECTIBLE
            pinnedOnly = false
            issuedOnly = true
            consumeCreated()
        }
    }

    BackHandler(enabled = searching && selection == null && !model.busy, onBack = ::closeSearch)
    LaunchedEffect(searching, focusSearch) {
        if (searching && focusSearch) {
            searchFocus.requestFocus()
            focusSearch = false
        }
    }
    Column(Modifier.fillMaxWidth().testTag("wallet-asset-library"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val tokensLabel = stringResource(R.string.asset_library_tokens)
        val collectiblesLabel = stringResource(R.string.asset_library_collectibles)
        val typography = MaterialTheme.typography
        val measurer = rememberTextMeasurer()
        val density = LocalDensity.current
        val tokensWidth = with(density) { measurer.measure(tokensLabel, typography.titleSmall).size.width.toDp() + 12.dp }
        val collectiblesWidth = with(density) { measurer.measure(collectiblesLabel, typography.titleSmall).size.width.toDp() + 12.dp }
        val categories: @Composable () -> Unit = {
            Row(Modifier.fillMaxWidth().selectableGroup()) {
                LibraryTab(tokensLabel, "tokens", !collectibles, Modifier.weight(tokensWidth.value)) { chooseType(false) }
                LibraryTab(collectiblesLabel, "collectibles", collectibles, Modifier.weight(collectiblesWidth.value)) { chooseType(true) }
            }
        }
        val controls: @Composable () -> Unit = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val searchLabel = stringResource(if (searching) R.string.close_search else R.string.search)
                WalletIconButton(onClick = {
                    if (searching) closeSearch()
                    else {
                        focusSearch = true
                        changeSearch(true)
                    }
                }, modifier = Modifier.testTag("asset-search-toggle"), enabled = !model.busy) {
                    WalletGlyph(if (searching) R.drawable.stemkey_ic_x else R.drawable.stemkey_ic_magnifying_glass,
                        description = searchLabel)
                }
                Box {
                    val optionsLabel = stringResource(R.string.asset_options)
                    WalletIconButton(onClick = { showMenu = true }, modifier = Modifier.testTag("asset-options").semantics {
                        contentDescription = optionsLabel
                        liveRegion = LiveRegionMode.Polite
                        if (refreshStatus != null) stateDescription = refreshStatus
                    }, enabled = !model.busy) {
                        if (refreshing && LocalWalletMotionEnabled.current) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        else WalletGlyph(R.drawable.stemkey_ic_dots_three)
                    }
                    DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                        if (canCreate) DropdownMenuItem(
                            text = { Text(stringResource(if (collectibles) R.string.collectible_create else R.string.capped_create)) },
                            modifier = Modifier.testTag("asset-create-action"),
                            onClick = { showMenu = false; focus.clearFocus(); create(creationKind) },
                        )
                        if (havePins || pinnedOnly) DropdownMenuItem(
                            text = { Text(stringResource(R.string.asset_library_pinned)) },
                            modifier = Modifier.testTag("asset-menu-pinned").semantics { selected = pinnedOnly },
                            onClick = { showMenu = false; pinnedOnly = !pinnedOnly; issuedOnly = false; shown = 12 },
                            trailingIcon = if (pinnedOnly) ({ WalletGlyph(R.drawable.stemkey_ic_check, 17.dp) }) else null,
                        )
                        if (showIssued) DropdownMenuItem(
                            text = { Text(stringResource(R.string.asset_library_issued)) },
                            modifier = Modifier.testTag("asset-menu-issued").semantics { selected = issuedOnly },
                            onClick = { showMenu = false; issuedOnly = !issuedOnly; pinnedOnly = false; shown = 12 },
                            trailingIcon = if (issuedOnly) ({ WalletGlyph(R.drawable.stemkey_ic_check, 17.dp) }) else null,
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.asset_library_retry)) },
                            modifier = Modifier.testTag("asset-refresh-action"),
                            enabled = model.account != null && model.foreground && !cache.refreshing,
                            onClick = { showMenu = false; refreshLibrary() },
                        )
                    }
                }
            }
        }
        Column {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                if (maxWidth < tokensWidth + collectiblesWidth + ControlHeight * 2) {
                    Column(horizontalAlignment = Alignment.End) { categories(); controls() }
                } else Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { categories() }
                    controls()
                }
            }
            HorizontalDivider()
        }
        if (pinnedOnly || issuedOnly) {
            LibraryChip(stringResource(if (pinnedOnly) R.string.asset_library_pinned else R.string.asset_library_issued),
                if (pinnedOnly) "pinned" else "issued", true) {
                pinnedOnly = false
                issuedOnly = false
                shown = 12
            }
        }
        if (searching) Field(stringResource(R.string.asset_library_search), query, { query = it.take(160); shown = 12 },
            modifier = Modifier.focusRequester(searchFocus), autoCorrect = false, onSearch = { focus.clearFocus() },
            clearSearch = { query = ""; shown = 12 })
        if (showIdentities && matchingCount > 0 && !pending && !failed && !cache.refreshing) {
            Text(pluralStringResource(R.plurals.asset_library_match_count, matchingCount, matchingCount),
                Modifier.testTag("asset-search-match-count").semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        if (!searching && selection == null) {
            val receipts = model.activeReceipts()
            val overviewPending = receipts.filter(Receipt::pending).singleOrNull()
            for (receipt in receipts) {
                val kind = receipt.creationKind() ?: continue
                val waiting = receipt.rejected == null && receipt.certified == null
                if (waiting && receipt.id == overviewPending?.id) continue
                if (!waiting && receipt.id != recentCreationReceipt) continue
                val asset = receipt.creationAsset(kind)
                val id = asset?.optString("id")?.let(::parseActivityId)
                val name = asset?.optString("name")?.takeIf(String::isNotBlank) ?: stringResource(kind.label)
                val position = if (waiting || receipt.rejected != null || id == null) -1 else when (kind) {
                    AssetCreationKind.TOKEN -> tokens.indexOfFirst { it is LibraryToken.Native && it.asset.id == id }
                    AssetCreationKind.COLLECTIBLE -> artwork.indexOfFirst { it is LibraryArtwork.Native && it.asset.id == id }
                }
                val label = stringResource(when {
                    position >= 0 -> R.string.asset_view_created
                    waiting -> R.string.asset_creation_pending
                    else -> R.string.asset_creation_status
                })
                WalletTextButton(onClick = {
                    if (position >= 0) {
                        shown = maxOf(shown, position + 1)
                        consumeCreationReceipt()
                        if (kind == AssetCreationKind.TOKEN) cappedTokens(id) else nativeCollectibles(id)
                    } else model.showReceipt(receipt.id)
                }, modifier = Modifier.testTag("asset-creation-receipt-${receipt.id}"), enabled = !model.busy,
                    icon = when {
                        position >= 0 -> R.drawable.stemkey_ic_caret_right
                        waiting -> R.drawable.stemkey_ic_clock
                        else -> R.drawable.stemkey_ic_list_bullets
                    }) {
                    Column {
                        Text(label)
                        Text(name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        Alert(model.showcaseIssue ?: model.error)
        if (!cache.refreshing && (failed || cache.refreshSubject == null && cache.refreshSucceeded == false)) AssetRefreshFailure()
        if (collectibles) {
            val titleCounts = artwork.groupingBy { it.title.lowercase() }.eachCount()
            val compact = searching || selection != null
            ArtworkGallery(visibleArtwork, forceSingleColumn = compact) { item, tile, wide ->
                val showIdentity = showIdentities || titleCounts.getValue(item.title.lowercase()) > 1
                when (item) {
                    is LibraryArtwork.Native -> key("native", item.asset.id) {
                        NativeCollectibleTile(item.asset, tile, wide, "wallet-library-native-${item.asset.id}", item.pinned,
                            selected = selection == AssetBrowseSelection(ShowcaseKind.NATIVE_COLLECTIBLE, item.asset.id),
                            compact = compact, cover = model.assetCover(ShowcaseKind.NATIVE_COLLECTIBLE, item.asset.id),
                            identity = LibraryAssetIdentity(RecipientChain.STEM, item.asset.id).takeIf { showIdentity }) {
                            focus.clearFocus()
                            nativeCollectibles(item.asset.id)
                        }
                    }
                    is LibraryArtwork.Spore -> key("spore", item.asset.id) {
                        val chain = if (item.holding.stemOwned) RecipientChain.STEM else RecipientChain.CKB
                        CollectibleTile(model, item.asset, item.holding, item.pinned, tile, wide,
                            selected = selection == AssetBrowseSelection(ShowcaseKind.SPORE, item.asset.id),
                            compact = compact, identity = if (showIdentity)
                                libraryBridgeIdentity(phrase, item.asset.originalTypeHash, item.asset.nativeTypeHash, chain) else null) {
                            focus.clearFocus()
                            openSpore(item.asset)
                        }
                    }
                }
            }
        } else {
            val tokenNames = tokens.flatMap { it.names } + visibleCkbTypes.mapNotNull { ckbPaymentTokens[it.hash]?.symbol }
            val tokenCounts = tokenNames.groupingBy { it.lowercase() }.eachCount()
            for (item in visibleTokens) when (item) {
                is LibraryToken.Bridge -> key("bridge", item.asset.id) {
                    val showIdentity = showIdentities || tokenCounts.getValue(item.asset.symbol.lowercase()) > 1
                    TokenTile(model, item.asset, cache, item.pinned,
                        identity = if (showIdentity) libraryBridgeIdentity(phrase, item.asset.id, item.asset.wrappedTypeHash) else null,
                        selected = selection == AssetBrowseSelection(ShowcaseKind.TOKEN, item.asset.id)) {
                        focus.clearFocus()
                        openToken(item.asset)
                    }
                }
                is LibraryToken.Native -> key("native", item.asset.id) {
                    val showIdentity = showIdentities || item.names.any { tokenCounts.getValue(it.lowercase()) > 1 }
                    CappedLibraryTile(item.asset, item.pinned, showType = showIdentity,
                        selected = selection == AssetBrowseSelection(ShowcaseKind.CAPPED_TOKEN, item.asset.id)) {
                        focus.clearFocus()
                        cappedTokens(item.asset.id)
                    }
                }
            }
        }
        if (count > shown) Secondary(stringResource(R.string.collectible_more)) { shown += 12 }
        if (pending) Text(stringResource(R.string.asset_library_loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!pending && !failed && count == 0 && visibleCkbTypes.isEmpty()) Text(stringResource(when {
            phrase.isNotEmpty() -> R.string.asset_library_no_match
            pinnedOnly -> R.string.asset_library_no_pins
            else -> if (collectibles) R.string.asset_library_no_collectibles else R.string.asset_library_no_tokens
        }), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (visibleCkbTypes.isNotEmpty()) CkbTypedHoldings(visibleCkbTypes, phrase, enabled = !model.busy,
            pins = ckbTypePins, togglePin = { model.toggleAssetPin(ShowcaseKind.CKB_TYPE, it) }, paymentToken = ckbPaymentTokens::get,
            paymentActions = { token ->
                val available = rememberAssetSendAvailability(model, RecipientChain.CKB, PaymentAsset(PaymentAssetKind.TOKEN, token.id), held = true)
                AssetSendAvailabilityLine(available, token.symbol, enabled = !model.busy)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    WalletTextButton(onClick = { focus.clearFocus(); sendCkbToken(token.id) }, enabled = !model.busy && available.canSend,
                        modifier = Modifier.testTag("ckb-token-send-${token.id}"), icon = R.drawable.stemkey_ic_arrow_up_right) {
                        Text(stringResource(R.string.send_ckb))
                    }
                    WalletTextButton(onClick = { focus.clearFocus(); receiveCkbToken(token.id) }, enabled = !model.busy,
                        modifier = Modifier.testTag("ckb-token-receive-${token.id}"), icon = R.drawable.stemkey_ic_arrow_down_left) {
                        Text(stringResource(R.string.receive))
                    }
                }
            }) { holding ->
            focus.clearFocus()
            openCkbTypeActivity(holding)
        }
    }
}

internal fun assetMatches(phrase: String, vararg names: String) = names.any { it.contains(phrase, ignoreCase = true) }

private sealed interface LibraryToken {
    val pinned: Boolean
    val names: List<String>
        get() = when (this) {
            is Bridge -> listOf(asset.symbol)
            is Native -> listOf(asset.name, asset.symbol).distinctBy { it.lowercase() }
        }
    data class Bridge(val asset: BridgeToken, override val pinned: Boolean) : LibraryToken
    data class Native(val asset: CappedToken, override val pinned: Boolean) : LibraryToken
}

private sealed interface LibraryArtwork {
    val pinned: Boolean
    val title: String get() = when (this) {
        is Native -> asset.name
        is Spore -> asset.label
    }
    data class Native(val asset: NativeCollectible, override val pinned: Boolean) : LibraryArtwork
    data class Spore(val asset: SporeRoute, val holding: SporeHolding, override val pinned: Boolean) : LibraryArtwork
}

internal data class LibraryAssetIdentity(val chain: RecipientChain, val hash: String)

private fun libraryBridgeIdentity(phrase: String, ckb: String, stem: String, preferred: RecipientChain = RecipientChain.CKB): LibraryAssetIdentity {
    val matchesCkb = phrase.isNotEmpty() && ckb.contains(phrase, ignoreCase = true)
    val matchesStem = phrase.isNotEmpty() && stem.contains(phrase, ignoreCase = true)
    val chain = when {
        matchesCkb == matchesStem -> preferred
        matchesCkb -> RecipientChain.CKB
        else -> RecipientChain.STEM
    }
    return LibraryAssetIdentity(chain, if (chain == RecipientChain.CKB) ckb else stem)
}

@Composable
private fun LibraryTab(label: String, id: String, selected: Boolean, modifier: Modifier, action: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(modifier.heightIn(min = ControlHeight).testTag("asset-filter-$id")
        .selectable(selected, role = Role.Tab, onClick = action)) {
        Text(label, Modifier.align(Alignment.Center).padding(horizontal = 4.dp, vertical = 8.dp),
            style = if (selected) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium,
            color = if (selected) colors.primary else colors.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        if (selected) Box(Modifier.align(Alignment.BottomCenter).size(width = 26.dp, height = 2.dp).background(colors.primary))
    }
}

@Composable
private fun LibraryChip(label: String, id: String, selected: Boolean, action: () -> Unit) {
    WalletFilterChip(selected, action, { Text(label) }, modifier = Modifier.testTag("asset-filter-$id"),
        selectedInk = MaterialTheme.colorScheme.primary)
}

@Composable
private fun LibraryTokenLine(tag: String, title: String, pinned: Boolean, identity: LibraryAssetIdentity?, selected: Boolean, open: () -> Unit,
    holdings: @Composable () -> Unit) {
    Column {
        Row(Modifier.fillMaxWidth().testTag(tag).assetSelection(selected).walletDetailLink(tag, open)
            .heightIn(min = ControlHeight).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            WalletGlyph(R.drawable.stemkey_ic_coins, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                identity?.let { PaymentAssetIdentity(it.hash, it.chain) }
                holdings()
                if (pinned) Text(stringResource(R.string.asset_library_pinned), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary)
            }
            WalletGlyph(R.drawable.stemkey_ic_caret_right, 16.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun TokenTile(model: WalletModel, token: BridgeToken, cache: AssetBrowseCache, pinned: Boolean, identity: LibraryAssetIdentity?,
    selected: Boolean, open: () -> Unit) {
    val locale = walletLocale()
    LibraryTokenLine("wallet-library-token-${token.id}", token.symbol, pinned, identity, selected, open) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            for (chain in RecipientChain.entries) {
                val balance = rememberTokenBalance(model, token, chain, cache = cache, load = !selected)
                val amount = balance.units?.let { tokenAmount(it, token, locale) } ?:
                    if (balance.error != null) stringResource(R.string.asset_library_balance_unavailable) else "—"
                Text("${chain.label} · $amount", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun CappedLibraryTile(token: CappedToken, pinned: Boolean, showType: Boolean, selected: Boolean, open: () -> Unit) {
    LibraryTokenLine("wallet-library-capped-${token.id}", token.name, pinned,
        LibraryAssetIdentity(RecipientChain.STEM, token.id).takeIf { showType }, selected, open) {
        Text("Stem · ${token.format(token.balance, walletLocale())}", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun Modifier.assetSelection(active: Boolean): Modifier {
    val state = semantics { selected = active }
    if (!active) return state
    val row = remember { BringIntoViewRequester() }
    LaunchedEffect(row) {
        withFrameNanos { }
        row.bringIntoView()
    }
    return state.bringIntoViewRequester(row).background(MaterialTheme.colorScheme.surfaceVariant, ControlShape)
}

@Composable
internal fun <T> ArtworkGallery(assets: List<T>, forceSingleColumn: Boolean = false, content: @Composable (T, Modifier, Boolean) -> Unit) {
    if (assets.isEmpty()) return
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = when {
            forceSingleColumn || assets.size == 1 || maxWidth < 320.dp || fontScale >= 1.5f -> 1
            maxWidth >= 640.dp -> 3
            else -> 2
        }
        Column(verticalArrangement = Arrangement.spacedBy(if (forceSingleColumn) 0.dp else 14.dp)) {
            for (row in assets.chunked(columns)) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for (asset in row) content(asset, Modifier.weight(1f), columns == 1)
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun CollectibleShowcase(model: WalletModel, holdings: AssetInventory<Pair<SporeRoute, SporeHolding>>,
    selection: AssetBrowseSelection?, open: (SporeRoute) -> Unit) {
    Heading(stringResource(R.string.asset_library_showcase), compact = selection != null)
    ArtworkGallery(holdings.rows, forceSingleColumn = selection != null) { (route, holding), tile, wide ->
        key(route.id) {
            CollectibleTile(model, route, holding, true, tile, wide,
                selected = selection == AssetBrowseSelection(ShowcaseKind.SPORE, route.id), compact = selection != null) { open(route) }
        }
    }
    if (holdings.rows.isEmpty()) Text(stringResource(when {
        holdings.failed -> R.string.asset_library_incomplete
        !holdings.loaded -> R.string.asset_library_loading
        else -> R.string.asset_library_no_pins
    }), color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun rememberSporeInventory(model: WalletModel, routes: List<SporeRoute>, cache: AssetBrowseCache,
    selectedSpore: String?): AssetInventory<Pair<SporeRoute, SporeHolding>> {
    val wallet = model.walletLibrary.active
    val profile = model.profile
    val account = model.accounts.selectedIndex
    val revision = cache.refreshRevision
    val toCheck = routes.filter { it.id != selectedSpore }
    if (toCheck.isNotEmpty() && model.foreground && !cache.refreshing) LaunchedEffect(wallet, profile, account, toCheck, cache, revision) {
        while (true) {
            for (route in toCheck) cache.checkSpore(model, route, revision)
            delay(8_000)
        }
    }
    return AssetInventory(rows = routes.mapNotNull { route -> cache.spores[route.id]?.owned?.let { route to it } },
        loaded = routes.isNotEmpty() && routes.all { it.id in cache.spores },
        failed = routes.any { cache.spores[it.id]?.failed == true })
}

@Composable
private fun CollectibleTile(model: WalletModel, route: SporeRoute, holding: SporeHolding, pinned: Boolean,
    modifier: Modifier, wide: Boolean, selected: Boolean = false, compact: Boolean = false,
    identity: LibraryAssetIdentity? = null, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val tag = "wallet-library-spore-${route.id}"
    val chain = if (holding.stemOwned) "Stem" else "CKB"
    if (compact) {
        AssetArtworkRow(modifier, tag, route.label, chain, pinned, selected, open, identity = identity) {
            CollectiblePreview(model, route, holding, Modifier.fillMaxSize(), thumbnail = true)
        }
    } else Surface(modifier, shape = MaterialTheme.shapes.large, color = if (selected) colors.surfaceVariant else colors.surfaceContainer) {
        Column(Modifier.fillMaxWidth().testTag(tag).assetSelection(selected)
            .walletDetailLink(tag, open).padding(CardInsets), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            CollectiblePreview(model, route, holding, Modifier.fillMaxWidth()
                .then(if (wide) Modifier.height(100.dp) else Modifier.heightIn(max = 124.dp).aspectRatio(1f)))
            Text(route.label, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (identity?.chain?.label != chain) Text(chain, color = MaterialTheme.colorScheme.onSurfaceVariant)
            identity?.let { PaymentAssetIdentity(it.hash, it.chain) }
            if (pinned) Text(stringResource(R.string.asset_library_pinned), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary)
            holding.metadata.clusterId?.let {
                Text(stringResource(R.string.asset_library_collection, "${it.take(12)}…${it.takeLast(6)}"), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun AssetArtworkRow(modifier: Modifier, tag: String, title: String, detail: String, pinned: Boolean, selected: Boolean,
    open: () -> Unit, identity: LibraryAssetIdentity? = null, preview: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(modifier) {
        Row(Modifier.fillMaxWidth().testTag(tag).assetSelection(selected).walletDetailLink(tag, open)
            .heightIn(min = ControlHeight).padding(vertical = 6.dp, horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                if (identity?.chain?.label != detail) Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                identity?.let { PaymentAssetIdentity(it.hash, it.chain) }
                if (pinned) Text(stringResource(R.string.asset_library_pinned), style = MaterialTheme.typography.labelMedium,
                    color = colors.primary)
            }
            Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { preview() }
            WalletGlyph(R.drawable.stemkey_ic_caret_right, 16.dp, color = colors.onSurfaceVariant)
        }
        HorizontalDivider(color = colors.outlineVariant)
    }
}

@Composable
private fun AssetRefreshButton(model: WalletModel, cache: AssetBrowseCache, tag: String,
    subject: AssetBrowseSelection? = null, refresh: () -> Unit) {
    val label = stringResource(R.string.asset_library_retry)
    val working = cache.refreshing && cache.refreshSubject == subject
    val state = assetRefreshStatus(cache, subject)
    WalletIconButton(refresh, Modifier.testTag(tag).semantics {
        contentDescription = label
        liveRegion = LiveRegionMode.Polite
        if (state != null) stateDescription = state
    }, enabled = model.account != null && model.foreground && !model.busy && !cache.refreshing) {
        if (working && LocalWalletMotionEnabled.current) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        else WalletGlyph(if (working) R.drawable.stemkey_ic_spinner_gap else R.drawable.stemkey_ic_arrows_clockwise)
    }
}

@Composable
private fun assetRefreshStatus(cache: AssetBrowseCache, subject: AssetBrowseSelection?): String? = when {
    cache.refreshSubject != subject -> null
    cache.refreshing -> stringResource(R.string.asset_library_refreshing)
    cache.refreshSucceeded == false -> stringResource(R.string.asset_library_incomplete)
    cache.refreshSucceeded == true -> stringResource(R.string.asset_library_refreshed)
    else -> null
}

@Composable
private fun AssetRefreshFailure() {
    val color = MaterialTheme.colorScheme.error
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        WalletGlyph(R.drawable.stemkey_ic_warning, 16.dp, color = color)
        Text(stringResource(R.string.asset_library_incomplete), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = color, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun AssetDetailHeading(title: String, subtitle: String?, backLabel: String, inPane: Boolean, back: () -> Unit,
    model: WalletModel, cache: AssetBrowseCache, subject: AssetBrowseSelection?, token: BridgeToken? = null, route: SporeRoute? = null) {
    if (!inPane) {
        if (subject == null) {
            PageHeading(title, subtitle, backLabel, !model.busy, back)
            return
        }
        val scope = key(cache, subject) { rememberCoroutineScope() }
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { UpLink(backLabel, !model.busy, back) }
                AssetRefreshButton(model, cache, "asset-detail-refresh-action", subject) {
                    scope.launch {
                        cache.refresh(model, readCapped = subject.kind == ShowcaseKind.CAPPED_TOKEN,
                            readCollectibles = subject.kind == ShowcaseKind.NATIVE_COLLECTIBLE,
                            routes = listOfNotNull(route), tokens = listOfNotNull(token), subject = subject)
                    }
                }
            }
            Heading(title, subtitle)
        }
        if (cache.refreshSubject == subject && cache.refreshSucceeded == false) AssetRefreshFailure()
        return
    }
    val close = stringResource(R.string.activity_close_details)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f).padding(top = 6.dp)) { Heading(title, subtitle, compact = true) }
        WalletIconButton(back, Modifier.testTag("asset-close-detail").semantics { contentDescription = close }) {
            WalletGlyph(R.drawable.stemkey_ic_x)
        }
    }
}

@Composable
internal fun TokenDetail(model: WalletModel, token: BridgeToken, modifier: Modifier, cache: AssetBrowseCache,
    inPane: Boolean, send: (RecipientChain) -> Unit, receive: (RecipientChain) -> Unit, activity: () -> Unit, back: () -> Unit) {
    val recent = model.activeReceipts().filter { it.token?.id == token.id }.take(6)
    val pinned = token.id in model.pinnedAssets(ShowcaseKind.TOKEN)
    val locale = walletLocale()
    val scroll = key(token.id) { rememberScrollState() }
    Page(modifier.testTag("wallet-token-detail"), compact = inPane, scrollState = scroll) {
        AssetDetailHeading(token.symbol, "xUDT", stringResource(R.string.back_assets), inPane, back, model, cache,
            AssetBrowseSelection(ShowcaseKind.TOKEN, token.id), token = token)
        val chains = listOf(RecipientChain.STEM, RecipientChain.CKB)
        val balances = chains.map { rememberTokenBalance(model, token, it, cache = cache) }
        val numberStyle = MaterialTheme.typography.titleMedium
        val unitStyle = MaterialTheme.typography.bodySmall
        val amounts = balances.map { entry ->
            val number = entry.units?.let { localizedDecimal(decimalUnits(it, token.decimals), locale) } ?: "—"
            WalletAmount(number, token.symbol, numberStyle)
        }
        val columns = rememberAmountColumns(amounts, unitStyle)
        Column {
            for ((index, chain) in chains.withIndex()) key(chain) {
                val balance = balances[index]
                val held = balance.units?.let { it != "0" } == true && balance.error == null
                val availability = rememberAssetSendAvailability(model, chain, PaymentAsset(PaymentAssetKind.TOKEN, token.id), held,
                    refreshRevision = cache.refreshRevision)
                TokenNetworkRow(chain, balance, amounts[index], columns, model.busy, model.account != null,
                    send = { send(chain) }, receive = { receive(chain) },
                    availability = availability.takeIf { held })
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
        BridgedTokenIdentity(token, model.explorers())
        PreferenceRow(stringResource(R.string.collectible_activity), icon = R.drawable.stemkey_ic_list_bullets, action = activity)
        WalletTextButton(onClick = { model.toggleAssetPin(ShowcaseKind.TOKEN, token.id) }, enabled = !model.busy,
            icon = if (pinned) R.drawable.stemkey_ic_push_pin_slash else R.drawable.stemkey_ic_push_pin) {
            Text(stringResource(if (pinned) R.string.asset_library_unpin else R.string.asset_library_pin))
        }
        Alert(model.showcaseIssue ?: model.error)
        if (recent.isNotEmpty()) {
            Heading(stringResource(R.string.asset_library_activity))
            for (receipt in recent) AssetReceiptRow(receipt) { model.showReceipt(receipt.id) }
        }
    }
}

@Composable
internal fun TokenNetworkRow(chain: RecipientChain, balance: TokenBalanceView, amount: WalletAmount, columns: AmountColumns,
    busy: Boolean, canReceive: Boolean, send: () -> Unit, receive: () -> Unit, availability: AssetSendAvailability? = null) {
    val sendLabel = stringResource(R.string.send)
    val sendAction = stringResource(if (chain == RecipientChain.CKB) R.string.send_ckb else R.string.send_stem)
    val receiveLabel = stringResource(R.string.receive)
    val receiveAction = stringResource(R.string.receive_on_chain, chain.label)
    val status = when {
        balance.error != null -> stringResource(R.string.asset_library_balance_unknown)
        balance.units == null -> stringResource(R.string.balance_checking)
        else -> null
    }
    val summary: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChainMark(chain)
                WalletAmountRow(chain.label, amount, columns, Modifier.weight(1f),
                    labelStyle = MaterialTheme.typography.titleSmall, labelIsPrimary = true,
                    spokenAmount = if (balance.units == null) checkNotNull(status) else "${amount.number} ${amount.unit}")
            }
            if (balance.error != null) Alert(balance.error)
            else if (status != null) Text(status, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (availability != null) {
                AssetSendAvailabilityLine(availability, amount.unit, enabled = !busy)
            }
        }
    }
    val actions: @Composable () -> Unit = {
        WalletActionPair(sendLabel, receiveLabel, withIcons = true,
            first = { width ->
                WalletPrimaryButton(sendLabel, onClick = send,
                    modifier = width.semantics { onClick(label = sendAction, action = null) },
                    enabled = !busy && balance.error == null && balance.units?.let { it != "0" } == true && availability?.canSend == true,
                    icon = R.drawable.stemkey_ic_arrow_up_right)
            },
            second = { width ->
                WalletSecondaryButton(onClick = receive,
                    modifier = width.semantics { onClick(label = receiveAction, action = null) },
                    enabled = !busy && canReceive, icon = R.drawable.stemkey_ic_arrow_down_left) { Text(receiveLabel) }
            })
    }
    BoxWithConstraints(Modifier.fillMaxWidth().testTag("wallet-token-${chain.profileKey}").padding(vertical = 7.dp)) {
        if (maxWidth >= 600.dp && LocalDensity.current.fontScale <= 1.2f) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { summary() }
                Box(Modifier.weight(1f)) { actions() }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                summary()
                actions()
            }
        }
    }
}

@Composable
internal fun AssetUnavailable(modifier: Modifier, back: () -> Unit) {
    Page(modifier) {
        PageHeading(stringResource(R.string.asset_library_unavailable), stringResource(R.string.activity_asset_unavailable),
            stringResource(R.string.back_link), back = back)
    }
}

@Composable
internal fun AssetLookupPage(modifier: Modifier, pending: Boolean, failed: Boolean, retry: () -> Unit, back: () -> Unit) {
    Page(modifier) {
        PageHeading(stringResource(if (pending) R.string.asset_library_loading else R.string.asset_library_unavailable),
            backLabel = stringResource(R.string.back_assets), back = back)
        if (!pending) {
            Text(stringResource(if (failed) R.string.asset_library_incomplete else R.string.activity_asset_unavailable),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Secondary(stringResource(R.string.asset_library_retry), true, R.drawable.stemkey_ic_arrows_clockwise, retry)
        }
    }
}

private fun tokenAmount(units: String, token: BridgeToken, locale: java.util.Locale): String =
    "${localizedDecimal(units.toBigDecimal().movePointLeft(token.decimals).stripTrailingZeros().toPlainString(), locale)} ${token.symbol}"
