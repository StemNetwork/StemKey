package org.stem.wallet

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.math.BigInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.conflate
import org.json.JSONArray
import org.json.JSONObject

internal enum class CellSelectionMode(val label: Int) {
    EXACT(R.string.funding_exact), EXCLUDE(R.string.funding_exclude)
}

@Composable
internal fun fundingSelectionLabel(count: Int, mode: CellSelectionMode): String = if (count == 0) stringResource(R.string.choose_cells)
    else pluralStringResource(if (mode == CellSelectionMode.EXCLUDE) R.plurals.funding_excluded_count else R.plurals.funding_selected_count,
        count, count)

internal data class FundingChoice(val maximum: Boolean, val inputs: List<String>?, val mode: CellSelectionMode = CellSelectionMode.EXACT) {
    fun encode() = JSONObject().put("maximum", maximum).put("exclude", mode == CellSelectionMode.EXCLUDE).apply {
        inputs?.let { put("inputs", JSONArray(it)) }
    }
}

internal data class FundingCell(val key: String, val label: String, val capacity: BigInteger, val reserved: Boolean,
    val asset: String? = null, val assetKey: String? = null, val assetUnits: BigInteger? = null)

internal data class FundingSnapshot(val limit: Int, val cells: List<FundingCell>) {
    val available = cells.filterNot(FundingCell::reserved)

    fun availableCapacity(selection: List<String>, mode: CellSelectionMode): BigInteger? {
        val candidates = when {
            selection.isEmpty() -> available.take(limit)
            mode == CellSelectionMode.EXCLUDE -> available.filterNot { it.key in selection }.take(limit)
            else -> available.filter { it.key in selection }.takeIf { it.size == selection.size } ?: return null
        }
        return candidates.sumOf(FundingCell::capacity)
    }

    fun paymentAssetUnits(selection: List<String>, mode: CellSelectionMode): Map<String, BigInteger>? {
        val selected = selection.toSet()
        val candidates = when {
            selected.isEmpty() -> available
            mode == CellSelectionMode.EXCLUDE -> available.filterNot { it.key in selected }
            else -> available.filter { it.key in selected }.takeIf { it.size == selected.size } ?: return null
        }
        return buildMap {
            for (cell in candidates) {
                val key = cell.assetKey ?: continue
                val units = cell.assetUnits ?: continue
                put(key, (get(key) ?: BigInteger.ZERO) + units)
            }
        }
    }

    companion object {
        fun read(body: JSONObject, reserved: Set<String>): FundingSnapshot {
            val cells = body.getJSONArray("cells").objects().map { row ->
                val point = row.getJSONObject("out_point")
                val hash = point.getString("tx_hash")
                val index = hexLong(point.getString("index"))
                val key = point.outPointBytes()
                val asset = row.optJSONObject("asset")
                val reference = row.optJSONObject("asset_reference")?.outPointBytes()
                FundingCell(key, "${hash.take(12)}…${hash.takeLast(8)}:$index", row.getString("capacity").toBigInteger(),
                    key in reserved || reference != null && reference in reserved,
                    asset?.let(::paymentAssetLabel), asset?.let { "${it.getString("kind")}:${it.getString("id")}" },
                    asset?.optString("amount")?.toBigIntegerOrNull())
            }.sortedWith(compareByDescending<FundingCell> { it.capacity }.thenBy { it.key })
            return FundingSnapshot(body.getInt("input_limit"), cells)
        }
    }
}

private val feeFormat = Regex("[0-9]+(?:\\.[0-9]{0,8})?")

private fun fundingFee(fee: String): BigInteger? = fee.trim().takeIf(feeFormat::matches)?.toBigDecimal()
    ?.movePointRight(8)?.toBigIntegerExact()?.takeIf { it.signum() > 0 }

internal class FundingCellsState {
    var snapshot by mutableStateOf<FundingSnapshot?>(null)
    var error by mutableStateOf<String?>(null)
    var loading by mutableStateOf(true)
    var request by mutableIntStateOf(0)
    fun refresh() { request++ }
}

