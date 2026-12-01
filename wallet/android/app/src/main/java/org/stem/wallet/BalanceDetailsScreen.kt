package org.stem.wallet

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import java.math.BigInteger
import java.math.MathContext

private data class CapacityPart(val label: Int, val amount: BigInteger, val tint: Color)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BalanceDetailsScreen(model: WalletModel, chain: RecipientChain, manage: () -> Unit, stake: (() -> Unit)?, close: () -> Unit) {
    var snapshot by remember(model.profile, model.account, chain) { mutableStateOf<CapacityBreakdown?>(null) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var request by remember { mutableIntStateOf(0) }
    val locale = walletLocale()
    val formatter = remember(locale) { capacityNumberFormat(locale) }
    fun display(amount: BigInteger) = formatter.format(amount.toBigDecimal().movePointLeft(8))
    val reserved = remember(model, model.profile, model.receipts, chain) { runCatching { model.balanceReservations(chain) } }
    LaunchedEffect(model, model.account, model.profile, chain, request, reserved) {
        loading = true
        failed = false
        try {
            val refreshed = model.balanceDetails(chain, reserved.getOrThrow())
            check(snapshot?.height?.let { refreshed.height >= it } != false) { "The balance index moved backwards" }
            snapshot = refreshed
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            loading = false
        }
    }
    ModalBottomSheet(onDismissRequest = close, modifier = Modifier.testTag("balance-details-${chain.profileKey}"),
        containerColor = MaterialTheme.colorScheme.surface,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        dragHandle = null) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 24.dp, top = 22.dp, end = 24.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Heading(stringResource(R.string.balance_details), chain.label) }
                WalletTextButton(onClick = close) { Text(stringResource(R.string.done)) }
            }
            snapshot?.let { details ->
                val colors = MaterialTheme.colorScheme
                val parts = buildList {
                    add(CapacityPart(R.string.balance_available, details.available, colors.primary))
                    add(CapacityPart(R.string.balance_pending, details.pending, colors.tertiary))
                    if (details.complete) add(CapacityPart(R.string.balance_held, details.held, colors.outline))
                    if (chain == RecipientChain.CKB) add(CapacityPart(R.string.balance_immature, details.immature,
                        if (LocalDarkWallet.current) Color(0xFFD1B58E) else Color(0xFF80582E)))
                }
                val chart = details.complete && details.total.signum() > 0
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(if (details.complete) R.string.balance_total else R.string.balance_plain),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    CapacityHeadline(display(details.total), Modifier.fillMaxWidth())
                    Text(stringResource(R.string.balance_checked_block, details.height.toString()),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
                if (chart) CapacitySection(parts, details.total)
                else HorizontalDivider(color = colors.outlineVariant)
                for (part in parts) {
                    BalanceDetailRow(stringResource(part.label), display(part.amount), chart, part)
                }
                if (!details.complete) Text(stringResource(R.string.balance_partial),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.balance_available_hint), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            val status = when {
                loading -> stringResource(R.string.balance_checking)
                failed && snapshot != null -> stringResource(R.string.balance_refresh_failed)
                failed -> stringResource(R.string.balance_unavailable)
                else -> null
            }
            status?.let {
                Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                WalletTextButton(onClick = { request++ }, enabled = !loading, icon = R.drawable.stemkey_ic_arrows_clockwise) { Text(stringResource(R.string.refresh)) }
            }
            Secondary(stringResource(R.string.manage_cells), !model.busy, icon = R.drawable.stemkey_ic_cube, action = manage)
            if (stake != null) {
                PreferenceRow(stringResource(R.string.ckb_staking), enabled = !model.busy,
                    tag = "balance-staking", icon = R.drawable.stemkey_ic_coins, action = stake)
            }
        }
    }
}

@Composable
private fun CapacitySection(parts: List<CapacityPart>, total: BigInteger) {
    val material = MaterialTheme.colorScheme
    val reveal = walletCapacityReveal()
    val direction = LocalLayoutDirection.current
    val polygon = remember { Path() }
    val boundary = remember(parts, total) {
        var offset = BigInteger.ZERO
        parts.filter { it.amount.signum() > 0 }.map {
            offset += it.amount
            it.tint to offset.toBigDecimal().divide(total.toBigDecimal(), MathContext.DECIMAL64).toFloat()
        }
    }
    Canvas(Modifier.fillMaxWidth().height(38.dp).testTag("balance-capacity-section")) {
        val rightToLeft = direction == LayoutDirection.Rtl
        val depth = 14.dp.toPx()
        val width = size.width - depth
        val base = size.height - 5.dp.toPx()
        val front = 9.dp.toPx()
        val rise = (4f + 9f * reveal.value).dp.toPx()
        val edge = base - front
        fun x(position: Float) = if (rightToLeft) size.width - position else position
        var start = 0f
        for ((index, segment) in boundary.withIndex()) {
            val (tint, fraction) = segment
            val end = width * fraction
            val face = lerp(tint, material.surface, .30f)
            polygon.rewind()
            polygon.moveTo(x(start), edge)
            polygon.lineTo(x(start + depth), edge - rise)
            polygon.lineTo(x(end + depth), edge - rise)
            polygon.lineTo(x(end), edge)
            polygon.close()
            drawPath(polygon, tint)
            drawRect(face, topLeft = Offset(minOf(x(start), x(end)), edge), size = Size(end - start, front))
            if (index == boundary.lastIndex) {
                polygon.rewind()
                polygon.moveTo(x(end), edge)
                polygon.lineTo(x(end + depth), edge - rise)
                polygon.lineTo(x(end + depth), base - rise)
                polygon.lineTo(x(end), base)
                polygon.close()
                drawPath(polygon, lerp(tint, material.surface, .53f))
            }
            start = end
        }
    }
}

@Composable
private fun BalanceDetailRow(label: String, amount: String, showColors: Boolean, part: CapacityPart) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (showColors) Box(Modifier.size(7.dp).background(part.tint))
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Text("$amount CKB", Modifier.weight(1f), textAlign = TextAlign.End,
            color = if (part.label == R.string.balance_available) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.titleMedium)
    }
}
