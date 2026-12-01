package org.stem.wallet

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import java.math.BigInteger
import java.text.DateFormat
import java.util.Date

internal data class CollectibleContent(val typeHash: String, val editorLock: String)

internal class CollectibleContentHistory private constructor(val content: CollectibleContent, val anchor: ActivityAnchor,
    val page: ActivityPage) {
    companion object {
        fun read(content: CollectibleContent, anchor: ActivityAnchor, previous: CollectibleContentHistory?,
            next: ActivityPage): CollectibleContentHistory {
            fun position(entry: ActivityEffect): String = entry.height.inv().toULong().toString(16).padStart(16, '0') + entry.id.drop(2)
            check(next.entries.all { it.received == BigInteger.ONE && it.hasOutput &&
                it.spent == if (it.hasInput) BigInteger.ONE else BigInteger.ZERO }) {
                "Invalid collectible content Cell counts"
            }
            check(next.next == null || next.entries.lastOrNull()?.let(::position) == next.next) {
                "Content history cursor does not match the last entry"
            }
            if (previous == null) return CollectibleContentHistory(content, anchor, next)
            val prior = previous.page
            val after = checkNotNull(prior.next)
            val priorIds = prior.entries.mapTo(hashSetOf(), ActivityEffect::id)
            check(content == previous.content && anchor == previous.anchor && next.firstHeight == prior.firstHeight &&
                next.entries.all { position(it) > after && it.id !in priorIds }) {
                "Content history coverage changed. Refresh to continue."
            }
            return CollectibleContentHistory(content, anchor, next.copy(entries = prior.entries + next.entries))
        }
    }
}

private enum class ContentHistoryRequest { REFRESH, OLDER }

@Composable
internal fun CollectibleContentActivity(model: WalletModel, content: CollectibleContent, title: String,
    modifier: Modifier, backLabel: String, session: WatchSession? = null, back: () -> Unit) {
    var history by remember(content, session) { mutableStateOf<CollectibleContentHistory?>(null) }
    var request by remember(content, session) { mutableStateOf<ContentHistoryRequest?>(ContentHistoryRequest.REFRESH) }
    var failed by remember(content, session) { mutableStateOf<ContentHistoryRequest?>(null) }
    val page = history?.page
    val loading = request != null
    LaunchedEffect(content, session, request) {
        val mode = request ?: return@LaunchedEffect
        failed = null
        try {
            val next = model.collectibleContentHistory(content, history.takeIf { mode == ContentHistoryRequest.OLDER }, session)
            check(history?.let { next.anchor.height >= it.anchor.height } != false)
            history = next
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = mode
        }
        request = null
    }

    val color = MaterialTheme.colorScheme
    val locale = walletLocale()
    val date = remember(locale) { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale) }
    val explorer = model.explorers(session?.profile ?: model.profile)
    LazyColumn(modifier.fillMaxHeight().testTag("wallet-collectible-content-history"),
        contentPadding = PaddingValues(horizontal = PageGutter, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item("header") {
            UpLink(backLabel, action = back)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Heading(stringResource(R.string.collectible_content_history), "$title · Stem") }
                WalletTextButton(enabled = !loading, onClick = { request = ContentHistoryRequest.REFRESH },
                    icon = R.drawable.stemkey_ic_arrows_clockwise) { Text(stringResource(R.string.refresh)) }
            }
        }
        if (failed == ContentHistoryRequest.REFRESH || request == ContentHistoryRequest.REFRESH) item("status") {
            val failure = failed == ContentHistoryRequest.REFRESH
            val status = when {
                !failure -> R.string.collectible_history_loading
                page != null -> R.string.collectible_history_retained
                else -> R.string.collectible_history_unavailable
            }
            Text(stringResource(status), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = color.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            if (failure) WalletTextButton(onClick = { request = ContentHistoryRequest.REFRESH }, icon = R.drawable.stemkey_ic_arrows_clockwise) {
                Text(stringResource(R.string.collectible_history_retry))
            }
        }
        items(page?.entries.orEmpty(), key = ActivityEffect::id) { event ->
            val label = if (event.hasInput) R.string.collectible_history_changed else R.string.collectible_history_issued
            val block = stringResource(R.string.block_number, event.height.toString())
            val moment = event.timestampMs?.let { date.format(Date(it)) }
            Column(Modifier.testTag("collectible-content-${event.id}")) {
                DetailsDisclosure(stringResource(label), listOfNotNull(moment, block).joinToString(" · ")) {
                    ReviewRow(stringResource(R.string.transaction_id), event.id, identifier = true)
                    ExplorerAction(explorer.transaction(RecipientChain.STEM, event.id))
                }
                HorizontalDivider(color = color.outlineVariant)
            }
        }
        if (page?.next != null) item("older") {
            val olderFailed = failed == ContentHistoryRequest.OLDER
            if (olderFailed) Text(stringResource(R.string.collectible_history_retained),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = color.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall)
            WalletTextButton(enabled = !loading, onClick = { request = ContentHistoryRequest.OLDER },
                icon = if (olderFailed) R.drawable.stemkey_ic_arrows_clockwise else R.drawable.stemkey_ic_caret_down) {
                Text(stringResource(if (olderFailed) R.string.collectible_history_retry else R.string.collectible_history_older))
            }
        }
        if (page != null && page.firstHeight == null) item("no-coverage") {
            Text(stringResource(R.string.collectible_history_no_coverage), color = color.onSurfaceVariant)
        }
        if (page != null && page.next == null && page.entries.none { !it.hasInput }) page.firstHeight?.let { first ->
            item("coverage") {
                Text(stringResource(R.string.collectible_history_coverage, first.toString()),
                    color = color.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        }
        item("identity") {
            DetailsDisclosure(stringResource(R.string.asset_identity), shortAssetId(content.typeHash)) {
                ReviewRow(stringResource(R.string.asset_content_type), content.typeHash, identifier = true)
            }
        }
    }
}