@Composable
internal fun rememberFundingCells(model: WalletModel, chain: RecipientChain?, active: Boolean,
    recipients: List<PaymentRecipient>? = null, consolidation: Boolean = false, followTip: Boolean = false): FundingCellsState {
    val reservations = if (followTip) chain?.let(model::balanceReservations) else null
    val state = remember(model, chain, model.profile, model.account, recipients, consolidation, reservations) { FundingCellsState() }
    val receiptChanges = if (followTip) null else model.receipts
    LaunchedEffect(state, active, state.request, receiptChanges) {
        if (!active || chain == null) return@LaunchedEffect
        suspend fun refresh() {
            state.loading = true
            state.error = null
            try {
                state.snapshot = if (recipients == null) model.fundingCells(chain, consolidation) else model.batchFundingCells(chain, recipients)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                state.snapshot = null
                state.error = failure.localizedMessage ?: "Couldn't load funding Cells"
            } finally {
                state.loading = false
            }
        }
        if (followTip) {
            snapshotFlow { if (chain == RecipientChain.CKB) model.ckbIndex else model.stemHead }
                .conflate().collect { refresh() }
        } else refresh()
    }
    return state
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FundingCellPicker(chain: RecipientChain, state: FundingCellsState, currentMode: CellSelectionMode,
    current: List<String>, apply: (CellSelectionMode, List<String>) -> Unit, dismiss: () -> Unit) {
    var mode by rememberSaveable { mutableStateOf(currentMode) }
    var selected by rememberSaveable { mutableStateOf(ArrayList(current)) }
    val snapshot = state.snapshot
    val active = selected.filter { key -> snapshot?.available?.any { it.key == key } == true }
    ModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Heading(stringResource(R.string.funding_cells), chain.label)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (choice in CellSelectionMode.entries) {
                    WalletFilterChip(mode == choice, { mode = choice }, { Text(stringResource(choice.label)) }, Modifier.weight(1f))
                }
            }
            SelectionCount(active.size, snapshot?.limit, mode == CellSelectionMode.EXCLUDE)
            LazyColumn(Modifier.weight(1f, fill = false).testTag("funding-cell-list")) {
                items(snapshot?.cells.orEmpty(), key = FundingCell::key) { cell ->
                    FundingCellRow(cell, cell.key in active, !state.loading && active.size < (snapshot?.limit ?: 0)) {
                        selected = ArrayList(if (it) active + cell.key else active - cell.key)
                    }
                }
                item { FundingCellStatus(state, showRefresh = false) }
            }
            Primary(stringResource(R.string.funding_apply_selection), active.isNotEmpty() && !state.loading) { apply(mode, active) }
            WalletTextButton(onClick = { apply(CellSelectionMode.EXACT, emptyList()) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.funding_apply_automatic))
            }
        }
    }
}

