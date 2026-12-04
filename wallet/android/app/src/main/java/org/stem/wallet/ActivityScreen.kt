package org.stem.wallet

import androidx.activity.compose.BackHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.math.BigInteger
import java.text.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal sealed interface ActivityListItem {
    val key: String
    val timestamp: Long?
    val directionUnresolved: Boolean

    data class Local(val receipt: Receipt, override val timestamp: Long? = receipt.recordedAtMs,
        val direction: ActivityDirection? = receipt.recordedDirection()) : ActivityListItem {
        override val key get() = activityRowKey(receipt.activityChain, receipt.id)
        override val directionUnresolved get() = direction == null
    }

    data class Chain(val indexed: IndexedActivity, val walletReceipt: Receipt? = null) : ActivityListItem {
        override val key get() = activityRowKey(indexed.chain, indexed.effect.id)
        override val timestamp get() = indexed.effect.timestampMs?.takeIf { it > 0 }
        override val directionUnresolved get() = indexed.effect.directionUnresolved
    }
}

private fun activityRowKey(chain: ActivityChain, id: String) = "chain-${chain.name}-${parseActivityId(id) ?: id}"

internal data class ActivitySection(val pending: Boolean, val day: LocalDate?)
internal data class ActivityPlacement(val section: ActivitySection, val timestamp: Long?)
internal data class ActivitySelection(val row: IndexedActivity, val asset: ActivityAsset?, val allAccounts: Boolean) {
    val detailState = IndexedActivityState()
}

internal class IndexedActivityState {
    val scroll = ScrollState(0)
    var assets by mutableStateOf<List<ActivityAccountAssets>?>(null)
    var relatedAsset by mutableStateOf<ActivityAsset?>(null)
}

internal fun IndexedActivity.matchesReceipt(receipt: Receipt): Boolean =
    chain == receipt.activityChain && effect.id == parseActivityId(receipt.id)

internal fun activityPlacements(entries: List<ActivityListItem>, zone: ZoneId,
    previous: Map<String, ActivityPlacement>): Map<String, ActivityPlacement> = entries.associate { entry ->
    entry.key to (previous[entry.key] ?: run {
        val pending = entry is ActivityListItem.Local && entry.receipt.pending
        val day = if (pending) null else entry.timestamp?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
        ActivityPlacement(ActivitySection(pending, day), entry.timestamp)
    })
}

internal fun activitySections(entries: List<ActivityListItem>, placements: Map<String, ActivityPlacement>): Map<ActivitySection, List<ActivityListItem>> =
    entries.sortedWith(compareByDescending<ActivityListItem> { placements.getValue(it.key).section.pending }
        .thenByDescending { placements.getValue(it.key).timestamp }).groupBy { placements.getValue(it.key).section }

internal class ActivityBrowser {
    private data class ObservedType(val account: Int, val asset: ActivityAsset)

    var detail by mutableStateOf<ActivitySelection?>(null)
    var chain by mutableStateOf<ActivityChain?>(null)
    var allAccounts by mutableStateOf(false)
    var direction by mutableStateOf(ActivityDirection.ANY)
    var pendingOnly by mutableStateOf(false)
    var showSearch by mutableStateOf(false)
    var searchText by mutableStateOf("")
    var transactionId by mutableStateOf<String?>(null)
        private set
    var searchPaused by mutableStateOf(false)
    val generalHistory = ActivityHistory()
    var assetFilter by mutableStateOf<ActivityAssetFilter?>(null)
        private set
    private var observedTypes by mutableStateOf<List<ObservedType>>(emptyList())

    fun rememberCkbTypes(groups: List<ActivityAccountAssets>) {
        val checked = groups.flatMap { group ->
            group.changes.mapNotNull { change ->
                change.historyAsset?.takeIf { it.ckbCellCount && (it.ckbType?.optString("args")?.length ?: 0) <= 32 * 1024 }
                    ?.let { ObservedType(group.account.index, it) }
            }
        }
        if (checked.isNotEmpty()) observedTypes = (checked + observedTypes).distinctBy { it.account to it.asset.id }.take(64)
    }

    fun observedCkbTypes(account: Int?): List<ActivityAsset> =
        observedTypes.filter { account == null || it.account == account }.map(ObservedType::asset)

    fun filterAsset(asset: ActivityAsset?) {
        if (assetFilter?.asset != asset) assetFilter = asset?.let { ActivityAssetFilter(it) }
        if (asset != null) transactionId = null
        searchPaused = false
    }

    fun filterTransaction(id: String?) {
        if (id != null) assetFilter = null
        transactionId = id
        searchPaused = false
    }

    fun clearFilters() {
        chain = null
        direction = ActivityDirection.ANY
        pendingOnly = false
        assetFilter = null
        transactionId = null
        searchPaused = false
    }

    fun forAccountChange(fixedChain: ActivityChain? = null) = ActivityBrowser().also { next ->
        next.chain = fixedChain ?: chain
        next.allAccounts = fixedChain == null && allAccounts
        next.direction = direction
        next.pendingOnly = fixedChain == null && pendingOnly
        next.showSearch = showSearch
        next.searchText = searchText
        next.transactionId = transactionId
        val asset = assetFilter?.asset
        next.filterAsset(asset?.takeIf { fixedChain == null || it.fixedChain == null || it.fixedChain == fixedChain })
        next.searchPaused = searchPaused
        if (fixedChain == null) next.observedTypes = observedTypes
    }

}

private const val MAX_ACTIVITY_SEARCH_LENGTH = 160

@Composable
internal fun expandedWalletLayout(): Boolean = LocalConfiguration.current.screenWidthDp >= 840

