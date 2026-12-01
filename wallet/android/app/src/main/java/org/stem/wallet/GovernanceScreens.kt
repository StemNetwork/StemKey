package org.stem.wallet

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
private fun governanceDate(ms: Long) = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
    .withLocale(walletLocale()).withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(ms))

@Composable
private fun ballotLabel(choice: String) = stringResource(when (choice) {
    "against" -> R.string.proposal_against
    "abstain" -> R.string.governance_vote_abstain
    else -> R.string.governance_vote_for
})

private val GovernanceOperation.agendaLabel: Int
    get() = when (this) {
        GovernanceOperation.VOTE -> R.string.governance_action_vote
        GovernanceOperation.RELEASE -> R.string.governance_action_release
        GovernanceOperation.EXECUTE -> R.string.governance_action_execute
        GovernanceOperation.ARCHIVE -> R.string.governance_action_archive
        GovernanceOperation.PROPOSE -> R.string.governance_new_proposal
        GovernanceOperation.CREATE -> R.string.governance_create_community
    }

private val GovernanceAgendaItem.dateLabel: Int
    get() = if (proposal.closed) R.string.governance_treasury_unlocks else R.string.governance_voting_closes

@Composable
internal fun GovernanceAgendaRow(item: GovernanceAgendaItem, owner: String?, enabled: Boolean,
    showAction: Boolean, open: () -> Unit) {
    val action = item.action?.takeIf { showAction }
    val label = action?.agendaLabel ?: item.proposal.status(owner).label
    val status = stringResource(label)
    val detail = item.deadline?.let { "$status · ${stringResource(item.dateLabel)} · ${governanceDate(it)}" } ?: status
    SpaceChoice(item.proposal.title, detail, Modifier.testTag("governance-proposal-${item.proposal.id}"), enabled,
        showChevron = true, action = open)
}

private fun votingAsset(power: JSONObject, assets: List<GovernanceAsset>): GovernanceAsset = when (power.getString("kind")) {
    "capacity" -> GovernanceAsset.capacity()
    "collectibles" -> GovernanceAsset(null, "collectibles", 0, true, "0")
    else -> power.getString("type_hash").let { type ->
        assets.firstOrNull { it.type == type } ?: GovernanceAsset(type, "token units", 0, false, "0")
    }
}

@Composable
internal fun CreateGovernance(model: WalletModel, modifier: Modifier, back: () -> Unit) {
    var fee by rememberSaveable { mutableStateOf("0.001") }
    var reserve by rememberSaveable { mutableStateOf("30") }
    var draft by remember { mutableStateOf<JSONObject?>(null) }
    var assets by remember { mutableStateOf<List<GovernanceAsset>>(emptyList()) }
    var problem by remember { mutableStateOf<String?>(null) }
    val focus = LocalFocusManager.current
    LaunchedEffect(model.account) {
        try {
            assets = model.governanceWalletAssets()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            problem = failure.message
        }
    }
    Page(modifier, footer = {
        Primary(stringResource(R.string.space_review_community), draft != null && reserve.isNotBlank() && fee.isNotBlank() && !model.busy) {
            focus.clearFocus()
            runCatching { governanceUnits(reserve, 8) }.onSuccess { value ->
                problem = null
                model.reviewGovernance(JSONObject().put("operation", "create").put("charter", draft)
                    .put("reserve", value).put("fee", fee).charterAsset(draft, assets))
            }.onFailure { problem = it.message }
        }
    }) {
        PageHeading(stringResource(R.string.governance_create_community), stringResource(R.string.weighted_governance),
            stringResource(R.string.create_space), !model.busy, back)
        GovernanceCharterFields(null, assets, !model.busy) { draft = it }
        DetailsDisclosure(stringResource(R.string.governance_storage_reserve)) {
            Field(stringResource(R.string.governance_reserve_ckb), reserve, { reserve = it }, type = KeyboardType.Decimal)
        }
        NetworkFee(fee, { fee = it }, !model.busy)
        Alert(problem ?: model.error)
    }
}

