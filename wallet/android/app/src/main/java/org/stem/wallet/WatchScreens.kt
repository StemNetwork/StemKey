package org.stem.wallet

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Composable
internal fun WatchAccountEditor(model: WalletModel, previous: WatchAccount?, onSave: (String, RecipientChain, String) -> Unit,
    onRemove: () -> Unit, back: () -> Unit) {
    var name by remember(previous) { mutableStateOf(previous?.name.orEmpty()) }
    var chain by remember(previous) { mutableStateOf(previous?.chain ?: RecipientChain.CKB) }
    var address by remember(previous) { mutableStateOf(previous?.address.orEmpty()) }
    Column(Modifier.fillMaxWidth().imePadding().clipToBounds().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Heading(stringResource(if (previous == null) R.string.add_read_only else R.string.edit_read_only))
        if (previous == null) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (option in RecipientChain.entries) WalletFilterChip(selected = chain == option, onClick = {
                    if (chain != option) address = ""
                    chain = option
                    model.dismissError()
                }, label = { Text(option.label) })
            }
            Field(stringResource(R.string.public_address), address, { address = it.take(1024); model.dismissError() }, identifier = true, lines = 2)
        } else {
            ReviewRow(stringResource(R.string.chain_address, chain.label), address, identifier = true)
        }
        Field(stringResource(R.string.account_name), name, { name = it.take(64) })
        Alert(model.error)
        Primary(stringResource(if (previous == null) R.string.save_read_only else R.string.save_account_name),
            enabled = !model.busy && address.isNotBlank() && name.isNotBlank()) { onSave(name, chain, address) }
        if (previous != null) WalletTextButton(onClick = onRemove, enabled = !model.busy) {
            Text(stringResource(R.string.remove_read_only), color = MaterialTheme.colorScheme.error)
        }
        Secondary(stringResource(R.string.back_accounts), !model.busy, back)
    }
}

internal class WatchPortfolioState {
    var current by mutableStateOf<WatchedPortfolio?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var refresh by mutableIntStateOf(0)
    private val requests = Mutex()

    suspend fun load(read: suspend () -> WatchedPortfolio): AccountRecheck = requests.withLock {
        loading = true
        try {
            val result = read()
            val previous = current
            val height = previous?.balance?.height
            check(height == null || (result.balance.height ?: -1) >= height) { NODE_CATCHING_UP }
            val retained = previous?.holdings.orEmpty().filterKeys { it in result.unavailable }
            val retainedTypes = if (WatchedAssetKind.CKB_TYPED in result.unavailable) previous?.typed.orEmpty() else result.typed
            current = result.copy(holdings = retained + result.holdings, typed = retainedTypes)
            error = null
            if (result.unavailable.isEmpty()) AccountRecheck.CHECKED else AccountRecheck.PARTIAL
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message?.take(160) ?: "Couldn’t refresh this address."
            AccountRecheck.UNAVAILABLE
        } finally {
            loading = false
        }
    }
}

@Composable
internal fun rememberWatchPortfolio(model: WalletModel, session: WatchSession): WatchPortfolioState {
    val state = remember(session) { WatchPortfolioState() }
    LaunchedEffect(session, model.foreground, state.refresh) {
        if (!model.foreground) return@LaunchedEffect
        while (true) {
            state.load { model.watchedPortfolio(session) }
            delay(8_000)
        }
    }
    return state
}