@Composable
internal fun ActivityWorkspace(expanded: Boolean, detailOpen: Boolean, compact: Modifier, detailMotionKey: String?,
    timeline: @Composable (Modifier) -> Unit, detail: @Composable (Modifier) -> Unit) {
    val focus = remember { WalletDetailFocus() }
    if (!expanded) {
        if (detailOpen) detail(compact.walletDetailEntrance(detailMotionKey))
        else WalletDetailList(focus, detailOpen) { timeline(compact) }
        return
    }
    Row(Modifier.widthIn(max = 1360.dp).fillMaxSize().testTag("activity-two-pane")) {
        Box(Modifier.weight(.94f).fillMaxHeight().clipToBounds().testTag("activity-list-pane")) {
            WalletDetailList(focus, detailOpen) { timeline(Modifier.fillMaxSize()) }
        }
        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Box(Modifier.weight(1.06f).fillMaxHeight().clipToBounds().testTag("activity-detail-pane")) {
            if (detailOpen) detail(Modifier.fillMaxSize().walletDetailEntrance(detailMotionKey))
            else Column(Modifier.padding(horizontal = PageGutter, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Heading(stringResource(R.string.transaction_details), compact = true)
                Text(stringResource(R.string.activity_choose_transaction), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun LazyListScope.activityAssetMatches(search: ActivityAssetSearch, matches: List<ActivityAsset>, native: ActivityAssetResults?,
    ckb: ActivityAssetResults?, exactId: String?, fixedChain: ActivityChain?,
    retryNative: () -> Unit, retryCkb: () -> Unit, select: (ActivityAsset) -> Unit) {
    val stemLoading = fixedChain != ActivityChain.CKB && (search.nativeTokens || search.nativeCollectibles) && native == null
    val ckbLoading = fixedChain != ActivityChain.STEM && search.loadCkb != null && ckb == null
    val loading = stemLoading || ckbLoading
    val typeChoices = if (matches.isEmpty() && exactId != null && !loading && fixedChain != ActivityChain.CKB) {
        listOfNotNull(
            exactId.takeIf { search.nativeTokens }?.let { ActivityAsset.unidentifiedStem(it, collectible = false) },
            exactId.takeIf { search.nativeCollectibles }?.let { ActivityAsset.unidentifiedStem(it, collectible = true) },
        )
    } else emptyList()
    if (stemLoading || native?.incomplete == true) item(key = "activity-asset-availability") {
        Column {
            Text(stringResource(if (stemLoading) R.string.activity_asset_loading else R.string.activity_asset_incomplete),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!stemLoading) WalletTextButton(onClick = retryNative, icon = R.drawable.stemkey_ic_arrows_clockwise) {
                Text(stringResource(R.string.activity_asset_retry))
            }
        }
    }
    if (ckbLoading || ckb?.incomplete == true) item(key = "activity-ckb-type-availability") {
        Column {
            Text(stringResource(if (ckbLoading) R.string.activity_ckb_types_loading else R.string.activity_ckb_types_incomplete),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!ckbLoading) WalletTextButton(onClick = retryCkb, icon = R.drawable.stemkey_ic_arrows_clockwise) {
                Text(stringResource(R.string.activity_ckb_types_retry))
            }
        }
    }
    if (matches.isEmpty() && exactId == null && !loading && native?.incomplete != true && ckb?.incomplete != true) item(key = "activity-asset-no-matches") {
        Text(stringResource(R.string.activity_no_asset_matches), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    items(matches, key = { "activity-asset-${it.searchKey}" }) { entry ->
        val type = stringResource(when {
            entry.ckbCellCount -> R.string.activity_asset_cell_type
            entry.collectible -> R.string.activity_asset_collectible
            else -> R.string.activity_asset_token
        })
        val chain = (fixedChain ?: entry.fixedChain)?.label ?: stringResource(R.string.activity_asset_both_chains)
        ActivityLedgerRow("activity-asset-option-${entry.id}", isSelected = false, open = { select(entry) }) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(if (entry.title == entry.label) entry.title else "${entry.title} · ${entry.label}",
                    style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("$type · $chain", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                if (!entry.ckbCellCount) Text(entry.shortId, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            WalletGlyph(R.drawable.stemkey_ic_caret_right, 16.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (typeChoices.isNotEmpty()) item(key = "activity-unknown-asset") {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.activity_type_hash_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
            for (entry in typeChoices) {
                Secondary(stringResource(if (entry.collectible) R.string.activity_search_stem_collectible else R.string.activity_search_stem_token),
                    icon = if (entry.collectible) R.drawable.stemkey_ic_image_square else R.drawable.stemkey_ic_coins) {
                    select(entry)
                }
            }
        }
    }
}

internal class ActivityAssetFilter(val asset: ActivityAsset, val history: ActivityHistory = ActivityHistory())

internal data class ActivityLoadFailure(val message: String, val older: Boolean)

internal class ActivityHistory {
    val history = mutableStateMapOf<Pair<Boolean, ActivityChain>, ChainHistory>()
    val errors = mutableStateMapOf<Pair<Boolean, ActivityChain>, ActivityLoadFailure>()
    val loading = mutableStateMapOf<Pair<Boolean, ActivityChain>, Unit>()
    val lightSync = mutableStateMapOf<Pair<Boolean, ActivityChain>, Pair<String, String>>()
    private val requests = mutableMapOf<Pair<Boolean, ActivityChain>, Mutex>()

    suspend fun findOlder(loader: suspend (ActivityChain, Boolean, ChainHistory?) -> ChainHistory,
        scope: Boolean, chain: ActivityChain, id: String?) {
        val key = scope to chain
        while (key !in errors && hasOlderMatchCandidates(scope, chain, id)) {
            val previous = history[key]
            load(loader, scope, chain, older = true)
            if (history[key] === previous) return
        }
    }

    fun hasOlderMatchCandidates(scope: Boolean, chain: ActivityChain, id: String?): Boolean =
        history[scope to chain]?.let { it.hasMore && (id == null || it.rows().none { row -> row.effect.id == id }) } == true

    suspend fun retry(loader: suspend (ActivityChain, Boolean, ChainHistory?) -> ChainHistory, scope: Boolean, chain: ActivityChain) {
        val failure = errors[scope to chain] ?: return
        load(loader, scope, chain, refresh = !failure.older, older = failure.older)
    }

    suspend fun load(loader: suspend (ActivityChain, Boolean, ChainHistory?) -> ChainHistory,
        scope: Boolean, chain: ActivityChain, refresh: Boolean = false, older: Boolean = false) {
        val key = scope to chain
        requests.getOrPut(key) { Mutex() }.withLock {
            val previous = history[key]
            if ((older && previous?.hasMore != true) || (!older && !refresh && previous != null)) return@withLock
            loading[key] = Unit
            try {
                val next = loader(chain, scope, previous.takeIf { older })
                check(previous == null || next.anchor.height >= previous.anchor.height) { NODE_CATCHING_UP }
                check(!older || next.anchor == previous?.anchor) { "Activity coverage changed. Refresh to continue." }
                next.rows()
                history[key] = next
                errors.remove(key)
                lightSync.remove(key)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (progress: CkbLightSyncing) {
                lightSync[key] = progress.processed to progress.tip
                errors.remove(key)
            } catch (unavailable: Exception) {
                lightSync.remove(key)
                val message = unavailable.message?.take(200)?.takeIf(String::isNotBlank) ?: "Activity is temporarily unavailable."
                errors[key] = ActivityLoadFailure(message, older)
            } finally {
                loading.remove(key)
            }
        }
    }
}

@Composable
internal fun WalletActivity(model: WalletModel, state: ActivityBrowser, modifier: Modifier, scroll: LazyListState,
    asset: ActivityAsset? = null, back: (() -> Unit)? = null, selectedKey: String? = null, backLabel: String? = null,
    openReceipt: (String) -> Unit = { model.showActivityReceipt(it, state.allAccounts) }, openIndexed: (IndexedActivity) -> Unit) {
    val local by remember(model, state) {
        derivedStateOf { model.activityReceipts(state.allAccounts) }
    }
    val search by remember(model, model.profile, state, asset) {
        derivedStateOf { if (asset == null) model.activityAssetSearch(state.allAccounts) else null }
    }
    val accountNames = if (state.allAccounts) model.accounts.entries.associate { it.index to it.displayName() } else emptyMap()
    AccountActivity(state, modifier, scroll, connected = model.profile != null, multipleAccounts = model.accounts.entries.size > 1,
        local = local, loader = model::loadActivity, asset = asset, back = back, assetSearch = search,
        openReceipt = { openReceipt(it.id) }, openIndexed = openIndexed, selectedKey = selectedKey,
        accountNames = accountNames, recheckBalance = model::recheckAccountBalances, canFilterPending = asset == null,
        backLabel = backLabel, ckbLightProgress = model.ckbLightProgress)
}

@Composable
internal fun AccountActivity(state: ActivityBrowser, modifier: Modifier, scroll: LazyListState, connected: Boolean,
    multipleAccounts: Boolean, local: List<Receipt>, loader: suspend (ActivityChain, Boolean, ChainHistory?, ActivityAsset?) -> ChainHistory,
    fixedChain: ActivityChain? = null, asset: ActivityAsset? = null, back: (() -> Unit)? = null,
    openReceipt: (Receipt) -> Unit = {}, accountNames: Map<Int, String> = emptyMap(),
    assetSearch: ActivityAssetSearch? = null, recheckBalance: (suspend () -> AccountRecheck)? = null, selectedKey: String? = null,
    canFilterPending: Boolean = false, backLabel: String? = null, readOnly: Boolean = false,
    ckbLightProgress: Pair<String, String>? = null,
    openIndexed: (IndexedActivity) -> Unit) {
    val coroutine = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val filter = state.assetFilter
    val activeAsset = asset ?: filter?.asset
    val historiesForAsset = filter?.history ?: state.generalHistory
    val read: suspend (ActivityChain, Boolean, ChainHistory?) -> ChainHistory = { chain, scope, previous ->
        loader(chain, scope, previous, activeAsset)
    }
    val fixed = fixedChain ?: activeAsset?.fixedChain
    val selected = fixed ?: state.chain
    val chains = selected?.let(::listOf) ?: ActivityChain.entries
    val allAccounts = state.allAccounts
    val ckbScope = allAccounts to ActivityChain.CKB
    val lightScan = historiesForAsset.lightSync[ckbScope]
    val ckbProgress = lightScan ?: ckbLightProgress
    val ckbSyncing = ckbProgress != null && ActivityChain.CKB in chains
    var filtersOpen by rememberSaveable { mutableStateOf(false) }
    val pendingOnly = canFilterPending && state.pendingOnly
    val query = state.transactionId
    val hasFilters = (fixedChain == null && asset?.fixedChain == null && state.chain != null) ||
        state.direction != ActivityDirection.ANY || pendingOnly || filter != null || query != null
    val draft = state.searchText
    val editing = state.showSearch && draft.isNotBlank()
    val draftTooLong = draft.length > MAX_ACTIVITY_SEARCH_LENGTH
    val draftId = draft.takeUnless { draftTooLong }?.let(::parseActivityId)
    val searchAssets = assetSearch?.takeIf { editing && !draftTooLong }
    val assetChain = fixedChain ?: asset?.fixedChain ?: state.chain
    val direction = state.direction
    val searchOlder = query != null || activeAsset != null || direction != ActivityDirection.ANY
    val loadNative = assetChain != ActivityChain.CKB && assetSearch != null && (assetSearch.nativeTokens || assetSearch.nativeCollectibles)
    val loadCkb = assetSearch?.loadCkb?.takeIf { assetChain != ActivityChain.STEM }
    val canUseCkbScript = loadCkb != null && !pendingOnly
    var enteringCkbScript by remember(state) { mutableStateOf(false) }
    var nativeAssets by remember(state, allAccounts, loadNative) { mutableStateOf<ActivityAssetResults?>(null) }
    var nativeRetry by remember(state, allAccounts) { mutableIntStateOf(0) }
    var ckbAssets by remember(state, allAccounts, loadCkb != null, state.showSearch) { mutableStateOf<ActivityAssetResults?>(null) }
    var ckbRetry by remember(state, allAccounts) { mutableIntStateOf(0) }
    LaunchedEffect(searchAssets != null, allAccounts, loadNative, nativeRetry) {
        if (searchAssets != null && loadNative && nativeAssets == null) {
            nativeAssets = try {
                checkNotNull(assetSearch).loadNative(allAccounts)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ActivityAssetResults(emptyList(), incomplete = true)
            }
        }
    }
    LaunchedEffect(searchAssets != null, allAccounts, loadCkb != null, ckbRetry, state.showSearch) {
        if (searchAssets != null && loadCkb != null && ckbAssets == null) {
            ckbAssets = try {
                loadCkb(allAccounts)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ActivityAssetResults(emptyList(), incomplete = true)
            }
        }
    }
    val matches = remember(searchAssets, nativeAssets, ckbAssets, draft, assetChain) {
        if (searchAssets == null) emptyList() else matchActivityAssets((nativeAssets?.assets.orEmpty() + ckbAssets?.assets.orEmpty() + searchAssets.known)
            .filter { assetChain == null || it.fixedChain == null || it.fixedChain == assetChain }, draft)
    }
    var refreshRequest by remember(state) { mutableIntStateOf(0) }
    var handledRefresh by remember(state) { mutableIntStateOf(0) }
    var retryChain by remember(historiesForAsset, selected, allAccounts) { mutableStateOf<ActivityChain?>(null) }
    var recheckStatus by remember(state, historiesForAsset, selected, allAccounts) { mutableStateOf<AccountRecheck?>(null) }
    val rechecking = refreshRequest != handledRefresh
    fun closeSearch() {
        state.showSearch = false
        state.searchText = ""
        focus.clearFocus()
        keyboard?.hide()
    }
    fun finishSearch() {
        closeSearch()
        coroutine.launch { scroll.scrollToItem(0) }
    }
    fun toggleSearch() {
        if (state.showSearch) closeSearch() else state.showSearch = true
        coroutine.launch { scroll.scrollToItem(0) }
    }
    fun applyTransaction(id: String) {
        if (state.detail?.row?.effect?.id != id) state.detail = null
        state.filterTransaction(id)
        finishSearch()
    }
    fun applyAsset(chosen: ActivityAsset) {
        if (filter?.asset != chosen) state.detail = null
        state.filterAsset(chosen)
        finishSearch()
    }
    fun submitSearch() {
        when {
            draftId != null -> applyTransaction(draftId)
            matches.size == 1 && (!loadNative || nativeAssets?.incomplete == false) &&
                (loadCkb == null || ckbAssets?.incomplete == false) -> applyAsset(matches.single())
            else -> focus.clearFocus()
        }
    }
    BackHandler(enabled = (state.showSearch || filtersOpen) && selectedKey == null) {
        if (state.showSearch) closeSearch() else filtersOpen = false
    }
    LaunchedEffect(historiesForAsset, selected, allAccounts, connected, pendingOnly, query, editing, direction,
        state.searchPaused, refreshRequest, retryChain, ckbSyncing) {
        if (connected && !pendingOnly) coroutineScope {
            val retry = retryChain
            if (retry != null) {
                try { historiesForAsset.retry(read, allAccounts, retry) } finally { retryChain = null }
                return@coroutineScope
            }
            if (rechecking) {
                val balances = recheckBalance?.let { check -> async { check() } }
                val historyChecks = chains.filterNot { ckbSyncing && it == ActivityChain.CKB }.map { chain ->
                    async {
                        historiesForAsset.load(read, allAccounts, chain, refresh = true)
                        (allAccounts to chain) !in historiesForAsset.errors
                    }
                }.awaitAll()
                val balanceCheck = balances?.await()
                if (balanceCheck != null) {
                    recheckStatus = when {
                        historyChecks.all { it } && balanceCheck == AccountRecheck.CHECKED -> AccountRecheck.CHECKED
                        historyChecks.any { it } || balanceCheck != AccountRecheck.UNAVAILABLE -> AccountRecheck.PARTIAL
                        else -> AccountRecheck.UNAVAILABLE
                    }
                }
                handledRefresh = refreshRequest
            }
            for (chain in chains) launch {
                if (ckbSyncing && chain == ActivityChain.CKB) return@launch
                if (!rechecking && (allAccounts to chain) !in historiesForAsset.errors) historiesForAsset.load(read, allAccounts, chain)
                if (searchOlder && !editing && !state.searchPaused) {
                    historiesForAsset.findOlder(read, allAccounts, chain, query)
                }
            }
        }
    }

    LaunchedEffect(historiesForAsset, ckbScope, connected, pendingOnly, ActivityChain.CKB in chains, lightScan != null) {
        if (connected && !pendingOnly && ActivityChain.CKB in chains && lightScan != null) {
            while (ckbScope in historiesForAsset.lightSync) {
                delay(2500)
                historiesForAsset.load(read, allAccounts, ActivityChain.CKB, refresh = true)
            }
        }
    }

    val histories = if (pendingOnly) emptyList() else chains.mapNotNull { historiesForAsset.history[allAccounts to it] }
    val indexed = remember(histories) { histories.flatMap(ChainHistory::rows) }
    val entries = remember(local, indexed, selected, direction, query, activeAsset, editing, allAccounts, pendingOnly) {
        val scoped = if (pendingOnly) local.filter(Receipt::pending) else local
        val receipts = if (activeAsset == null) scoped else scoped.filter(activeAsset::receiptMatches)
        activityItems(receipts, indexed, selected, direction, query, allAccounts, preferIndexed = activeAsset != null, asset = activeAsset)
    }
    val initialLoad = connected && chains.any { chain ->
        val key = allAccounts to chain
        key !in historiesForAsset.history && key !in historiesForAsset.errors && (!ckbSyncing || chain != ActivityChain.CKB)
    }
    val hasOlder = histories.any(ChainHistory::hasMore)
    val remaining = if (pendingOnly || !searchOlder) emptyList() else chains.filter { historiesForAsset.hasOlderMatchCandidates(allAccounts, it, query) }
    val canSearchOlder = remaining.any { allAccounts to it !in historiesForAsset.errors }
    val partial = histories.size != chains.size || histories.any { it.chain == ActivityChain.STEM && it.coveredFrom == null }
    val empty = when {
        editing -> null
        pendingOnly -> stringResource(R.string.activity_no_pending)
        ckbSyncing -> null
        initialLoad -> stringResource(R.string.loading_chain_activity)
        searchOlder && canSearchOlder && !state.searchPaused -> null
        partial && connected -> stringResource(R.string.no_available_history)
        hasOlder && (query == null || remaining.isNotEmpty()) -> stringResource(R.string.no_matches_loaded)
        searchOlder -> stringResource(R.string.no_matching_transactions)
        else -> stringResource(R.string.no_transactions)
    }
    val groupingKey = remember(activeAsset, selected, allAccounts, direction, query, refreshRequest, pendingOnly) { Any() }
    val canRecheck = connected && !rechecking && retryChain == null && chains.none { allAccounts to it in historiesForAsset.loading }
    val assetSubtitle = selected?.let { chain ->
        activeAsset?.typeHash(chain)?.takeIf(String::isNotBlank)?.let { "${chain.label} · ${shortAssetId(it)}" }
    }
    val wide = expandedWalletLayout()
    val filterEditor: @Composable () -> Unit = {
        if (state.showSearch) {
            Column(Modifier.fillMaxWidth().testTag("activity-search-panel").padding(bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Field(stringResource(R.string.activity_find), draft, { state.searchText = it.take(MAX_ACTIVITY_SEARCH_LENGTH + 1) },
                    autoCorrect = false, onSearch = ::submitSearch, isError = draftTooLong,
                    leadingIcon = R.drawable.stemkey_ic_magnifying_glass,
                    placeholder = stringResource(if (assetSearch == null) R.string.activity_find_id_hint else R.string.activity_find_hint),
                    clearSearch = { state.searchText = "" })
                val issue = when {
                    draftTooLong -> stringResource(R.string.activity_find_too_long, MAX_ACTIVITY_SEARCH_LENGTH)
                    editing && assetSearch == null && draftId == null -> stringResource(R.string.full_transaction_id)
                    else -> null
                }
                if (issue != null) Text(issue, color = if (draftTooLong) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        if (filtersOpen) {
            Column(Modifier.fillMaxWidth().testTag("activity-filters-panel").padding(bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (fixed == null) ActivityChoices {
                    ActivityChip(stringResource(R.string.all_chains), selected == null, { state.chain = null }, tag = "activity-filter-any")
                    for (chain in ActivityChain.entries) {
                        ActivityChip(chain.label, selected == chain, { state.chain = chain }, tag = "activity-filter-${chain.name.lowercase()}")
                    }
                } else Text(fixed.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (multipleAccounts) ActivityChoices {
                    ActivityChip(stringResource(R.string.this_account), !allAccounts, { state.allAccounts = false }, tag = "activity-scope-current")
                    ActivityChip(stringResource(R.string.all_accounts), allAccounts, { state.allAccounts = true }, tag = "activity-scope-all")
                }
                ActivityChoices {
                    for (choice in ActivityDirection.entries) {
                        ActivityChip(directionText(choice), direction == choice, onClick = {
                            if (choice != direction) state.searchPaused = false
                            state.direction = choice
                        }, tag = "activity-direction-${choice.name.lowercase()}", icon = choice.glyph)
                    }
                }
                if (canFilterPending) {
                    WalletFilterChip(pendingOnly, { state.pendingOnly = !pendingOnly },
                        label = { Text(stringResource(R.string.activity_pending)) },
                        modifier = Modifier.testTag("activity-filter-pending"))
                }
                if (canUseCkbScript) DetailsDisclosure(stringResource(R.string.activity_advanced_search)) {
                    WalletTextButton(onClick = {
                        focus.clearFocus()
                        keyboard?.hide()
                        enteringCkbScript = true
                    }, icon = R.drawable.stemkey_ic_clipboard_text, modifier = Modifier.testTag("activity-find-ckb-script")) {
                        Text(stringResource(R.string.activity_find_ckb_script))
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
    ActivityTimeline(entries, modifier, scroll, empty, openReceipt, openIndexed, asset = activeAsset, back = back, groupingKey = groupingKey,
        backLabel = backLabel, assetSubtitle = assetSubtitle,
        accountNames = accountNames, selectedKey = selectedKey, headerAction = {
            if (connected && !pendingOnly) WalletIconButton(enabled = canRecheck, modifier = Modifier.testTag("activity-recheck-account"), onClick = {
                focus.clearFocus()
                refreshRequest++
            }) {
                WalletGlyph(R.drawable.stemkey_ic_arrows_clockwise, description =
                    stringResource(if (recheckBalance == null) R.string.refresh else R.string.activity_recheck_account))
            }
        }, extraItems = {
            if (ckbSyncing && !pendingOnly) item(key = "ckb-light-sync") {
                val (processed, tip) = checkNotNull(ckbProgress)
                Text(stringResource(R.string.ckb_light_sync_progress, processed, tip),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            if (editing && draftId != null) item(key = "activity-transaction-choice") {
                ActivityLedgerRow("activity-search-transaction", isSelected = false, open = { applyTransaction(draftId) }) {
                    WalletGlyph(R.drawable.stemkey_ic_magnifying_glass, 18.dp, color = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(stringResource(R.string.activity_search_transaction), style = MaterialTheme.typography.titleMedium)
                        Text("${draftId.take(14)}…${draftId.takeLast(8)}", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    WalletGlyph(R.drawable.stemkey_ic_caret_right, 16.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (searchAssets != null) {
                activityAssetMatches(searchAssets, matches, nativeAssets, ckbAssets, draftId, assetChain, retryNative = {
                    nativeAssets = null
                    nativeRetry++
                }, retryCkb = {
                    ckbAssets = null
                    ckbRetry++
                }, select = ::applyAsset)
            }
        }, pinnedControls = {
        Column {
            val scope = stringResource(when {
                readOnly -> R.string.read_only_account
                allAccounts -> R.string.all_accounts
                else -> R.string.this_account
            })
            val summary = listOfNotNull(selected?.label ?: stringResource(R.string.all_chains), scope,
                directionText(direction).takeIf { direction != ActivityDirection.ANY },
                if (pendingOnly) stringResource(R.string.receipt_pending) else null)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                WalletTextButton(onClick = ::toggleSearch, modifier = Modifier.testTag("activity-search-toggle"),
                    icon = if (state.showSearch) R.drawable.stemkey_ic_x else R.drawable.stemkey_ic_magnifying_glass) {
                    Text(stringResource(if (state.showSearch) R.string.close_search else R.string.search))
                }
                val filterState = stringResource(if (filtersOpen) R.string.activity_filters_open else R.string.activity_filters_closed)
                WalletTextButton(onClick = {
                    filtersOpen = !filtersOpen
                    focus.clearFocus()
                    if (filtersOpen) coroutine.launch { scroll.scrollToItem(0) }
                },
                    modifier = Modifier.testTag("activity-filters-toggle").semantics { stateDescription = filterState },
                    icon = if (filtersOpen) R.drawable.stemkey_ic_caret_up else R.drawable.stemkey_ic_caret_down) {
                    Text(stringResource(R.string.activity_filter_action))
                }
                if (hasFilters) WalletTextButton(onClick = {
                    state.clearFilters()
                    filtersOpen = false
                    finishSearch()
                }, modifier = Modifier.testTag("activity-clear-filters")) {
                    Text(stringResource(R.string.activity_clear_filters))
                }
            }
            if (hasFilters || allAccounts) Text(summary.joinToString(" · "), Modifier.testTag("activity-filter-summary"),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            if (wide && (state.showSearch || filtersOpen)) {
                val maxHeight = (LocalConfiguration.current.screenHeightDp.dp / 4).coerceAtMost(220.dp)
                Column(Modifier.fillMaxWidth().heightIn(max = maxHeight).verticalScroll(rememberScrollState())) {
                    filterEditor()
                }
            }
        }
    }, controls = {
        Column {
            if (!wide) filterEditor()
            if (!pendingOnly && recheckBalance != null && (rechecking || recheckStatus != null)) {
                val message = when {
                    rechecking -> R.string.activity_rechecking_account
                    recheckStatus == AccountRecheck.CHECKED -> R.string.activity_account_checked
                    recheckStatus == AccountRecheck.PARTIAL -> R.string.activity_account_partial
                    else -> R.string.activity_account_unavailable
                }
                Text(stringResource(message), Modifier.testTag("activity-account-recheck-status")
                    .semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
            }
            if (filter != null && !editing) {
                Row(Modifier.fillMaxWidth().testTag("activity-active-asset"), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        val title = if (filter.asset.ckbCellCount) stringResource(R.string.activity_asset_cell_type) else filter.asset.title
                        Text(title, style = MaterialTheme.typography.titleSmall)
                        if (title != filter.asset.shortId) Text(filter.asset.shortId,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                    WalletTextButton(onClick = { state.filterAsset(null) }, icon = R.drawable.stemkey_ic_x) {
                        Text(stringResource(R.string.activity_clear_asset))
                    }
                }
            }
            if (query != null && !editing) {
                val clear = stringResource(R.string.activity_clear_transaction)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.transaction_id), style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(query, Modifier.testTag("activity-active-transaction-id"), style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    WalletIconButton(onClick = { state.filterTransaction(null); closeSearch() },
                        modifier = Modifier.testTag("activity-clear-transaction").semantics { contentDescription = clear }) {
                        WalletGlyph(R.drawable.stemkey_ic_x, 18.dp)
                    }
                }
            }
            if (canSearchOlder && !editing) {
                Text(stringResource(if (state.searchPaused) R.string.activity_search_paused else R.string.activity_search_older),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                WalletTextButton(onClick = {
                    focus.clearFocus()
                    state.searchPaused = !state.searchPaused
                }) {
                    Text(stringResource(if (state.searchPaused) R.string.activity_resume_search else R.string.activity_pause_search))
                }
            }
            if (!editing && !pendingOnly) {
                for (chain in chains) {
                    val key = allAccounts to chain
                    val failure = historiesForAsset.errors[key] ?: continue
                    val message = when (failure.message) {
                        "Activity is temporarily unavailable." -> stringResource(R.string.activity_unavailable)
                        "Activity coverage changed. Refresh to continue.", "Wallet activity coverage changed. Refresh to continue.",
                        "CKB changed its indexed block. Refresh to continue." -> stringResource(R.string.activity_coverage_changed)
                        "This replica does not provide Stem asset activity. Connect an updated archive replica." ->
                            stringResource(R.string.activity_asset_archive_required)
                        "This asset is unavailable on the current network." -> stringResource(R.string.activity_asset_unavailable)
                        else -> localizedBalanceStatus(failure.message)
                    }
                    Alert("${chain.label} · $message")
                    if (key in historiesForAsset.history) Text(stringResource(R.string.activity_showing_previous),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    WalletTextButton(onClick = { focus.clearFocus(); retryChain = chain },
                        enabled = connected && retryChain == null && !rechecking && key !in historiesForAsset.loading,
                        icon = R.drawable.stemkey_ic_arrows_clockwise, modifier = Modifier.testTag("activity-retry-${chain.name.lowercase()}")) {
                        Text(stringResource(if (failure.older) R.string.activity_retry_older else R.string.activity_retry_latest, chain.label))
                    }
                }
                if (direction != ActivityDirection.ANY && entries.any(ActivityListItem::directionUnresolved)) {
                    Text(stringResource(R.string.activity_unresolved_directions),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }, footer = {
        if (!editing && !pendingOnly) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!connected) Text(stringResource(R.string.connect_activity_hint))
            for (chain in chains) {
                val key = allAccounts to chain
                val history = historiesForAsset.history[key]
                val updating = key in historiesForAsset.loading
                val coverage = history?.let {
                    when {
                        it.coveredFrom != null -> stringResource(R.string.activity_blocks, chain.label, it.coveredFrom.toString(), it.anchor.height.toString())
                        chain == ActivityChain.STEM && activeAsset != null -> stringResource(R.string.stem_asset_index_starting)
                        chain == ActivityChain.STEM -> stringResource(R.string.stem_index_starting)
                        else -> stringResource(R.string.indexed_through, it.anchor.height.toString())
                    }
                }
                if (coverage != null && (filtersOpen || chain == ActivityChain.STEM && history?.coveredFrom == null)) Text(coverage, modifier = Modifier.testTag("activity-coverage-${chain.name.lowercase()}"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                if (updating) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (!searchOlder && history?.hasMore == true && key !in historiesForAsset.errors) Secondary(
                    stringResource(R.string.load_older_activity, chain.label), enabled = !updating) {
                    coroutine.launch { historiesForAsset.load(read, allAccounts, chain, older = true) }
                }
            }
        }
    })
    if (enteringCkbScript && canUseCkbScript) CkbTypeActivitySearch(onDismiss = { enteringCkbScript = false }) { chosen ->
        enteringCkbScript = false
        applyAsset(chosen)
    }
}

@Composable
private fun ActivityChoices(content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically, content = content)
}

@Composable
private fun ActivityChip(label: String, selected: Boolean, onClick: () -> Unit, tag: String, icon: Int? = null) {
    WalletFilterChip(selected, onClick, label = {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) WalletGlyph(icon, 16.dp)
            Text(label)
        }
    }, modifier = Modifier.testTag(tag).semantics { role = Role.RadioButton }, compact = true)
}

@Composable
private fun directionText(direction: ActivityDirection): String = stringResource(when (direction) {
    ActivityDirection.ANY -> R.string.all_directions
    ActivityDirection.IN -> R.string.activity_received
    ActivityDirection.OUT -> R.string.activity_sent
})

internal val ActivityDirection.glyph: Int?
    get() = when (this) {
        ActivityDirection.ANY -> null
        ActivityDirection.IN -> R.drawable.stemkey_ic_arrow_down_left
        ActivityDirection.OUT -> R.drawable.stemkey_ic_arrow_up_right
    }

internal fun Receipt.recordedDirection(): ActivityDirection? = when (action) {
    Action.CKB, Action.STEM, Action.CKB_BATCH, Action.STEM_BATCH, Action.CKB_SPACE_PAYMENT,
    Action.STEM_TOKEN_SEND, Action.STEM_TOKEN_BURN, Action.STEM_COLLECTIBLE_SEND,
    Action.STEM_COLLECTIBLE_BURN -> ActivityDirection.OUT
    Action.STEM_TOKEN_CREATE, Action.STEM_TOKEN_MINT, Action.STEM_COLLECTIBLE_CREATE -> ActivityDirection.IN
    else -> null
}

internal fun activityItems(local: List<Receipt>, indexed: List<IndexedActivity>, chain: ActivityChain?,
    direction: ActivityDirection, query: String?, allAccounts: Boolean, preferIndexed: Boolean, asset: ActivityAsset? = null): List<ActivityListItem> {
    val known = indexed.associateBy { it.chain to it.effect.id }
    val walletReceipts = local.associateBy { it.activityChain to (parseActivityId(it.id) ?: it.id) }
    val used = hashSetOf<Pair<ActivityChain, String>>()
    val receipts = local.mapNotNull { receipt ->
        val source = receipt.activityChain
        val id = parseActivityId(receipt.id) ?: receipt.id
        val key = source to id
        val current = known[key]
        if (current != null && receipt.rejected == null && receipt.marketOutcome != "rejected") {
            val confirmed = if (source == ActivityChain.CKB) receipt.ckbConfirmed else receipt.certified != null
            if (confirmed && !receipt.pending) return@mapNotNull null
            // A verified Stem effect can show an asset or combined-account change while an ordinary receipt awaits a checkpoint.
            if (confirmed && current.effect.change != null && !receipt.action.hasSettlement && !receipt.action.staking &&
                !receipt.action.marketTrade && receipt.nextCheck(ReceiptChain.CKB) == ReceiptCheck.CHECKPOINT &&
                (preferIndexed || allAccounts && current.accounts.size > 1)) return@mapNotNull null
        }
        val quantity = if (current == null) asset?.recordedQuantity(receipt)?.takeIf { it.net } else null
        val receiptDirection = when {
            current != null -> current.effect.direction.takeUnless { current.effect.directionUnresolved }
            quantity == null -> receipt.recordedDirection()
            quantity.units.signum() < 0 -> ActivityDirection.OUT
            quantity.units.signum() > 0 -> ActivityDirection.IN
            else -> ActivityDirection.ANY
        }
        if ((query != null && id != query) || (chain != null && source != chain) ||
            (direction != ActivityDirection.ANY && receiptDirection != null && direction != receiptDirection)) return@mapNotNull null
        used += key
        ActivityListItem.Local(receipt, current?.effect?.timestampMs ?: receipt.recordedAtMs, receiptDirection)
    }
    val chainRows = indexed.filter { (query == null || it.effect.id == query) && (chain == null || it.chain == chain) &&
        it.effect.matchesDirection(direction) && (it.chain to it.effect.id) !in used }
        .map { ActivityListItem.Chain(it, walletReceipts[it.chain to it.effect.id]) }
    return receipts + chainRows
}

@Composable
internal fun ActivityLedgerRow(tag: String, isSelected: Boolean, open: () -> Unit,
    content: @Composable RowScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column {
        Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).testTag(tag)
            .background(if (isSelected) colors.secondaryContainer else colors.background)
            .walletDetailLink(tag, open)
            .semantics { if (isSelected) selected = true }.padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
            content = content)
        HorizontalDivider(color = colors.outlineVariant)
    }
}

@Composable
internal fun ActivityLeadingGlyph(icon: Int?, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Box(Modifier.size(18.dp)) {
        if (icon != null) WalletGlyph(icon, 18.dp, color = color)
    }
}

@Composable
private fun IndexedActivity.activityTitle(asset: ActivityAsset?, receipt: Receipt?): String {
    if (accounts.size > 1) return stringResource(R.string.activity_across_accounts)
    val operation = receipt?.takeIf {
        val action = it.action
        action.cappedToken && action != Action.STEM_TOKEN_SEND ||
            action.nativeCollectible && action != Action.STEM_COLLECTIBLE_SEND ||
            action.consolidation || action.batchPayment || action.staking || action.marketTrade || action.marketFunding ||
            action == Action.STEM_GOVERNANCE || it.spaceMotion != null
    }
    return operation?.actionLabel() ?: if (effect.height == 0L) stringResource(R.string.activity_genesis_allocation) else effect.title(asset)
}

@Composable
internal fun IndexedActivityRow(row: IndexedActivity, asset: ActivityAsset? = null, isSelected: Boolean = false,
    showAccount: Boolean = false, receipt: Receipt? = null, open: () -> Unit) {
    val effect = row.effect
    val title = row.activityTitle(asset, receipt)
    val accounts = row.accounts.map { it.account.displayName() }.joinToString()
    val combined = row.accounts.size > 1
    val colors = MaterialTheme.colorScheme
    ActivityLedgerRow(ActivityListItem.Chain(row).key, isSelected, open) {
        ActivityLeadingGlyph(effect.direction.glyph.takeUnless { effect.directionUnresolved || combined })
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(if (combined && accounts.isNotBlank()) accounts else title, style = MaterialTheme.typography.titleMedium)
            val subtitle = listOfNotNull(row.chain.label, if (combined) title else accounts.takeIf { showAccount && it.isNotBlank() })
                .joinToString(" · ")
            Text(subtitle, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        Column(Modifier.weight(.95f), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(activityAmount(effect.change, asset, signed = true), textAlign = TextAlign.End,
                style = if (effect.change == null) MaterialTheme.typography.bodySmall
                    else MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                color = if (effect.change == null) colors.onSurfaceVariant else colors.onSurface)
            Text(effect.timestampMs?.takeIf { it > 0 }?.let { localActivityTime(it) }
                ?: stringResource(R.string.block_number, effect.height.toString()),
                textAlign = TextAlign.End, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun ActivityDetailHeading(title: String, subtitle: String? = null, enabled: Boolean = true,
    closeLabel: String? = null, close: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            if (subtitle != null) Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall)
        }
        Box(Modifier.fillMaxWidth(if (closeLabel == null) .38f else .48f), contentAlignment = Alignment.CenterEnd) {
            WalletTextButton(onClick = close, enabled = enabled, contentPadding = PaddingValues(horizontal = 8.dp),
                icon = if (closeLabel == null) R.drawable.stemkey_ic_x else R.drawable.stemkey_ic_arrow_left) {
                Text(closeLabel ?: stringResource(R.string.activity_close_details), textAlign = TextAlign.End)
            }
        }
    }
}

@Composable
internal fun WalletIndexedActivityDetail(model: WalletModel, selection: ActivitySelection, modifier: Modifier,
    embedded: Boolean = false, session: WatchSession? = null, back: () -> Unit) {
    val state = selection.detailState
    val explorers = model.explorers(session?.profile ?: model.profile)
    val presentation = rememberSaveableStateHolder()
    val related = state.relatedAsset
    if (related != null) {
        LinkedAssetActivity(model, related, selection.row.chain, selection.allAccounts, modifier, embedded,
            stringResource(R.string.back_transaction), fixedChain = session?.entry?.activityChain, session = session) {
            state.relatedAsset = null
        }
        return
    }
    val receipt = if (session == null) model.activityReceipts(selection.allAccounts).firstOrNull(selection.row::matchesReceipt) else null
    presentation.SaveableStateProvider(selection.row.effect.id) {
        IndexedActivityDetail(selection.row, modifier, selection.asset, explorers = explorers,
            openReceipt = receipt?.let { { model.showActivityReceipt(it.id, selection.allAccounts) } },
            loadAssets = { model.indexedAssetDetails(selection, session) }, embedded = embedded, detail = state,
            receipt = receipt, openAsset = { state.relatedAsset = it }, back = back)
    }
}

@Composable
internal fun LinkedAssetActivity(model: WalletModel, asset: ActivityAsset, startingChain: ActivityChain, allAccounts: Boolean,
    modifier: Modifier, embedded: Boolean, backLabel: String, fixedChain: ActivityChain? = null, session: WatchSession? = null,
    sourceReceiptId: String? = null, close: () -> Unit) {
    val browser = remember(asset.searchKey, startingChain, fixedChain, allAccounts, session, sourceReceiptId) {
        ActivityBrowser().apply {
            chain = startingChain
            this.allAccounts = allAccounts
        }
    }
    val scroll = rememberLazyListState()
    val presentation = rememberSaveableStateHolder()
    val local = if (session == null) model.activityReceipts(allAccounts) else emptyList()
    val names = if (allAccounts) model.accounts.entries.associate { it.index to it.displayName() } else emptyMap()
    val explorers = model.explorers(session?.profile ?: model.profile)
    var receiptKey by remember(browser) { mutableStateOf<Pair<ActivityChain, String>?>(null) }
    val receipt = local.firstOrNull { (it.activityChain to it.id) == receiptKey }
    val selected = browser.detail
    fun back() {
        when {
            receipt != null -> receiptKey = null
            selected != null -> browser.detail = null
            else -> close()
        }
    }
    fun openReceipt(item: Receipt) {
        if (item.id == sourceReceiptId && item.activityChain == startingChain) close()
        else receiptKey = item.activityChain to item.id
    }
    BackHandler(onBack = ::back)
    when {
        receipt != null -> key(receipt.network, receipt.id) {
            ReceiptDetails(receipt, modifier, model.busy, null, null, open = { back() }, retry = {}, verifyDelivery = { _, _ -> },
                reviewPayout = { _, _, _ -> }, explorers = explorers, actionsEnabled = false, embedded = embedded,
                accountName = names[receipt.accountIndex],
                backLabel = stringResource(if (selected == null) R.string.activity else R.string.back_on_chain_activity))
        }
        selected != null -> presentation.SaveableStateProvider(activityRowKey(selected.row.chain, selected.row.effect.id)) {
            val linked = local.firstOrNull(selected.row::matchesReceipt)
            IndexedActivityDetail(selected.row, modifier, asset, explorers = explorers,
                openReceipt = linked?.let { { openReceipt(it) } }, loadAssets = { model.indexedAssetDetails(selected, session) },
                embedded = embedded, detail = selected.detailState, receipt = linked, back = ::back)
        }
        else -> {
            AccountActivity(browser, modifier, scroll, connected = model.profile != null, multipleAccounts = false, local = local,
                loader = { chain, scope, previous, type ->
                    if (session == null) model.loadActivity(chain, scope, previous, type) else model.watchedHistory(session, previous, type)
                }, fixedChain = fixedChain, asset = asset, openReceipt = ::openReceipt, accountNames = names,
                back = close, backLabel = backLabel, readOnly = session != null) {
                browser.detail = ActivitySelection(it, asset, allAccounts)
            }
        }
    }
}

@Composable
internal fun IndexedActivityDetail(row: IndexedActivity, modifier: Modifier, asset: ActivityAsset? = null,
    openReceipt: (() -> Unit)? = null, explorers: WalletExplorers? = null, loadAssets: (suspend () -> List<ActivityAccountAssets>)? = null,
    embedded: Boolean = false, detail: IndexedActivityState? = null, receipt: Receipt? = null,
    openAsset: ((ActivityAsset) -> Unit)? = null, back: () -> Unit) {
    val effect = row.effect
    val state = detail ?: remember(row) { IndexedActivityState() }
    Page(modifier, compact = embedded, scrollState = state.scroll) {
        val title = row.activityTitle(asset, receipt)
        val subtitle = listOfNotNull(asset?.label, row.chain.label).joinToString(" · ")
        val combined = row.accounts.size > 1
        val netLabel = stringResource(when {
            combined && asset == null -> R.string.activity_combined_capacity
            combined -> R.string.activity_combined_change
            asset == null -> R.string.net_capacity
            else -> R.string.net_change
        })
        val net = activityAmount(effect.change, asset, signed = true)
        val primaryAmount = Modifier.testTag("activity-net-change")
        val focusedType = asset?.typeHash(row.chain)
        if (embedded) ActivityDetailHeading(title, subtitle, close = back)
        else {
            PageHeading(title, subtitle, stringResource(R.string.back_activity), back = back)
            ReviewRow(netLabel, net, emphasized = effect.change != null, modifier = primaryAmount)
        }
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (embedded) ActivityValue(netLabel, net, primaryAmount)
            if (combined) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text(stringResource(R.string.activity_account_changes), Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleSmall)
                val typography = MaterialTheme.typography
                val amounts = row.accounts.map { activityQuantity(it.effect.change, asset, typography.bodyLarge, signed = true) }
                val columns = rememberAmountColumns(amounts, typography.bodySmall)
                for ((entry, amount) in row.accounts.zip(amounts)) {
                    WalletAmountRow(entry.account.displayName(), amount, columns,
                        Modifier.testTag("activity-account-change-${entry.account.index}"),
                        labelStyle = typography.bodyMedium, labelIsPrimary = true)
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            } else {
                row.accounts.singleOrNull()?.let { ActivityValue(stringResource(R.string.accounts), it.account.displayName()) }
            }
            if (openReceipt != null) WalletTextButton(onClick = openReceipt) {
                Text(stringResource(R.string.view_wallet_receipt), Modifier.weight(1f, fill = false))
                Spacer(Modifier.width(8.dp))
                WalletGlyph(R.drawable.stemkey_ic_caret_right, 16.dp)
            }
            if (loadAssets != null) IndexedAssetDetails(row, asset, focusedType, state, openAsset, loadAssets)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ActivityValue(stringResource(R.string.block), effect.height.toString(), Modifier.weight(.55f))
                effect.timestampMs?.takeIf { it > 0 }?.let {
                    ActivityValue(stringResource(R.string.confirmed), activityDate(it), Modifier.weight(1f))
                }
            }
            if (!embedded || effect.spent != null || effect.received != null) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ActivityValue(stringResource(if (asset == null) R.string.capacity_spent else R.string.spent),
                        activityAmount(effect.spent, asset), Modifier.weight(1f))
                    ActivityValue(stringResource(if (asset == null) R.string.capacity_received else R.string.activity_received),
                        activityAmount(effect.received, asset), Modifier.weight(1f))
                }
            }
        }
        ReviewRow(stringResource(R.string.transaction_id), effect.id, identifier = true)
        if (focusedType != null) ReviewRow(stringResource(R.string.watch_asset_type_hash), focusedType, identifier = true)
        asset?.takeIf { it.ckbCellCount }?.ckbType?.let { CopyCkbTypeScript(it) }
        if (asset != null && asset.id != focusedType) ReviewRow(stringResource(R.string.activity_asset_id), asset.id, identifier = true)
        val chain = if (row.chain == ActivityChain.CKB) RecipientChain.CKB else RecipientChain.STEM
        ExplorerAction(explorers?.transaction(chain, effect.id))
    }
}

@Composable
private fun IndexedAssetDetails(row: IndexedActivity, focus: ActivityAsset?, focusedType: String?, state: IndexedActivityState,
    openAsset: ((ActivityAsset) -> Unit)?, load: suspend () -> List<ActivityAccountAssets>) {
    val groups = state.assets
    var failed by remember(row) { mutableStateOf(false) }
    var attempt by remember(row) { mutableIntStateOf(0) }
    LaunchedEffect(row, attempt) {
        failed = false
        try {
            val complete = state.assets?.all { it.covered && it.completeInputs } == true
            if (!complete || attempt > 0) state.assets = load()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    if (focus != null && (groups != null || failed)) {
        val label = if (row.accountScope.size > 1) R.string.activity_combined_capacity else R.string.net_capacity
        ActivityValue(stringResource(label), activityAmount(groups.orEmpty().netCapacity(), null, signed = true),
            Modifier.testTag("activity-net-capacity"))
    }
    val assetGroups = groups.orEmpty().map { group ->
        group.copy(changes = group.changes.filter { it.type != focusedType && it.protocolRole == null })
    }.filter { it.changes.isNotEmpty() || it.more > 0 }
    val unindexed = groups.orEmpty().any { !it.covered }
    val incomplete = groups.orEmpty().any { !it.completeInputs }
    val colors = MaterialTheme.colorScheme
    if (failed || groups == null || assetGroups.isNotEmpty() || unindexed || incomplete) Column(
        Modifier.fillMaxWidth().testTag("activity-asset-changes"), verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(stringResource(R.string.activity_asset_changes), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        if (failed) {
            Text(stringResource(R.string.activity_asset_details_failed), color = colors.onSurfaceVariant)
            WalletTextButton(onClick = { attempt++ }, icon = R.drawable.stemkey_ic_arrows_clockwise) {
                Text(stringResource(R.string.activity_asset_details_retry))
            }
        } else if (groups == null) Text(stringResource(R.string.activity_asset_details_loading), color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall)
        if (unindexed) Text(stringResource(R.string.activity_asset_details_unindexed), color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall)
        if (incomplete) Text(stringResource(R.string.activity_asset_details_missing_inputs), color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall)
        for (group in assetGroups) {
            if (row.accountScope.size > 1) Text(group.account.displayName(), style = MaterialTheme.typography.titleMedium)
            for (change in group.changes) key(group.account.index, change.type) {
                val asset = change.asset
                val net = if (!group.completeInputs) null else if (asset?.collectible == true)
                    BigInteger.valueOf(change.outputs).subtract(BigInteger.valueOf(change.inputs))
                else change.spent?.let { spent -> change.received?.subtract(spent) }
                val label = asset?.title ?: stringResource(R.string.activity_unknown_asset)
                val amount = if (asset == null && group.completeInputs)
                    stringResource(R.string.activity_asset_details_cells, change.inputs.toString(), change.outputs.toString())
                else activityAmount(net, asset, signed = true)
                val title = if (asset == null || asset.title != asset.label || net == null) "$label · $amount" else amount
                Column(Modifier.testTag("activity-type-${group.account.index}-${change.type}")) {
                    val history = change.historyAsset
                    val historyAction: @Composable () -> Unit = {
                        if (history != null && openAsset != null) {
                            WalletTextButton(onClick = { openAsset(history) }, icon = R.drawable.stemkey_ic_list_bullets,
                                modifier = Modifier.testTag("activity-type-history-${group.account.index}-${change.type}")) {
                                Text(stringResource(if (history.ckbCellCount) R.string.activity_view_ckb_type_history
                                    else R.string.watch_view_asset_activity))
                            }
                        }
                    }
                    DetailsDisclosure(title, subtitle = shortAssetId(change.type)) {
                        ReviewRow(stringResource(R.string.watch_asset_type_hash), change.type, identifier = true)
                        history?.takeIf { it.ckbCellCount }?.ckbType?.let { CopyCkbTypeScript(it) }
                        if (history?.ckbCellCount == false) historyAction()
                    }
                    if (history?.ckbCellCount == true) historyAction()
                }
                HorizontalDivider(color = colors.outlineVariant)
            }
            if (group.more > 0) Text(stringResource(R.string.activity_asset_details_more, group.more.toString()),
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
    val protocolGroups = groups.orEmpty().map { group ->
        group.copy(changes = group.changes.filter { it.protocolRole != null })
    }.filter { it.changes.isNotEmpty() }
    if (protocolGroups.isNotEmpty()) Column(Modifier.fillMaxWidth().testTag("activity-protocol-cells"),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.activity_protocol_cells), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        for (group in protocolGroups) {
            if (row.accountScope.size > 1) Text(group.account.displayName(), style = MaterialTheme.typography.titleMedium)
            for (change in group.changes) key(group.account.index, change.type) {
                val label = stringResource(when (checkNotNull(change.protocolRole)) {
                    ActivityProtocolRole.SUPPLY_CONTROLLER -> R.string.activity_supply_controller_cell
                    ActivityProtocolRole.COLLECTIBLE_CONTENT -> R.string.activity_collectible_content_cell
                })
                val event = when {
                    change.inputs > 0 && change.outputs > 0 -> R.string.activity_protocol_cell_updated
                    change.outputs > 0 -> R.string.activity_protocol_cell_created
                    else -> R.string.activity_protocol_cell_spent
                }
                Box(Modifier.testTag("activity-type-${group.account.index}-${change.type}")) {
                    DetailsDisclosure(stringResource(event, label), subtitle = shortAssetId(change.type)) {
                        Text(stringResource(R.string.activity_asset_details_cells, change.inputs.toString(), change.outputs.toString()),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        ReviewRow(stringResource(R.string.watch_asset_type_hash), change.type, identifier = true)
                    }
                }
                HorizontalDivider(color = colors.outlineVariant)
            }
        }
    }
}

@Composable
private fun ActivityValue(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        Text(value, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun ActivityEffect.title(asset: ActivityAsset?) = when {
    asset != null && change == BigInteger.ZERO -> stringResource(R.string.no_net_change)
    direction == ActivityDirection.ANY -> stringResource(R.string.transaction)
    else -> directionText(direction)
}

@Composable
internal fun activityAmount(value: BigInteger?, asset: ActivityAsset?, signed: Boolean = false): String {
    val amount = activityQuantity(value, asset, MaterialTheme.typography.bodyLarge, signed)
    return "${amount.number} ${amount.unit}".trimEnd()
}

@Composable
private fun activityQuantity(value: BigInteger?, asset: ActivityAsset?, style: TextStyle, signed: Boolean): WalletAmount {
    if (value == null) return WalletAmount(stringResource(R.string.amount_unavailable), "", style)
    val prefix = if (signed && value.signum() > 0) "+" else ""
    val unit = if (asset?.collectible == true) {
        stringResource(if (value.abs() == BigInteger.ONE) R.string.one_collectible else R.string.many_collectibles)
    } else if (asset?.ckbCellCount == true) {
        stringResource(if (value.abs() == BigInteger.ONE) R.string.ckb_holding_one_cell else R.string.ckb_holding_many_cells)
    } else if (asset?.rawUnits == true) stringResource(R.string.activity_raw_units) else asset?.label ?: "CKB"
    val amount = BigDecimal(value, asset?.decimals ?: 8).stripTrailingZeros().toPlainString()
    return WalletAmount("$prefix${localizedDecimal(amount, walletLocale())}", unit, style)
}

@Composable
private fun localActivityTime(milliseconds: Long) =
    DateFormat.getTimeInstance(DateFormat.SHORT, walletLocale()).format(Date(milliseconds))

@Composable
private fun activityDate(milliseconds: Long) =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, walletLocale()).format(Date(milliseconds))