@Composable
internal fun ManageCells(model: WalletModel, chain: RecipientChain, changeChain: (RecipientChain) -> Unit,
    modifier: Modifier, back: () -> Unit) {
    val focus = LocalFocusManager.current
    val state = rememberFundingCells(model, chain, active = true, consolidation = true)
    var selected by rememberSaveable(chain) { mutableStateOf(arrayListOf<String>()) }
    var fee by rememberSaveable(chain) { mutableStateOf("0.001") }
    val snapshot = state.snapshot
    val active = snapshot?.available.orEmpty().filter { it.key in selected }
    val outputs = maxOf(1, active.mapNotNull(FundingCell::assetKey).distinct().size)
    val address = model.account?.optString(chain.profileKey).orEmpty()
    val feeUnits = fundingFee(fee)
    val afterFee = feeUnits?.let { active.sumOf(FundingCell::capacity) - it }
    Column(modifier.fillMaxHeight().padding(horizontal = 24.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PageHeading(stringResource(R.string.funding_combine_title), model.accounts.selected.displayName(),
            stringResource(R.string.back_assets), !model.busy, back)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (option in RecipientChain.entries) {
                WalletFilterChip(chain == option, { focus.clearFocus(); model.dismissError(); changeChain(option) }, { Text(option.label) },
                    modifier = Modifier.weight(1f), enabled = !model.busy)
            }
        }
        Text(stringResource(R.string.funding_combine_help),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            SelectionCount(active.size, snapshot?.limit, modifier = Modifier.weight(1f))
            WalletTextButton(onClick = {
                selected = arrayListOf()
                model.dismissError()
            }, enabled = selected.isNotEmpty() && !model.busy) {
                Text(stringResource(R.string.funding_clear_selection))
            }
        }
        LazyColumn(Modifier.weight(1f).testTag("combine-cell-list"),
            contentPadding = PaddingValues(bottom = 4.dp)) {
            items(snapshot?.cells.orEmpty(), key = FundingCell::key) { cell ->
                val checked = active.any { it.key == cell.key }
                FundingCellRow(cell, checked, !state.loading && active.size < (snapshot?.limit ?: 0), enabled = !model.busy) {
                    model.dismissError()
                    selected = ArrayList(if (it) active.map(FundingCell::key) + cell.key else selected - cell.key)
                }
            }
            item { FundingCellStatus(state, showRefresh = true) }
        }
        NetworkFee(fee, { fee = it }, !model.busy)
        Alert(model.error)
        if (active.size >= 2) {
            val preview = when {
                outputs >= active.size -> stringResource(R.string.funding_cannot_combine)
                afterFee?.signum() == 1 -> stringResource(R.string.funding_combine_preview, consolidationCount(active.size, outputs),
                    localizedDecimal(capacity(afterFee.toString()), walletLocale()))
                else -> null
            }
            if (preview != null) Text(preview,
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        Primary(stringResource(if (model.busy) R.string.preparing else R.string.funding_review_consolidation),
            active.size > outputs && afterFee?.signum() == 1 && address.isNotBlank() && !state.loading && !model.busy,
            R.drawable.stemkey_ic_clipboard_text) {
            focus.clearFocus()
            model.review(chain.consolidation, address, "0", fee, funding = FundingChoice(true, active.map(FundingCell::key)))
        }
    }
}

@Composable
private fun consolidationCount(before: Int, after: Int) = pluralStringResource(R.plurals.funding_combine_count, after, before, after)

@Composable
internal fun ConsolidationSummary(details: JSONObject, transactionId: String, legacyInputs: List<JSONObject> = emptyList()) {
    val locale = walletLocale()
    fun ckb(units: String) = localizedDecimal(capacity(units), locale)
    val before = details.getInt("before")
    val after = details.getInt("after")
    ReviewRow(stringResource(R.string.funding_combine_count_label), consolidationCount(before, after))
    val inputs = details.optJSONArray("input_cells")?.objects()
    DetailsDisclosure(stringResource(R.string.funding_combine_inputs)) {
        fun reference(point: JSONObject) = "${point.getString("tx_hash")}:${hexLong(point.getString("index"))}"
        if (inputs != null) {
            inputs.forEachIndexed { index, input ->
                ReviewRow(stringResource(R.string.funding_combine_input, index + 1, ckb(input.getString("capacity"))),
                    reference(input.getJSONObject("out_point")), identifier = true,
                    details = listOfNotNull(input.optJSONObject("asset")?.let { paymentAssetLabel(it, locale) }),
                    copySubject = stringResource(R.string.funding_input_numbered, index + 1))
            }
        } else {
            legacyInputs.forEachIndexed { index, point ->
                val label = stringResource(R.string.funding_input_numbered, index + 1)
                ReviewRow(label, reference(point), identifier = true)
            }
            if (legacyInputs.isEmpty()) Text(stringResource(R.string.funding_combine_legacy_inputs),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
    DetailsDisclosure(stringResource(R.string.funding_combine_outputs)) {
        val outputs = details.getJSONArray("outputs").objects()
        for (output in outputs) {
            val index = output.getInt("index")
            ReviewRow(stringResource(R.string.funding_combine_output, index + 1, ckb(output.getString("capacity"))),
                "$transactionId:$index", identifier = true, details = listOfNotNull(paymentAssetLabel(output, locale)),
                copySubject = stringResource(R.string.funding_output_numbered, index + 1))
        }
        if (outputs.any { it.has("id") }) {
            DetailsDisclosure(stringResource(R.string.funding_combine_asset_ids)) { AssetIdentifiers(outputs) }
        }
    }
}

@Composable
private fun SelectionCount(count: Int, limit: Int?, exclude: Boolean = false, modifier: Modifier = Modifier) {
    val label = if (limit == null) {
        pluralStringResource(if (exclude) R.plurals.funding_excluded_count else R.plurals.funding_selected_count, count, count)
    } else stringResource(if (exclude) R.string.funding_excluded_limit else R.string.funding_selected_limit, count, limit)
    Text(label,
        modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun FundingCellStatus(state: FundingCellsState, showRefresh: Boolean) {
    if (state.loading) Text(stringResource(R.string.funding_loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
    Alert(state.error)
    if (!state.loading && state.error == null && state.snapshot?.cells?.isEmpty() == true) {
        Text(stringResource(R.string.funding_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (!state.loading && (showRefresh || state.error != null)) {
        WalletTextButton(onClick = state::refresh, icon = R.drawable.stemkey_ic_arrows_clockwise) {
            Text(stringResource(R.string.refresh_cells))
        }
    }
}

@Composable
private fun FundingCellRow(cell: FundingCell, selected: Boolean, canAdd: Boolean, enabled: Boolean = true,
    toggle: (Boolean) -> Unit) {
    val canToggle = enabled && (selected || (!cell.reserved && canAdd))
    Column {
        Row(Modifier.fillMaxWidth().heightIn(min = ControlHeight).testTag("funding-cell:${cell.key}")
            .toggleable(selected, enabled = canToggle, role = Role.Checkbox, onValueChange = toggle)
            .padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Checkbox(selected, onCheckedChange = null, enabled = canToggle)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("${localizedDecimal(capacity(cell.capacity.toString()), walletLocale())} CKB", style = MaterialTheme.typography.titleMedium)
                Text(cell.label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                cell.asset?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                if (cell.reserved) Text(stringResource(R.string.funding_pending), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}