@Composable
private fun GovernanceCharterFields(initial: JSONObject?, assets: List<GovernanceAsset>, enabled: Boolean, change: (JSONObject?) -> Unit) {
    val rules = initial?.getJSONObject("rules")
    val power = rules?.getJSONObject("power")
    val startingAsset = power?.let { votingAsset(it, assets) } ?: GovernanceAsset.capacity()
    var name by rememberSaveable { mutableStateOf(initial?.optString("name").orEmpty()) }
    var purpose by rememberSaveable { mutableStateOf(initial?.optString("purpose").orEmpty()) }
    var mode by rememberSaveable { mutableStateOf(power?.optString("kind") ?: "capacity") }
    var tokenId by rememberSaveable { mutableStateOf(power?.optString("type_hash").orEmpty()) }
    val startingTitles = power?.optJSONArray("type_hashes")
    var titles by rememberSaveable {
        mutableStateOf(ArrayList(startingTitles?.let { entries -> List(entries.length(), entries::getString) }.orEmpty()))
    }
    var quorum by rememberSaveable { mutableStateOf(rules?.let { startingAsset.display(it.getString("quorum")) } ?: "100") }
    var proposer by rememberSaveable { mutableStateOf(rules?.let { startingAsset.display(it.getString("proposal_power")) } ?: "50") }
    var support by rememberSaveable {
        mutableStateOf(rules?.getInt("support_bps")?.let { decimalUnits(it.toString(), 2) } ?: "60")
    }
    var duration by rememberSaveable { mutableStateOf(rules?.getLong("duration_ms")?.let { (it / 60_000L).toString() } ?: "10") }
    var unlock by rememberSaveable {
        mutableStateOf(rules?.getLong("unlock_at_ms")?.takeIf { it > 0L }?.let { Instant.ofEpochMilli(it).toString() }.orEmpty())
    }
    var proposalBond by rememberSaveable { mutableStateOf(rules?.let { capacity(it.getString("proposal_bond")) } ?: "5") }
    var voteBond by rememberSaveable { mutableStateOf(rules?.let { capacity(it.getString("vote_bond")) } ?: "5") }
    var choosing by rememberSaveable { mutableStateOf(false) }
    val token = assets.firstOrNull { it.type == tokenId && !it.unique } ?: startingAsset.takeIf { it.type == tokenId }
    val decimals = if (mode == "capacity") 8 else if (mode == "token") token?.decimals ?: 0 else 0
    val unit = if (mode == "capacity") "CKB" else if (mode == "collectibles") stringResource(R.string.space_collectible_units)
        else token?.label?.takeUnless { it == "token units" } ?: stringResource(R.string.space_token_units)
    val data = remember(name, purpose, mode, tokenId, titles, quorum, proposer, support, duration, unlock, proposalBond, voteBond, decimals) {
        runCatching {
            require(name.isNotBlank() && name.trim().toByteArray().size <= 96)
            val asset = JSONObject().put("kind", mode)
            if (mode == "token") asset.put("type_hash", tokenId.also { require(it.isNotBlank()) })
            if (mode == "collectibles") asset.put("type_hashes", JSONArray(titles.also { require(it.isNotEmpty()) }))
            val quorumUnits = governanceUnits(quorum, decimals).also { require(it != "0") }
            val proposerUnits = governanceUnits(proposer, decimals).also { require(it != "0") }
            val threshold = governanceUnits(support, 2).toInt().also { require(it in 1..10_000) }
            val minutes = duration.toLong().also { require(it in 1..129_600) }
            val date = if (unlock.isBlank()) 0L else Instant.parse(unlock.trim()).toEpochMilli().also { require(it >= 0) }
            JSONObject().put("name", name.trim()).put("purpose", purpose.trim()).put("rules", JSONObject()
                .put("power", asset).put("quorum", quorumUnits).put("proposal_power", proposerUnits).put("support_bps", threshold)
                .put("duration_ms", minutes * 60_000L).put("unlock_at_ms", date)
                .put("proposal_bond", governanceUnits(proposalBond, 8).also { require(it != "0") })
                .put("vote_bond", governanceUnits(voteBond, 8).also { require(it != "0") }))
        }.getOrNull()
    }
    LaunchedEffect(data) { change(data) }
    Field(stringResource(R.string.governance_community_name), name, { name = it })
    Field(stringResource(R.string.governance_purpose), purpose, { purpose = it }, lines = 2)
    Text(stringResource(R.string.space_voting_asset), style = MaterialTheme.typography.titleMedium)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("capacity" to "CKB", "token" to stringResource(R.string.activity_asset_token),
            "collectibles" to stringResource(R.string.watch_collectibles)).forEach { (option, label) ->
            WalletFilterChip(option == mode, { mode = option }, label = { Text(label) }, enabled = enabled)
        }
    }
    if (mode == "token") {
        val choices = assets.filter { it.type != null && !it.unique }
        Secondary(token?.label ?: stringResource(R.string.governance_choose_voting_token), enabled && choices.isNotEmpty()) { choosing = true }
        if (choices.isEmpty() && tokenId.isBlank()) Text(stringResource(R.string.governance_no_voting_tokens), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (choosing) GovernanceAssetPicker(stringResource(R.string.governance_voting_token), choices, { asset ->
            tokenId = requireNotNull(asset.type)
            choosing = false
        }) { choosing = false }
    }
    if (mode == "collectibles") {
        val labels = assets.filter { it.unique && it.type != null }.associateBy { requireNotNull(it.type) }
        (labels.keys + titles).forEach { id ->
            val selected = id in titles
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Checkbox(selected, modifier = Modifier.testTag("governance-eligible-collectible-$id"), onCheckedChange = { checked ->
                    titles = ArrayList(if (checked) titles + id else titles.filterNot { it == id })
                }, enabled = enabled && (selected || titles.size < 32))
                Text(labels[id]?.label ?: id, modifier = Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (labels.isEmpty() && titles.isEmpty()) Text(stringResource(R.string.governance_no_eligible_collectibles),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Field(stringResource(R.string.governance_quorum_in, unit), quorum, { quorum = it }, type = KeyboardType.Decimal)
    Field(stringResource(R.string.governance_minimum_weight_in, unit), proposer, { proposer = it }, type = KeyboardType.Decimal)
    Field(stringResource(R.string.governance_support_percent), support, { support = it }, type = KeyboardType.Decimal)
    Field(stringResource(R.string.governance_voting_minutes), duration, { duration = it }, type = KeyboardType.Number)
    DetailsDisclosure(stringResource(R.string.governance_lock_and_deposits)) {
        Field(stringResource(R.string.governance_treasury_unlock_utc), unlock, { unlock = it }, identifier = true)
        Field(stringResource(R.string.governance_proposal_deposit_ckb), proposalBond, { proposalBond = it }, type = KeyboardType.Decimal)
        Field(stringResource(R.string.governance_vote_deposit_ckb), voteBond, { voteBond = it }, type = KeyboardType.Decimal)
    }
}

@Composable
internal fun GovernanceHome(model: WalletModel, entry: GovernanceCommunity, modifier: Modifier,
    fund: (String) -> Unit, fundAssets: (String) -> Unit, back: () -> Unit) {
    val owner = model.account?.optString("stem_lock_hash")
    val receipts = model.governanceReceipts(entry)
    val pending = receipts.firstOrNull(Receipt::pending)
    var snapshot by remember(entry.id, owner, model.profile) { mutableStateOf<GovernanceSnapshot?>(null) }
    var problem by remember(entry.id, owner, model.profile) { mutableStateOf<String?>(null) }
    var refresh by remember(entry.id, owner) { mutableIntStateOf(0) }
    var proposalId by rememberSaveable(entry.id, owner) { mutableStateOf<Long?>(null) }
    var drafting by rememberSaveable(entry.id, owner) { mutableStateOf(false) }
    val request = refresh to receipts.map { it.id to it.phase }
    var fresh by remember(entry.id, owner, model.profile, request) { mutableStateOf(false) }
    val mayAct = fresh && pending == null
    LaunchedEffect(entry.id, owner, model.profile, request) {
        problem = null
        try {
            snapshot = model.governance(entry.reference)
            fresh = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            problem = failure.message
        }
    }
    LaunchedEffect(snapshot, pending?.id) {
        val view = snapshot ?: return@LaunchedEffect
        if (pending != null) return@LaunchedEffect
        val deadline = view.proposals.mapNotNull { it.deadline(view.networkTime) }
            .filter { it > view.networkTime }.minOrNull()
        if (deadline != null) {
            delay((deadline - view.networkTime + 350L).coerceIn(750L, 60_000L))
            refresh++
        }
    }
    fun home() {
        proposalId = null
        drafting = false
        model.dismissError()
        refresh++
    }
    BackHandler(enabled = (proposalId != null || drafting) && !model.busy, onBack = ::home)
    val view = snapshot
    val selected = view?.proposals?.firstOrNull { it.id == proposalId }
    when {
        drafting && view != null -> DraftGovernanceProposal(model, view, mayAct, problem, modifier,
            refresh = { refresh++ }, back = ::home)
        selected != null -> GovernanceProposalScreen(model, checkNotNull(view), selected, pending,
            fresh, problem, modifier, refresh = { refresh++ }, back = ::home)
        else -> {
            val agenda = view?.agenda(owner).orEmpty()
            val next = agenda.firstOrNull { it.action != null }.takeIf { mayAct }
            val ownOpen = agenda.firstOrNull { !it.proposal.closed && it.proposal.data.getString("proposer") == owner }
            val canPropose = owner != null && ownOpen == null && agenda.size < 8 && mayAct && !model.busy
            Page(modifier, footer = {
                if (view != null) {
                    val label = stringResource(R.string.governance_new_proposal)
                    val start = {
                        drafting = true
                        model.dismissError()
                    }
                    if (next == null) Primary(label, canPropose, R.drawable.stemkey_ic_plus, start)
                    else Secondary(label, canPropose, R.drawable.stemkey_ic_plus, start)
                }
            }) {
                PageHeading(view?.community?.name ?: entry.name, stringResource(R.string.weighted_governance),
                    stringResource(R.string.spaces), !model.busy, back)
                if (pending != null) WalletReceiptLink(stringResource(R.string.receipt_open_pending), enabled = !model.busy) { model.showReceipt(pending.id) }
                if (next != null) {
                    Column(Modifier.fillMaxWidth().testTag("governance-next-action")) {
                        Text(stringResource(R.string.governance_next_action), style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary)
                        GovernanceAgendaRow(next, owner, !model.busy, showAction = true) { proposalId = next.proposal.id }
                    }
                }
                if (view != null) {
                    if (!fresh) GovernanceStateNotice(problem)
                    view.charter.optString("purpose").takeIf(String::isNotBlank)?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    val treasury = localizedDecimal(capacity(view.treasuryCapacity), walletLocale())
                    ReviewRow(stringResource(R.string.governance_treasury_balance), "$treasury CKB", emphasized = true)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        WalletTextButton({ fund(view.treasuryAddress) }, enabled = mayAct && !model.busy,
                            icon = R.drawable.stemkey_ic_arrow_up_right) { Text(stringResource(R.string.governance_fund_treasury)) }
                        WalletTextButton({ refresh++ }, enabled = !model.busy, icon = R.drawable.stemkey_ic_arrows_clockwise) {
                            Text(stringResource(R.string.refresh))
                        }
                    }
                    if (model.hasTreasuryAssets(RecipientChain.STEM)) {
                        Secondary(stringResource(R.string.governance_fund_with_assets), mayAct && !model.busy,
                            R.drawable.stemkey_ic_arrow_up_right) { fundAssets(view.treasuryAddress) }
                    }
                    if (view.treasury.size > 1) DetailsDisclosure(stringResource(R.string.governance_treasury_assets)) {
                        view.treasury.drop(1).forEach { ReviewRow(it.label, it.display()) }
                    }
                    val remaining = agenda.filter { it.proposal.id != next?.proposal?.id }
                    if (remaining.isNotEmpty() || agenda.isEmpty())
                        Text(stringResource(R.string.proposals), style = MaterialTheme.typography.titleLarge)
                    if (agenda.isEmpty()) Text(stringResource(R.string.governance_no_proposals),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    remaining.forEach { item ->
                        GovernanceAgendaRow(item, owner, !model.busy, showAction = mayAct) { proposalId = item.proposal.id }
                    }
                    if (ownOpen != null) Text(stringResource(R.string.governance_own_proposal_closes,
                        governanceDate(ownOpen.proposal.closes)), color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall)
                    else if (agenda.size >= 8) Text(stringResource(R.string.governance_proposal_limit),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    DetailsDisclosure(stringResource(R.string.governance_community_rules)) {
                        GovernanceRules(view.charter.getJSONObject("rules"), view.walletAssets + view.treasury)
                    }
                    DetailsDisclosure(stringResource(R.string.governance_treasury_address)) {
                        ReviewRow(stringResource(R.string.chain_address, "Stem"), view.treasuryAddress, identifier = true)
                    }
                    CopySpaceInvitation(entry.reference)
                    JsonDocumentActions(stringResource(R.string.governance_share_community),
                        stringResource(R.string.governance_copy_reference), "stem-community-${entry.id.takeLast(8)}.json",
                        entry.reference.toString())
                } else if (pending == null && problem == null) GovernanceStateNotice(null)
                if (view == null && problem != null && pending == null) {
                    Secondary(stringResource(R.string.governance_try_again), !model.busy,
                        R.drawable.stemkey_ic_arrows_clockwise) { refresh++ }
                }
                Alert(model.error ?: problem.takeIf { view == null && pending == null })
            }
        }
    }
}

@Composable
private fun GovernanceStateNotice(problem: String?, retry: (() -> Unit)? = null) {
    Text(stringResource(if (problem == null) R.string.governance_checking else R.string.governance_showing_last_checked),
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    if (problem != null && retry != null) {
        WalletTextButton(retry, icon = R.drawable.stemkey_ic_arrows_clockwise) { Text(stringResource(R.string.refresh)) }
    }
}

private fun GovernanceSnapshot.form(operation: GovernanceOperation, fee: String, proposal: Long? = null) =
    JSONObject().put("operation", operation.wire).put("fee", fee).put("proposal", proposal)
        .put("community", community.reference).put("expected_state", state.getJSONObject("state_point").outPointBytes())

private fun JSONObject.assetLabel(asset: GovernanceAsset) = put("asset_label", asset.label).put("asset_decimals", asset.decimals)
private fun JSONObject.payoutLabel(asset: GovernanceAsset?) = put("payout_label", asset?.label).put("payout_decimals", asset?.decimals)

private class CollectibleBallot(val choices: List<GovernanceAsset>, val selected: List<String>) {
    private val chosen = choices.filter { it.type in selected }
    val availableSelection = chosen.map { checkNotNull(it.type) }
    val hasUnavailable = chosen.size != selected.size

    fun canReview(minimum: BigInteger) = !hasUnavailable && chosen.size in 1..MAX_VOTING_COLLECTIBLES && chosen.size.toBigInteger() >= minimum

    fun write(form: JSONObject): JSONObject = form.put("stake_amount", chosen.size.toString()).put("stake_types", JSONArray(availableSelection))
        .put("voting_collectible_labels", JSONObject().apply { chosen.forEach { put(checkNotNull(it.type), it.label) } })
}

private fun collectibleBallot(power: JSONObject, walletAssets: List<GovernanceAsset>, selected: List<String>): CollectibleBallot? {
    if (power.getString("kind") != "collectibles") return null
    val types = power.getJSONArray("type_hashes")
    val eligible = List(types.length(), types::getString).toSet()
    return CollectibleBallot(walletAssets.filter { it.unique && it.amount == "1" && it.type in eligible }.distinctBy(GovernanceAsset::type), selected)
}

@Composable
private fun CollectibleBallotFields(ballot: CollectibleBallot, minimum: BigInteger, enabled: Boolean, choose: (List<String>) -> Unit) {
    Text(stringResource(R.string.governance_choose_voting_collectibles), style = MaterialTheme.typography.titleMedium)
    if (ballot.choices.isEmpty()) Text(stringResource(R.string.governance_no_eligible_collectibles), color = MaterialTheme.colorScheme.onSurfaceVariant)
    else Text(stringResource(R.string.governance_collectible_selection_count, ballot.selected.size, minimum.toString()),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (ballot.hasUnavailable) {
        Text(stringResource(R.string.governance_collectible_selection_changed), color = MaterialTheme.colorScheme.onSurfaceVariant)
        WalletTextButton(onClick = { choose(ballot.availableSelection) }, enabled = enabled) {
            Text(stringResource(R.string.governance_remove_unavailable_collectibles))
        }
    }
    for (asset in ballot.choices) {
        val type = checkNotNull(asset.type)
        val checked = type in ballot.selected
        val toggleEnabled = enabled && (checked || ballot.selected.size < MAX_VOTING_COLLECTIBLES)
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("governance-vote-collectible-$type")
            .toggleable(checked, enabled = toggleEnabled, role = Role.Checkbox) { next ->
                choose(if (next) ballot.selected + type else ballot.selected - type)
            }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Checkbox(checked, onCheckedChange = null, enabled = toggleEnabled)
            Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                Text(asset.label, style = MaterialTheme.typography.bodyLarge)
                Text(shortAssetId(type), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun JSONObject.ballotWeight(ballot: CollectibleBallot?, weight: String, asset: GovernanceAsset) =
    ballot?.write(this) ?: put("stake_amount", governanceUnits(weight, asset.decimals))
private fun JSONObject.charterAsset(charter: JSONObject?, assets: List<GovernanceAsset>): JSONObject {
    val power = charter?.getJSONObject("rules")?.getJSONObject("power") ?: return this
    val selected = votingAsset(power, assets)
    return put("charter_asset", selected.type?.let {
        JSONObject().put("id", it).put("kind", "token").put("label", selected.label).put("decimals", selected.decimals).put("amount", "0")
    })
}

@Composable
private fun DraftGovernanceProposal(model: WalletModel, view: GovernanceSnapshot, mayAct: Boolean, loadError: String?,
    modifier: Modifier, refresh: () -> Unit, back: () -> Unit) {
    var title by rememberSaveable { mutableStateOf("") }
    var details by rememberSaveable { mutableStateOf("") }
    var kind by rememberSaveable { mutableStateOf("resolution") }
    var weight by rememberSaveable { mutableStateOf("") }
    var selectedCollectibles by rememberSaveable(view.community.id, model.accounts.selectedIndex) { mutableStateOf(arrayListOf<String>()) }
    var recipient by rememberSaveable { mutableStateOf("") }
    var amount by rememberSaveable { mutableStateOf("") }
    var paymentType by rememberSaveable { mutableStateOf<String?>(null) }
    var fee by rememberSaveable { mutableStateOf("0.001") }
    var draft by remember { mutableStateOf<JSONObject?>(null) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val focus = LocalFocusManager.current
    val rules = view.charter.getJSONObject("rules")
    val power = rules.getJSONObject("power")
    val asset = votingAsset(power, view.walletAssets + view.treasury)
    val ballot = collectibleBallot(power, view.walletAssets, selectedCollectibles)
    val minimum = rules.getString("proposal_power").toBigInteger()
    val payout = view.treasury.firstOrNull { it.type == paymentType } ?: view.treasury.first()
    val valid = title.isNotBlank() && (ballot?.canReview(minimum) ?: weight.isNotBlank()) && fee.isNotBlank() && when (kind) {
        "payment" -> recipient.isNotBlank() && (payout.unique || amount.isNotBlank())
        "rules" -> draft != null && details.isNotBlank()
        else -> details.isNotBlank()
    }
    Page(modifier, footer = {
        Primary(stringResource(R.string.governance_review_proposal), valid && mayAct && !model.busy, R.drawable.stemkey_ic_clipboard_text, action = {
            focus.clearFocus()
            runCatching {
                val decision = JSONObject().put("kind", kind)
                if (kind == "payment") decision.put("asset", payout.paymentAsset()).put("recipient", recipient.trim())
                    .put("amount", if (payout.unique) "1" else governanceUnits(amount, payout.decimals))
                if (kind == "rules") decision.put("charter", draft)
                view.form(GovernanceOperation.PROPOSE, fee).put("title", title).put("details", details)
                    .ballotWeight(ballot, weight, asset).put("decision", decision)
                    .assetLabel(asset).payoutLabel(payout).charterAsset(draft.takeIf { kind == "rules" }, view.walletAssets + view.treasury)
            }.onSuccess { problem = null; model.reviewGovernance(it) }.onFailure { problem = it.message }
        })
    }) {
        PageHeading(stringResource(R.string.governance_new_proposal), view.community.name,
            stringResource(R.string.governance_community), !model.busy, back)
        if (!mayAct) GovernanceStateNotice(loadError, refresh)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("resolution" to R.string.governance_resolution, "payment" to R.string.governance_payment,
                "rules" to R.string.governance_rules).forEach { (id, label) ->
                WalletFilterChip(kind == id, { kind = id }, label = { Text(stringResource(label)) }, enabled = !model.busy)
            }
        }
        Field(stringResource(R.string.governance_proposal_title), title, { title = it })
        Field(stringResource(R.string.governance_proposal_details), details, { details = it }, lines = 2)
        if (kind == "payment") {
            Secondary("Treasury asset · ${payout.label}", !model.busy && view.treasury.size > 1) { choosing = true }
            Field("Stem recipient", recipient, { recipient = it }, identifier = true)
            if (!payout.unique) Field("Payment amount in ${payout.label}", amount, { amount = it }, type = KeyboardType.Decimal)
        }
        if (kind == "rules") GovernanceCharterFields(view.charter, view.walletAssets + view.treasury, !model.busy) { draft = it }
        if (ballot == null) Field(stringResource(R.string.governance_weight_in, asset.label), weight, { weight = it }, type = KeyboardType.Decimal)
        else CollectibleBallotFields(ballot, minimum, mayAct && !model.busy) { selectedCollectibles = ArrayList(it) }
        Text(stringResource(R.string.governance_proposal_supports), color = MaterialTheme.colorScheme.onSurfaceVariant)
        NetworkFee(fee, { fee = it }, !model.busy)
        Alert(problem ?: model.error)
    }
    if (choosing) GovernanceAssetPicker("Treasury asset", view.treasury, {
        paymentType = it.type
        amount = ""
        choosing = false
    }) { choosing = false }
}

@Composable
private fun GovernanceProposalScreen(model: WalletModel, view: GovernanceSnapshot, proposal: GovernanceProposal,
    pending: Receipt?, fresh: Boolean, loadError: String?, modifier: Modifier, refresh: () -> Unit, back: () -> Unit) {
    var fee by rememberSaveable(proposal.id) { mutableStateOf("0.001") }
    var choice by rememberSaveable(proposal.id) { mutableStateOf("for") }
    var weight by rememberSaveable(proposal.id) { mutableStateOf("") }
    var selectedCollectibles by rememberSaveable(view.community.id, proposal.id, model.accounts.selectedIndex) { mutableStateOf(arrayListOf<String>()) }
    var problem by remember { mutableStateOf<String?>(null) }
    val owner = model.account?.optString("stem_lock_hash")
    val action = proposal.action(owner).takeIf { fresh && pending == null }
    val power = proposal.rules.getJSONObject("power")
    val asset = votingAsset(power, view.walletAssets + view.treasury)
    val ballot = collectibleBallot(power, view.walletAssets, selectedCollectibles)
    val unit = if (ballot != null) stringResource(R.string.space_collectible_units) else asset.label
    val payout = view.treasury.firstOrNull { it.type == proposal.decision.optJSONObject("asset")?.optString("type_hash") } ?:
        if (proposal.decision.optJSONObject("asset")?.optString("kind") == "capacity") GovernanceAsset.capacity() else null
    val focus = LocalFocusManager.current
    Page(modifier, footer = if (action == null) null else ({
        val label = stringResource(when (action) {
            GovernanceOperation.VOTE -> R.string.governance_review_vote
            GovernanceOperation.RELEASE -> R.string.governance_review_release
            GovernanceOperation.EXECUTE -> R.string.governance_review_execute
            GovernanceOperation.ARCHIVE -> R.string.governance_review_archive
            else -> R.string.governance_review_proposal
        })
        val voteReady = ballot?.canReview(BigInteger.ONE) ?: weight.isNotBlank()
        Primary(label, !model.busy && fee.isNotBlank() && (action != GovernanceOperation.VOTE || voteReady)) {
            focus.clearFocus()
            runCatching {
                view.form(action, fee, proposal.id).assetLabel(asset).payoutLabel(payout).apply {
                    if (action == GovernanceOperation.VOTE) put("choice", choice).ballotWeight(ballot, weight, asset)
                }
            }.onSuccess { problem = null; model.reviewGovernance(it) }.onFailure { problem = it.message }
        }
    })) {
        PageHeading(proposal.title, view.community.name, stringResource(R.string.governance_community), !model.busy, back)
        if (!fresh) GovernanceStateNotice(loadError, refresh)
        ReviewRow(stringResource(R.string.status), stringResource(proposal.status(owner).label))
        proposal.deadline(view.networkTime)?.let { date ->
            ReviewRow(stringResource(if (proposal.closed) R.string.governance_treasury_unlocks else R.string.governance_voting_closes),
                governanceDate(date))
        }
        GovernanceTally(proposal, asset, unit)
        proposal.ballot(owner)?.let { ballot -> ReviewRow(stringResource(R.string.governance_your_vote),
            "${ballotLabel(ballot.getString("choice"))} · ${localizedDecimal(asset.display(ballot.getString("weight")), walletLocale())} $unit") }
        proposal.data.optString("details").takeIf(String::isNotBlank)?.let { ReviewRow(stringResource(R.string.governance_proposal_details), it) }
        GovernanceDecision(proposal.decision, payout?.label, payout?.decimals)
        if (pending != null) WalletReceiptLink(stringResource(R.string.receipt_open_pending), enabled = !model.busy) { model.showReceipt(pending.id) }
        if (action == GovernanceOperation.VOTE) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("for", "against", "abstain").forEach { vote ->
                    WalletFilterChip(vote == choice, { choice = vote }, label = { Text(ballotLabel(vote)) }, enabled = !model.busy)
                }
            }
            if (ballot == null) Field(stringResource(R.string.governance_weight_in, asset.label), weight, { weight = it }, type = KeyboardType.Decimal)
            else CollectibleBallotFields(ballot, BigInteger.ONE, !model.busy) { selectedCollectibles = ArrayList(it) }
        }
        if (action != null) NetworkFee(fee, { fee = it }, !model.busy)
        DetailsDisclosure(stringResource(R.string.governance_proposal_rules)) {
            GovernanceRules(proposal.rules, view.walletAssets + view.treasury)
        }
        Alert(problem ?: model.error)
    }
}

@Composable
private fun GovernanceTally(proposal: GovernanceProposal, asset: GovernanceAsset, unit: String) {
    val totals = proposal.totals
    val participation = totals.sumOf { it.toBigInteger() }
    val quorum = proposal.rules.getString("quorum")
    val progress = BigDecimal(participation).divide(quorum.toBigDecimal(), MathContext.DECIMAL32).toFloat().coerceIn(0f, 1f)
    val locale = walletLocale()
    fun display(amount: String) = localizedDecimal(asset.display(amount), locale)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.governance_vote_totals), style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(R.string.governance_vote_for, R.string.proposal_against, R.string.governance_vote_abstain).forEachIndexed { index, label ->
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(label), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(display(totals[index]), style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        Text(stringResource(R.string.governance_quorum_progress, display(participation.toString()), display(quorum), unit),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun GovernanceInvitationFacts(preview: GovernanceInvitation) {
    val locale = walletLocale()
    val height = java.text.NumberFormat.getIntegerInstance(locale).format(preview.certifiedHeight)
    preview.charter.optString("purpose").takeIf(String::isNotBlank)?.let {
        Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    ReviewRow(stringResource(R.string.space_certified_block), height)
    GovernanceRules(preview.charter.getJSONObject("rules"), emptyList())
    ReviewRow(stringResource(R.string.space_treasury_address), preview.treasuryAddress, identifier = true)
}

@Composable
private fun GovernanceRules(rules: JSONObject, assets: List<GovernanceAsset>) {
    val power = rules.getJSONObject("power")
    val asset = votingAsset(power, assets)
    val locale = walletLocale()
    val kind = power.getString("kind")
    val unknownToken = kind == "token" && assets.none { it.type == asset.type }
    val unit = when {
        kind == "collectibles" -> stringResource(R.string.space_collectible_units)
        unknownToken -> stringResource(R.string.space_token_units)
        else -> asset.label
    }
    fun count(key: String) = localizedDecimal(asset.display(rules.getString(key)), locale)
    fun ckb(key: String) = "${localizedDecimal(capacity(rules.getString(key)), locale)} CKB"
    val votingLabel = when {
        kind == "collectibles" -> stringResource(R.string.space_collectible_asset)
        unknownToken -> stringResource(R.string.space_token_asset)
        else -> asset.label
    }
    ReviewRow(stringResource(R.string.space_voting_asset), votingLabel)
    power.optString("type_hash").takeIf(String::isNotBlank)?.let {
        ReviewRow(stringResource(R.string.space_token_type), it, identifier = true)
    }
    power.optJSONArray("type_hashes")?.let { hashes ->
        (0 until hashes.length()).forEach { index ->
            ReviewRow(stringResource(R.string.space_eligible_coll), hashes.getString(index), identifier = true)
        }
    }
    ReviewRow(stringResource(R.string.space_quorum), "${count("quorum")} $unit")
    ReviewRow(stringResource(R.string.space_proposal_weight), "${count("proposal_power")} $unit")
    val support = localizedDecimal(decimalUnits(rules.getInt("support_bps").toString(), 2), locale)
    ReviewRow(stringResource(R.string.space_support), stringResource(R.string.space_percent, support))
    val minutes = (rules.getLong("duration_ms") / 60_000L).toInt()
    ReviewRow(stringResource(R.string.space_duration), pluralStringResource(R.plurals.space_voting_minutes, minutes, minutes))
    rules.optLong("unlock_at_ms").takeIf { it > 0L }?.let {
        ReviewRow(stringResource(R.string.space_treasury_unlock), governanceDate(it))
    }
    ReviewRow(stringResource(R.string.space_proposal_bond), ckb("proposal_bond"))
    ReviewRow(stringResource(R.string.space_vote_bond), ckb("vote_bond"))
}

@Composable
private fun GovernanceDecision(decision: JSONObject, payoutLabel: String?, payoutDecimals: Int?,
    charterAssets: List<GovernanceAsset> = emptyList(), executing: Boolean = false) {
    when (decision.getString("kind")) {
        "payment" -> {
            val kind = decision.getJSONObject("asset").getString("kind")
            val decimals = payoutDecimals ?: if (kind == "capacity") 8 else 0
            val label = payoutLabel?.takeIf(String::isNotBlank) ?: when (kind) {
                "capacity" -> "CKB"
                "collectible" -> stringResource(R.string.one_collectible)
                else -> stringResource(R.string.space_token_units)
            }
            val amount = localizedDecimal(decimalUnits(decision.getString("amount"), decimals), walletLocale())
            ReviewRow(stringResource(if (executing) R.string.governance_treasury_payment else R.string.governance_proposed_payment), "$amount $label")
            ReviewRow(stringResource(R.string.recipient), decision.getString("recipient"), identifier = true)
            decision.getJSONObject("asset").optString("type_hash").takeIf(String::isNotBlank)?.let {
                DetailsDisclosure(stringResource(R.string.governance_payment_asset)) {
                    ReviewRow(stringResource(R.string.watch_asset_type_hash), it, identifier = true)
                }
            }
        }
        "rules" -> {
            val charter = decision.getJSONObject("charter")
            ReviewRow(stringResource(R.string.governance_proposed_charter), charter.getString("name"))
            charter.optString("purpose").takeIf(String::isNotBlank)?.let { ReviewRow(stringResource(R.string.governance_purpose), it) }
            DetailsDisclosure(stringResource(R.string.governance_proposed_rules)) { GovernanceRules(charter.getJSONObject("rules"), charterAssets) }
        }
        else -> ReviewRow(stringResource(R.string.governance_decision), stringResource(R.string.governance_resolution))
    }
}

@Composable
internal fun GovernanceReview(model: WalletModel, plan: Plan, modifier: Modifier, confirm: () -> Unit, cancel: () -> Unit,
    appOrigin: String? = null, appDevice: String? = null) {
    val action = plan.review.getJSONObject("action_review")
    val operation = GovernanceOperation.read(action.getString("operation"))
    val charterAssets = listOfNotNull(plan.request.optJSONObject("charter_asset")?.let(GovernanceAsset::read))
    val stale = model.error == GOVERNANCE_STALE_REVIEW
    Page(modifier, footer = { Primary(stringResource(if (appOrigin == null) R.string.sign_submit else R.string.sign_return), !model.busy && !stale, confirm) }) {
        PageHeading(stringResource(operation.title), GovernanceCommunity.reviewed(plan.review).name,
            stringResource(if (appOrigin == null) R.string.back_edit_transaction else R.string.back_request), !model.busy, cancel)
        if (stale) Alert(if (appOrigin == null) "$GOVERNANCE_STALE_REVIEW. Refresh the community before reviewing again." else APP_GOVERNANCE_STALE)
        if (appOrigin != null) {
            ReviewRow(stringResource(R.string.website), appOrigin)
            appDevice?.let { ReviewRow(stringResource(R.string.browser), it) }
            ReviewRow(stringResource(R.string.review_signing_account), model.accounts.selected.displayName())
            Text(stringResource(R.string.app_governance_return_explanation), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (operation == GovernanceOperation.CREATE) {
            val charter = plan.review.getJSONObject("charter")
            charter.optString("purpose").takeIf(String::isNotBlank)?.let { ReviewRow(stringResource(R.string.governance_purpose), it) }
            GovernanceRules(charter.getJSONObject("rules"), charterAssets)
        }
        GovernanceActionFacts(action, plan.request.optString("asset_label"), plan.request.optInt("asset_decimals"),
            plan.request.optString("payout_label"), plan.request.optInt("payout_decimals"), charterAssets,
            collectibleLabels = plan.request.optJSONObject("voting_collectible_labels"))
        GovernanceDeposits(plan.review)
        ReviewRow(stringResource(R.string.network_fee), "${localizedDecimal(capacity(plan.review.getString("fee")), walletLocale())} CKB")
        DetailsDisclosure(stringResource(R.string.transaction_details)) {
            ReviewRow(stringResource(R.string.governance_treasury_address), plan.recipient, identifier = true)
            ReviewRow(stringResource(R.string.transaction_id), plan.review.getString("id"), identifier = true)
        }
        if (!stale) Alert(model.error)
    }
}

@Composable
internal fun GovernanceReceiptFacts(result: JSONObject) {
    GovernanceActionFacts(result, result.optString("asset_label"), result.optInt("asset_decimals"),
        result.optString("payout_label"), result.optInt("payout_decimals"),
        listOfNotNull(result.optJSONObject("charter_asset")?.let(GovernanceAsset::read)), includeTitle = false,
        collectibleLabels = result.optJSONObject("voting_collectible_labels"))
    GovernanceDeposits(result)
}

@Composable
private fun GovernanceDeposits(record: JSONObject) {
    val locale = walletLocale()
    record.optString("deposit_locked").takeIf { it.isNotBlank() && it != "0" }?.let {
        ReviewRow(stringResource(R.string.governance_storage_deposit), "${localizedDecimal(capacity(it), locale)} CKB")
    }
    record.optString("deposit_returned").takeIf { it.isNotBlank() && it != "0" }?.let {
        ReviewRow(stringResource(R.string.governance_deposit_returned), "${localizedDecimal(capacity(it), locale)} CKB")
    }
}

@Composable
private fun GovernanceActionFacts(action: JSONObject, voteLabel: String, voteDecimals: Int, payoutLabel: String?, payoutDecimals: Int?,
    charterAssets: List<GovernanceAsset>, includeTitle: Boolean = true, collectibleLabels: JSONObject? = null) {
    val operation = GovernanceOperation.read(action.getString("operation"))
    if (includeTitle) action.optString("title").takeIf(String::isNotBlank)?.let { ReviewRow(stringResource(R.string.governance_proposal), it) }
    action.optString("weight").takeIf(String::isNotBlank)?.let { weight ->
        val power = action.getJSONObject("power")
        val asset = votingAsset(power, emptyList())
        val label = when (power.getString("kind")) {
            "collectibles" -> stringResource(if (weight == "1") R.string.one_collectible else R.string.many_collectibles)
            "token" -> voteLabel.takeIf { it.isNotBlank() && it != "token units" } ?: stringResource(R.string.space_token_units)
            else -> asset.label
        }
        val decimals = if (voteLabel.isBlank()) asset.decimals else voteDecimals
        val title = stringResource(if (operation == GovernanceOperation.RELEASE) R.string.governance_voting_assets_returned else R.string.governance_voting_assets_locked)
        ReviewRow(title, "${localizedDecimal(decimalUnits(weight, decimals), walletLocale())} $label", emphasized = true)
        action.optJSONArray("voting_collectibles")?.let { types ->
            repeat(types.length()) { index ->
                val type = types.getString(index)
                val name = collectibleLabels?.optString(type).orEmpty().ifBlank { stringResource(R.string.activity_asset_collectible) }
                Box(Modifier.testTag("governance-reviewed-collectible-$type")) {
                    DetailsDisclosure(name, shortAssetId(type)) {
                        ReviewRow(stringResource(R.string.collectible_type_hash), type, identifier = true)
                    }
                }
            }
        }
        ReviewRow(stringResource(R.string.governance_vote), ballotLabel(action.getString("choice")))
    }
    if (operation in setOf(GovernanceOperation.PROPOSE, GovernanceOperation.VOTE, GovernanceOperation.EXECUTE)) {
        action.optJSONObject("decision")?.let { GovernanceDecision(it, payoutLabel, payoutDecimals, charterAssets, operation == GovernanceOperation.EXECUTE) }
        action.optString("details").takeIf(String::isNotBlank)?.let { ReviewRow(stringResource(R.string.governance_proposal_details), it) }
    }
    action.optLong("closes_ms").takeIf { it > 0L }?.let { ReviewRow(stringResource(R.string.governance_voting_closes), governanceDate(it)) }
    action.optString("refund_lock").takeIf(String::isNotBlank)?.let {
        ReviewRow(stringResource(R.string.governance_deposit_recipient_lock), it, identifier = true)
    }
}

@Composable
private fun GovernanceAssetPicker(title: String, assets: List<GovernanceAsset>, select: (GovernanceAsset) -> Unit, close: () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text(title) }, text = {
        Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            assets.forEach { asset ->
                WalletTextButton(onClick = { select(asset) }, modifier = Modifier.fillMaxWidth().testTag("governance-asset-${asset.type ?: "ckb"}")) {
                    Text("${asset.label} · ${asset.display()}")
                }
            }
        }
    }, confirmButton = { WalletTextButton(onClick = close) { Text(stringResource(R.string.cancel)) } })
}