@Composable
internal fun WatchAssets(entry: WatchAccount, state: WatchPortfolioState, scroll: LazyListState, modifier: Modifier,
    openActivity: (ActivityAsset) -> Unit, openContent: (CollectibleContent, String) -> Unit,
    openStake: (() -> Unit)?, receiveCkbToken: (String) -> Unit, receive: () -> Unit) {
    val portfolio = state.current
    val holdings = remember(portfolio?.holdings) {
        portfolio?.holdings.orEmpty().values.flatten().sortedWith(compareBy({ it.asset.title.lowercase(Locale.ROOT) }, { it.typeHash }))
    }
    val (collectibles, tokens) = remember(holdings) { holdings.partition { it.asset.collectible } }
    val ckbTokenIds = remember(portfolio?.holdings) {
        portfolio?.holdings?.get(WatchedAssetKind.CKB_TOKEN).orEmpty().map(WatchedHolding::typeHash).toSet()
    }
    val otherCkbHoldings = remember(portfolio?.typed, ckbTokenIds) {
        portfolio?.typed.orEmpty().filterNot { it.hash in ckbTokenIds }
    }
    val repeatedNames = remember(holdings) {
        holdings.groupingBy { it.asset.title.lowercase(Locale.ROOT) }.eachCount().filterValues { it > 1 }.keys
    }
    LazyColumn(modifier.fillMaxHeight().testTag("watch-assets"), state = scroll, contentPadding = PaddingValues(horizontal = PageGutter, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)) {
        item("header") {
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Heading(stringResource(R.string.assets), entry.chain.label) }
                WalletTextButton(enabled = !state.loading, onClick = { state.refresh++ }, icon = R.drawable.stemkey_ic_arrows_clockwise) {
                    Text(stringResource(R.string.refresh))
                }
            }
        }
        item("balance") {
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.fillMaxWidth().padding(CardInsets).testTag("watched-balance"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.watch_free_capacity), style = MaterialTheme.typography.titleSmall)
                    AnimatedBalance(portfolio?.balance?.shannons, compact = true)
                    val status = portfolio?.balance?.height?.let { stringResource(R.string.block_number, it.toString()) }
                        ?: stringResource(if (state.loading) R.string.balance_checking else R.string.balance_unavailable)
                    Text(status, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    Primary(stringResource(R.string.receive), icon = R.drawable.stemkey_ic_arrow_down_left, action = receive)
                }
            }
        }
        if (openStake != null) item("stake") {
            PreferenceRow(stringResource(R.string.ckb_staking), icon = R.drawable.stemkey_ic_coins, action = openStake)
        }
        state.error?.let { error -> item("error") { Alert(localizedBalanceStatus(error)) } }
        val notice = when {
            portfolio == null -> null
            portfolio.unavailable.isNotEmpty() -> R.string.watch_holdings_incomplete
            holdings.isEmpty() && otherCkbHoldings.isEmpty() -> R.string.watch_holdings_empty
            else -> null
        }
        if (notice != null) item("notice") {
            Text(stringResource(notice), Modifier.padding(vertical = 8.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        for ((heading, rows) in listOf(R.string.watch_tokens to tokens, R.string.watch_collectibles to collectibles)) {
            if (rows.isEmpty()) continue
            item(heading) {
                Box(Modifier.padding(top = 12.dp)) { Heading(stringResource(heading), compact = true) }
            }
            items(rows, key = { it.asset.searchKey }) { position ->
                Column(Modifier.fillMaxWidth().testTag("watch-holding-${position.typeHash}")) {
                    val label = position.asset.title.lowercase(Locale.ROOT)
                    val receiveToken = receiveCkbToken.takeIf { position.typeHash in ckbTokenIds }
                    WatchHolding(position, label in repeatedNames, openActivity, openContent, receiveToken)
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
        if (otherCkbHoldings.isNotEmpty()) item("ckb-types") {
            CkbTypedHoldings(otherCkbHoldings, openActivity = openActivity)
        }
        item("address") { ReviewRow(stringResource(R.string.watch_address), entry.address, identifier = true) }
    }
}

@Composable
private fun WatchHolding(holding: WatchedHolding, showShortId: Boolean, openActivity: (ActivityAsset) -> Unit,
    openContent: (CollectibleContent, String) -> Unit, receiveToken: ((String) -> Unit)?) {
    val asset = holding.asset
    val amount = localizedDecimal(decimalUnits(holding.units, asset.decimals), walletLocale())
    val label = if (asset.collectible) asset.title else if (asset.title == asset.label) "$amount ${asset.label}"
        else "${asset.title} · $amount ${asset.label}"
    DetailsDisclosure(label, subtitle = shortAssetId(holding.typeHash).takeIf { showShortId }) {
        ReviewRow(stringResource(R.string.watch_asset_type_hash), holding.typeHash, identifier = true)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WalletTextButton(onClick = { openActivity(asset) }, icon = R.drawable.stemkey_ic_list_bullets) {
                Text(stringResource(R.string.watch_view_asset_activity))
            }
            if (receiveToken != null) WalletTextButton(onClick = { receiveToken(holding.typeHash) },
                modifier = Modifier.testTag("watch-token-receive-${holding.typeHash}"), icon = R.drawable.stemkey_ic_arrow_down_left) {
                Text(stringResource(R.string.receive))
            }
        }
        holding.content?.let { content ->
            WalletTextButton(onClick = { openContent(content, asset.title) }, icon = R.drawable.stemkey_ic_clock) {
                Text(stringResource(R.string.collectible_content_history))
            }
        }
    }
}
