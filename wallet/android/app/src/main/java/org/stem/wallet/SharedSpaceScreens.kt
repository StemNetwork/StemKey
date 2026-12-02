package org.stem.wallet

import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
private fun spaceDate(seconds: Long): String = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
    .withLocale(walletLocale()).withZone(ZoneId.systemDefault()).format(Instant.ofEpochSecond(seconds))

internal fun WalletModel.hasTreasuryAssets(chain: RecipientChain) = when (chain) {
    RecipientChain.CKB -> tokens.isNotEmpty() || spores.isNotEmpty()
    RecipientChain.STEM -> tokens.isNotEmpty() || spores.isNotEmpty() || profile?.let { it.has("capped_token") || it.has("collectible") } == true
}

@Composable
internal fun SpacesHome(model: WalletModel, clock: SpaceProposalClock, modifier: Modifier, create: () -> Unit, intake: () -> Unit,
    open: (SharedSpace) -> Unit, proposal: (SpaceProposal) -> Unit, setup: () -> Unit, devices: () -> Unit,
    approvals: () -> Unit, receiveDevice: () -> Unit, joinGovernance: () -> Unit, openGovernance: (GovernanceCommunity) -> Unit, back: () -> Unit) {
    val connected = model.profile != null && model.account != null
    val work = if (connected) model.proposalWork(clock).filter(SpaceProposalWork::member) else emptyList()
    val first = work.firstOrNull()
    Page(modifier, footer = if (connected && first == null) ({
        Primary(stringResource(R.string.create_space), !model.busy, R.drawable.stemkey_ic_plus, create)
    }) else null) {
        PageHeading(stringResource(R.string.spaces), when {
            model.governanceAvailable -> stringResource(R.string.vaults_councils_governance)
            model.stemVaultAvailable -> stringResource(R.string.shared_vaults_time_locks)
            else -> stringResource(R.string.ckb_vaults_time_locks)
        }, backLabel = stringResource(R.string.wallet_more), back = back)
        Alert(model.error)
        first?.let { SpacePrimaryWork(model, it, showSpace = true) { proposal(it.proposal) } }
        val count = work.count(SpaceProposalWork::needsAttention) + model.pendingPeerApprovals.size
        if (connected || count > 0) {
            val number = NumberFormat.getIntegerInstance(walletLocale()).format(count)
            Secondary(if (count == 0) stringResource(R.string.approval_inbox)
                else stringResource(R.string.approval_count, number), !model.busy, R.drawable.stemkey_ic_tray, approvals)
        }
        if (!connected) {
            Secondary(stringResource(R.string.connect_networks), !model.busy, R.drawable.stemkey_ic_tree_structure, setup)
        } else {
            if (work.size > 1) {
                Text(stringResource(R.string.proposals), style = MaterialTheme.typography.titleLarge)
                for (item in work.drop(1)) {
                    SpaceProposalRow(model, item.proposal, clock, showSpace = true, stage = item.stage) { proposal(item.proposal) }
                }
            }
            if (first != null) WalletTextButton(create, enabled = !model.busy, icon = R.drawable.stemkey_ic_plus) {
                Text(stringResource(R.string.create_space))
            }
            if (model.governanceCommunities.isNotEmpty()) {
                Text(stringResource(R.string.communities), style = MaterialTheme.typography.titleLarge)
                model.governanceCommunities.forEach { community ->
                    SpaceChoice(community.name, stringResource(R.string.weighted_governance), Modifier.testTag("governance-community-${community.id}"),
                        !model.busy) { openGovernance(community) }
                }
            }
            if (model.sharedSpaces.isEmpty() && model.governanceCommunities.isEmpty() && !model.governanceAvailable)
                Text(stringResource(R.string.create_or_import_space_hint),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            model.sharedSpaces.forEach { space ->
                val rules = stringResource(R.string.shared_approval_rule, space.threshold.toString(), space.members.size.toString())
                val detail = when {
                    model.councilSuccessor(space) != null -> stringResource(R.string.previous_council, rules)
                    space.council -> stringResource(R.string.council, rules)
                    space.unlockAt != 0L -> "$rules · ${spaceDate(space.unlockAt)}"
                    else -> rules
                }
                val subtitle = if (model.stemVaultAvailable) "${space.chain.label} · $detail" else detail
                SpaceChoice(space.name, subtitle, Modifier.testTag("shared-space-${space.id}"), !model.busy) { open(space) }
            }
            Secondary(stringResource(R.string.import_space), !model.busy, R.drawable.stemkey_ic_file_arrow_up, intake)
            if (model.governanceAvailable) Secondary(stringResource(R.string.join_community), !model.busy, joinGovernance)
            Secondary(stringResource(R.string.receive_device_proposal), !model.busy, R.drawable.stemkey_ic_arrow_down_left, receiveDevice)
        }
        Secondary(stringResource(R.string.paired_devices), !model.busy, R.drawable.stemkey_ic_devices, devices)
    }
}

internal fun WalletModel.pendingWebsiteApprovals() =
    (appRequests.filter { it.state() == "pending" }.map { it.id } +
        signingRecovery.filterIsInstance<AppSigningRecovery.Website>().map { it.id }).distinct().size

internal fun WalletModel.pendingContractApprovals() =
    (externalContracts.filter { it.result == null && !it.expired() }.map { it.id } +
        signingRecovery.filterIsInstance<AppSigningRecovery.External>().map { it.id }).distinct().size

internal fun WalletModel.approvalRequestCount() = pendingWebsiteApprovals() + pendingContractApprovals()

@Composable
internal fun ApprovalInbox(model: WalletModel, clock: SpaceProposalClock, modifier: Modifier, back: () -> Unit, devices: () -> Unit,
    openRequest: (PeerInboxItem) -> Unit, openProposal: (SpaceProposal) -> Unit, backLabel: String,
    websites: () -> Unit, contracts: () -> Unit) {
    val hub = model.peerDevices
    val incoming = model.pendingPeerApprovals
    val proposals = model.proposalWork(clock).groupBy(SpaceProposalWork::stage)
    var dismissing by remember { mutableStateOf<PeerInboxItem?>(null) }
    Page(modifier) {
        PageHeading(stringResource(R.string.approval_inbox), backLabel = backLabel, enabled = !model.busy, back = back)
        val websiteCount = model.pendingWebsiteApprovals()
        val contractCount = model.pendingContractApprovals()
        val format = NumberFormat.getIntegerInstance(walletLocale())
        if (incoming.isEmpty() && proposals.isEmpty() && websiteCount + contractCount == 0)
            Text(stringResource(R.string.no_pending_approvals), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (websiteCount > 0) PreferenceRow(stringResource(R.string.approval_website_requests), format.format(websiteCount),
            enabled = !model.busy, icon = R.drawable.stemkey_ic_browser, action = websites)
        if (contractCount > 0) PreferenceRow(stringResource(R.string.contract_requests), format.format(contractCount),
            enabled = !model.busy, icon = R.drawable.stemkey_ic_file_code, action = contracts)
        if (incoming.isNotEmpty()) Text(stringResource(R.string.from_paired_devices), style = MaterialTheme.typography.titleLarge)
        incoming.forEach { item ->
            PeerRequestRow(item, model.peerInboxPreviews[item], !model.busy,
                review = { openRequest(item) }, dismiss = { dismissing = item })
        }
        for ((stage, rows) in proposals) {
            Text(stringResource(stage.label), style = MaterialTheme.typography.titleLarge)
            rows.forEach { work ->
                val proposal = work.proposal
                SpaceProposalRow(model, proposal, clock, showSpace = true, stage = stage, showStage = false,
                    returnedBy = hub?.returnedApprovals?.get(proposal.id)) { openProposal(proposal) }
            }
        }
        val deliver = hub?.pendingDeliveries ?: 0
        if (deliver > 0) {
            val number = NumberFormat.getIntegerInstance(walletLocale()).format(deliver)
            Text(pluralStringResource(R.plurals.peer_queued_requests, deliver, number), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Alert(model.error ?: hub?.connectionError ?: model.peerStoreError)
        if (hub?.connectionError != null || model.peerStoreError != null)
            Secondary(stringResource(R.string.paired_devices), !model.busy, R.drawable.stemkey_ic_devices, devices)
    }
    dismissing?.let { item ->
        DismissPeerRequestDialog(cancel = { dismissing = null }, confirm = {
            dismissing = null
            model.dismissPeerRequest(item)
        })
    }
}

@Composable
internal fun SpaceChoice(name: String, detail: String, modifier: Modifier = Modifier, enabled: Boolean = true,
    icon: Int? = null, showChevron: Boolean = false, action: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(modifier.fillMaxWidth().heightIn(min = ControlHeight).clickable(enabled = enabled, onClick = action)
            .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (icon != null) WalletGlyph(icon, 20.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(name, style = MaterialTheme.typography.titleMedium)
                Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            if (showChevron) WalletGlyph(R.drawable.stemkey_ic_caret_right, 16.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

private enum class SpaceKind { VAULT, COUNCIL, TIME_LOCK }

@Composable
internal fun CreateSpace(model: WalletModel, modifier: Modifier, governance: () -> Unit, back: () -> Unit) {
    var chain by rememberSaveable { mutableStateOf(RecipientChain.CKB) }
    val own = model.account?.optString(chain.profileKey).orEmpty()
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    var rule by rememberSaveable(chain) { mutableStateOf<SpaceKind?>(null) }
    var name by rememberSaveable { mutableStateOf("") }
    var members by rememberSaveable(chain) { mutableStateOf(arrayListOf(own)) }
    var threshold by rememberSaveable(chain) { mutableStateOf("2") }
    var date by rememberSaveable { mutableStateOf("") }
    val approvals = threshold.trim().toIntOrNull()
    val maxApprovals = if (chain == RecipientChain.STEM) model.stemVaultApprovalLimit else 16
    val timed = rule == SpaceKind.TIME_LOCK
    val unlock = if (timed) runCatching { Instant.parse(date.trim()).epochSecond }.getOrNull() else 0L
    val valid = name.isNotBlank() && members.all(String::isNotBlank) && approvals != null && approvals in 1..minOf(members.size, maxApprovals) &&
        unlock != null && (!timed || unlock > Instant.now().epochSecond)
    val submit: (@Composable () -> Unit)? = rule?.let {
        {
            Primary(if (model.busy) "Saving…" else "Create space", valid && !model.busy) {
                focus.clearFocus()
                model.createSpace(name, members, checkNotNull(approvals), checkNotNull(unlock), council = rule == SpaceKind.COUNCIL, chain = chain)
            }
        }
    }
    Page(modifier, footer = submit) {
        val switchNetwork = model.stemVaultAvailable || model.governanceAvailable
        PageHeading("Create space", if (switchNetwork && rule == null) null else chain.label, "Spaces", !model.busy, back)
        if (rule == null) {
            if (switchNetwork) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                RecipientChain.entries.forEach { item ->
                    WalletFilterChip(chain == item, { chain = item; model.dismissError() }, label = { Text(item.label) }, enabled = !model.busy)
                }
            }
            if (chain != RecipientChain.STEM || model.stemVaultAvailable) {
                SpaceChoice("Shared vault", "Let several signers control the same funds.", Modifier.testTag("space-type-vault")) {
                    rule = SpaceKind.VAULT
                    threshold = "2"
                }
                SpaceChoice("Council", "Review decisions and collect signed votes.", Modifier.testTag("space-type-council")) {
                    rule = SpaceKind.COUNCIL
                    threshold = "2"
                }
                SpaceChoice("Time lock", "Keep funds locked until a date you choose.", Modifier.testTag("space-type-timelock")) {
                    rule = SpaceKind.TIME_LOCK
                    threshold = "1"
                }
            }
            if (chain == RecipientChain.STEM && model.governanceAvailable)
                SpaceChoice("Weighted community", "Lock voting assets to decide how a shared treasury is used.",
                    Modifier.testTag("space-type-governance"), !model.busy, action = governance)
        } else {
            WalletTextButton(onClick = { rule = null; model.dismissError() }) { Text("Choose space type") }
            Field("Name", name, { name = it })
            SpaceSigners(members, !model.busy, chain) { members = ArrayList(it) }
            Field("Approvals required", threshold, { threshold = it }, type = KeyboardType.Number)
            if (approvals != null && approvals > maxApprovals) Alert("${chain.label} supports up to $maxApprovals vault approvals.")
            if (timed) {
                val current = ZonedDateTime.now().plusDays(1)
                Secondary("Choose date and time", !model.busy) {
                    DatePickerDialog(context, { _, year, month, day ->
                        TimePickerDialog(context, { _, hour, minute ->
                            date = LocalDate.of(year, month + 1, day).atTime(hour, minute)
                                .atZone(ZoneId.systemDefault()).toInstant().toString()
                        }, current.hour, current.minute, true).show()
                    }, current.year, current.monthValue - 1, current.dayOfMonth).show()
                }
                Field("Unlock time in UTC", date, { date = it }, identifier = true)
                if (unlock != null && date.isNotBlank()) Text(spaceDate(unlock), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Alert(model.error)
        }
    }
}

@Composable
private fun SpaceSigners(members: List<String>, enabled: Boolean, chain: RecipientChain = RecipientChain.CKB, change: (List<String>) -> Unit) {
    Text("Signer addresses", style = MaterialTheme.typography.titleLarge)
    members.forEachIndexed { index, address ->
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Field(stringResource(R.string.space_signer_chain_address, index + 1, chain.label), address, { value ->
                change(members.mapIndexed { position, member -> if (position == index) value else member })
            }, lines = 2, identifier = true)
            if (members.size > 1) WalletTextButton(onClick = { change(members.filterIndexed { position, _ -> position != index }) },
                enabled = enabled) { Text("Remove signer ${index + 1}") }
        }
    }
    if (members.size < 16) Secondary("Add signer", enabled, R.drawable.stemkey_ic_user_plus) { change(members + "") }
}

private data class PresentedSpaceBalance(val value: SpaceBalance? = null, val error: String? = null)

@Composable
private fun rememberSpaceBalance(model: WalletModel, space: SharedSpace, refresh: Int, active: Boolean = true): PresentedSpaceBalance {
    var result by remember(space.id) { mutableStateOf(PresentedSpaceBalance()) }
    LaunchedEffect(model, space.id, refresh, active) {
        if (active) {
            result = try {
                PresentedSpaceBalance(model.sharedSpaceBalance(space))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                PresentedSpaceBalance(error = failure.message ?: "Couldn't load the space balance")
            }
        }
    }
    return result
}

@Composable
internal fun SpaceDetail(model: WalletModel, clock: SpaceProposalClock, space: SharedSpace, modifier: Modifier, back: () -> Unit,
    fund: () -> Unit, fundAssets: () -> Unit, receive: () -> Unit, propose: () -> Unit, proposeRules: () -> Unit,
    intake: () -> Unit, open: (SpaceProposal) -> Unit) {
    var refresh by remember { mutableIntStateOf(0) }
    val balance = rememberSpaceBalance(model, space, refresh)
    val available = balance.value?.let { it.capacity != "0" || it.assets.isNotEmpty() } == true
    val work = model.proposalWork(clock).filter { it.proposal.space.id == space.id }
    val first = work.firstOrNull()
    Page(modifier, footer = {
        val label = stringResource(R.string.space_new_proposal)
        if (first?.needsAttention == true) Secondary(label, available && !model.busy, R.drawable.stemkey_ic_plus, propose)
        else Primary(label, available && !model.busy, R.drawable.stemkey_ic_plus, propose)
    }) {
        val rules = stringResource(R.string.shared_approval_rule, space.threshold.toString(), space.members.size.toString())
        val description = "${space.chain.label} · $rules"
        PageHeading(space.name, if (space.council) stringResource(R.string.council, description) else description,
            stringResource(R.string.back_spaces), !model.busy, back)
        first?.let { SpacePrimaryWork(model, it, showSpace = false) { open(it.proposal) } }
        model.councilSuccessor(space)?.let { successor ->
            Text("Previous council rules", style = MaterialTheme.typography.titleMedium)
            Secondary("Open updated council", !model.busy) { model.openCouncil(successor) }
        }
        ReviewRow(stringResource(R.string.space_capacity), balance.value?.let { "${capacity(it.capacity)} CKB" } ?: "—", emphasized = true)
        if (space.unlockAt != 0L) ReviewRow(stringResource(R.string.proposal_on_chain_unlock), spaceDate(space.unlockAt))
        Alert(balance.error ?: model.error)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WalletTextButton(fund, enabled = balance.value != null && !model.busy, icon = R.drawable.stemkey_ic_arrow_up_right) {
                Text(stringResource(R.string.space_fund_vault))
            }
            WalletTextButton(receive, enabled = balance.value != null && !model.busy, icon = R.drawable.stemkey_ic_arrow_down_left) {
                Text(stringResource(R.string.receive))
            }
            WalletTextButton({ refresh++ }, enabled = !model.busy, icon = R.drawable.stemkey_ic_arrows_clockwise) {
                Text(stringResource(R.string.refresh))
            }
        }
        if (model.hasTreasuryAssets(space.chain)) {
            val assets = balance.value?.assets
            Text(stringResource(R.string.space_treasury_assets), style = MaterialTheme.typography.titleLarge)
            if (assets?.isEmpty() == true) Text(stringResource(R.string.space_treasury_assets_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
            assets.orEmpty().forEach { asset ->
                val holding = asset.available ?: if (asset.kind == PaymentAssetKind.SPORE) "1 Spore" else "1 collectible"
                ReviewRow(asset.label, holding, modifier = Modifier.testTag("space-asset-${asset.id}"))
            }
            Secondary(stringResource(R.string.space_fund_with_assets), balance.value != null && !model.busy, fundAssets)
        }
        val tasks = work.filter { it != first }
        val taskIds = work.mapTo(mutableSetOf()) { it.proposal.id }
        val proposals = model.sharedProposals.filter { it.space.id == space.id && it.id !in taskIds }
        if (tasks.isNotEmpty() || proposals.isNotEmpty()) {
            Text(stringResource(R.string.proposals), style = MaterialTheme.typography.titleLarge)
            tasks.forEach { item ->
                SpaceProposalRow(model, item.proposal, clock, showSpace = false, stage = item.stage) { open(item.proposal) }
            }
            proposals.forEach { SpaceProposalRow(model, it, clock, showSpace = false) { open(it) } }
        }
        if (space.council) Secondary("Propose rule change", balance.value?.capacity?.let { it != "0" } == true && !model.busy, proposeRules)
        Secondary(stringResource(R.string.space_import_approvals), !model.busy, R.drawable.stemkey_ic_file_arrow_up, intake)
        CopySpaceInvitation(space.definition)
        JsonDocumentActions("Share space", "Copy space JSON", "stem-space-${space.id.takeLast(8)}.json", space.definition.toString())
        DetailsDisclosure("Space details") { SpacePolicyDetails(space) }
    }
}

@Composable
internal fun FundSpaceAssets(model: WalletModel, space: SharedSpace, modifier: Modifier, back: () -> Unit) {
    if (space.chain == RecipientChain.STEM) {
        FundStemSpaceAssets(model, space.name, space.address, modifier, back)
        return
    }
    var encoded by rememberSaveable { mutableStateOf(PaymentDraftRecipient.encode(listOf(PaymentDraftRecipient(address = space.address)))) }
    var fee by rememberSaveable(stateSaver = DecimalInput.Saver) { mutableStateOf(DecimalInput("0.001")) }
    var points by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var mode by rememberSaveable { mutableStateOf(CellSelectionMode.EXACT) }
    val recipients = remember(encoded) { PaymentDraftRecipient.read(encoded) }
    BatchSend(model, RecipientChain.CKB, recipients, { encoded = PaymentDraftRecipient.encode(it) },
        fee, { fee = it }, points, mode, { next, selected -> mode = next; points = ArrayList(selected) },
        modifier, back, vault = space)
}

@Composable
internal fun FundStemSpaceAssets(model: WalletModel, name: String, address: String, modifier: Modifier, back: () -> Unit) {
    val focus = LocalFocusManager.current
    var tokens by remember { mutableStateOf<List<CappedToken>>(emptyList()) }
    var collectibles by remember { mutableStateOf<List<NativeCollectible>>(emptyList()) }
    var mapped by remember { mutableStateOf<List<PaymentAssetOption>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    var kind by rememberSaveable { mutableStateOf<PaymentAssetKind?>(null) }
    var assetId by rememberSaveable { mutableStateOf<String?>(null) }
    var units by rememberSaveable { mutableStateOf("") }
    var fee by rememberSaveable { mutableStateOf("0.001") }
    LaunchedEffect(model.profile, model.account) {
        loaded = false
        failure = null
        try {
            tokens = if (model.profile?.has("capped_token") == true) model.cappedTokens().filter { it.balance != "0" } else emptyList()
            collectibles = if (model.profile?.has("collectible") == true) model.nativeCollectibles().filter { it.held } else emptyList()
            mapped = if (model.tokens.isNotEmpty() || model.spores.isNotEmpty()) model.paymentAssets(RecipientChain.STEM, includeNative = false) else emptyList()
            loaded = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = error.message
        }
    }
    val choices = tokens.map { PaymentAssetOption(PaymentAssetKind.CAPPED, it.id, it.symbol, decimalUnits(it.balance, it.decimals)) } +
        collectibles.map { PaymentAssetOption(PaymentAssetKind.COLLECTIBLE, it.id, it.name, null) } + mapped
    val selected = choices.firstOrNull { it.id == assetId && it.kind == kind }
    Page(modifier, footer = {
        Primary(stringResource(if (model.busy) R.string.preparing else R.string.space_review_transfer), loaded && selected != null && fee.isNotBlank() &&
            (!selected.kind.quantity || units.isNotBlank()) && !model.busy) {
            focus.clearFocus()
            when (selected?.kind) {
                PaymentAssetKind.CAPPED -> model.reviewCapped(CappedForm(CappedOperation.SEND, units, fee, selected.id, address))
                PaymentAssetKind.COLLECTIBLE -> model.reviewCollectible(CollectibleForm(CollectibleOperation.SEND,
                    collectibles.first { it.id == selected.id }, fee, address, false, null, null))
                PaymentAssetKind.TOKEN, PaymentAssetKind.SPORE -> model.reviewBatch(RecipientChain.STEM,
                    listOf(PaymentRecipient(address = address, assets = listOf(selected.draft().copy(amount = units)))), fee, null)
                null -> Unit
            }
        }
    }) {
        PageHeading(stringResource(R.string.space_fund_with_assets), name, stringResource(R.string.back_space), !model.busy, back)
        val assetLabel = selected?.let { stringResource(R.string.space_choose_asset_named, it.label) } ?: stringResource(R.string.space_choose_asset)
        Secondary(assetLabel, choices.isNotEmpty() && loaded && !model.busy) {
            focus.clearFocus()
            choosing = true
        }
        if (loaded && choices.isEmpty()) Text(stringResource(R.string.space_no_stem_assets),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (selected?.kind?.quantity == true) Field(stringResource(R.string.space_asset_amount, selected.label), units, { units = it }, type = KeyboardType.Decimal)
        ReviewRow(stringResource(R.string.proposal_vault_address), address, identifier = true)
        NetworkFee(fee, { fee = it }, !model.busy)
        Alert(failure ?: model.error)
    }
    if (choosing) SpaceAssetPicker(RecipientChain.STEM, choices, includeCapacity = false, pick = { option ->
        if (kind != option?.kind || assetId != option?.id) units = ""
        kind = option?.kind
        assetId = option?.id
        choosing = false
        model.dismissError()
    }) { choosing = false }
}

@Composable
private fun SpacePrimaryWork(model: WalletModel, work: SpaceProposalWork, showSpace: Boolean, open: () -> Unit) {
    val proposal = work.proposal
    val stage = work.stage
    val receipt = model.spaceReceipt(proposal)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            val color = if (work.needsAttention) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            WalletGlyph(stage.icon, 18.dp, color = color)
            Text(stringResource(stage.label), color = color, style = MaterialTheme.typography.labelLarge)
        }
        Text(proposal.title, style = MaterialTheme.typography.titleLarge)
        val scope = listOfNotNull(proposal.space.name.takeIf { showSpace }, proposal.space.chain.label).joinToString(" · ")
        Text(scope, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        val details = if (receipt != null) localizedPhase(receipt.phase) else listOfNotNull(
            stringResource(R.string.proposal_approval_progress, proposal.approvals, proposal.space.threshold),
            spaceWorkTiming(proposal, stage)).joinToString(" · ")
        Text(details, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        val label = stringResource(if (receipt != null) R.string.receipt_open else R.string.transfer_review_proposal)
        val action = Modifier.testTag("space-proposal-${proposal.id}")
        if (work.needsAttention) WalletPrimaryButton(label, open, action.fillMaxWidth(), enabled = !model.busy)
        else WalletTextButton(open, action, enabled = !model.busy) { Text(label) }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun spaceWorkTiming(proposal: SpaceProposal, stage: SpaceProposalStage?) = when (stage) {
    SpaceProposalStage.CHECK_TIME, SpaceProposalStage.WAITING_FOR_UNLOCK ->
        stringResource(R.string.space_unlock_at, spaceDate(proposal.space.unlockAt))
    SpaceProposalStage.READY, SpaceProposalStage.NEEDS_APPROVAL, SpaceProposalStage.WAITING_FOR_SIGNATURES ->
        stringResource(R.string.space_expires_at, spaceDate(proposal.deadline))
    else -> null
}

@Composable
private fun SpaceProposalRow(model: WalletModel, proposal: SpaceProposal, clock: SpaceProposalClock, showSpace: Boolean,
    stage: SpaceProposalStage? = null, showStage: Boolean = true, returnedBy: String? = null, action: () -> Unit) {
    val receipt = model.spaceReceipt(proposal)
    val result = model.councilResult(proposal)
    val workStage = stage ?: if (receipt != null || result != null) null
        else clock.stage(proposal, proposal.member(model.account?.optString(proposal.space.chain.profileKey)).canVote())
    val status = when {
        result != null -> stringResource(R.string.space_confirmed_on, proposal.space.chain.label)
        showStage && workStage == SpaceProposalStage.AWAITING_CONFIRMATION -> stringResource(workStage.label)
        receipt != null -> localizedPhase(receipt.phase)
        else -> stringResource(checkNotNull(workStage).label)
    }
    val kind = when (proposal.motion?.optString("kind")) {
        "resolution" -> stringResource(R.string.space_motion_resolution)
        "policy" -> stringResource(R.string.space_motion_policy)
        else -> null
    }
    val context = listOfNotNull(proposal.space.name.takeIf { showSpace }, proposal.space.chain.label,
        kind, status.takeIf { showStage || receipt != null }).joinToString(" · ")
    val timing = spaceWorkTiming(proposal, workStage)
    val progress = if (timing == null) null else listOf(
        stringResource(R.string.proposal_approval_progress, proposal.approvals, proposal.space.threshold), timing).joinToString(" · ")
    val detail = listOfNotNull(context, progress, returnedBy?.let { stringResource(R.string.space_approval_received, it) }).joinToString("\n")
    SpaceChoice(proposal.title, detail, Modifier.testTag("space-proposal-${proposal.id}"), !model.busy,
        workStage?.icon, action = action)
}

@Composable
internal fun DraftCouncilRules(model: WalletModel, space: SharedSpace, modifier: Modifier, back: () -> Unit) {
    val focus = LocalFocusManager.current
    var title by rememberSaveable { mutableStateOf("") }
    var details by rememberSaveable { mutableStateOf("") }
    var members by rememberSaveable { mutableStateOf(ArrayList(space.members)) }
    var threshold by rememberSaveable { mutableStateOf(space.threshold.toString()) }
    var fee by rememberSaveable { mutableStateOf("0.001") }
    var days by rememberSaveable { mutableStateOf("7") }
    val count = threshold.toIntOrNull()
    val limit = if (space.chain == RecipientChain.STEM) model.stemVaultApprovalLimit else 16
    val valid = title.isNotBlank() && details.isNotBlank() && members.all(String::isNotBlank) && count != null && count in 1..minOf(members.size, limit) &&
        (count != space.threshold || members.toSet() != space.members.toSet()) && fee.isNotBlank() && days.isNotBlank()
    Page(modifier, footer = {
        Primary(if (model.busy) "Preparing…" else "Review rule change", valid && !model.busy) {
            focus.clearFocus()
            model.proposeCouncilRules(space, title, details, members, checkNotNull(count), fee, days)
        }
    }) {
        PageHeading("Change council rules", space.name, "Space", !model.busy, back)
        Text("The current signers approve the move. Use the new address for future deposits after confirmation.",
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Field("Proposal title", title, { title = it })
        Field("Details", details, { details = it }, lines = 3)
        SpaceSigners(members, !model.busy, space.chain) { members = ArrayList(it) }
        Field("Approvals required", threshold, { threshold = it }, type = KeyboardType.Number)
        if (count != null && count > limit) Alert("${space.chain.label} supports up to $limit vault approvals.")
        NetworkFee(fee, { fee = it }, !model.busy)
        Field("Approval period in days", days, { days = it }, type = KeyboardType.Number)
        Alert(model.error)
    }
}

@Composable
internal fun DraftSpaceProposal(model: WalletModel, space: SharedSpace, modifier: Modifier, back: () -> Unit) {
    val focus = LocalFocusManager.current
    var title by rememberSaveable { mutableStateOf("") }
    var address by rememberSaveable { mutableStateOf("") }
    var amount by rememberSaveable { mutableStateOf("") }
    var fee by rememberSaveable { mutableStateOf("0.001") }
    var days by rememberSaveable { mutableStateOf("7") }
    var resolution by rememberSaveable { mutableStateOf(false) }
    var details by rememberSaveable { mutableStateOf("") }
    var assetKind by rememberSaveable { mutableStateOf<PaymentAssetKind?>(null) }
    var assetId by rememberSaveable { mutableStateOf<String?>(null) }
    var units by rememberSaveable { mutableStateOf("") }
    var choosingAsset by rememberSaveable { mutableStateOf(false) }
    var picker by remember { mutableStateOf(false) }
    var scanner by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val balance = rememberSpaceBalance(model, space, 0, !resolution && model.hasTreasuryAssets(space.chain))
    val choices = balance.value?.assets.orEmpty()
    val selected = choices.firstOrNull { it.kind == assetKind && it.id == assetId }
    val validAmount = if (assetKind == null) amount.isNotBlank() else selected != null && (!selected.kind.quantity || units.isNotBlank())
    val copyAddressFirst = stringResource(R.string.space_copy_address_first, space.chain.label)
    fun setAddress(value: String?) {
        try {
            address = model.normalizeRecipient(space.chain, value ?: error(copyAddressFirst))
            error = null
        } catch (failure: Exception) { error = failure.message }
    }
    Page(modifier, footer = {
        Primary(stringResource(if (model.busy) R.string.preparing else R.string.transfer_review_proposal),
            title.isNotBlank() && fee.isNotBlank() && days.isNotBlank() &&
                (if (resolution) details.isNotBlank() else address.isNotBlank() && validAmount) && !model.busy) {
            focus.clearFocus()
            val motion = if (space.council) JSONObject().put("kind", if (resolution) "resolution" else "payment").put("details", details) else null
            model.prepareSpaceProposal(space, title, if (resolution) "" else address.trim(), if (resolution) "" else amount, fee, days,
                selected?.draft()?.copy(amount = units)?.takeUnless { resolution }, motion)
        }
    }) {
        PageHeading(stringResource(R.string.space_new_proposal), space.name, stringResource(R.string.back_space), !model.busy, back)
        if (space.council) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            WalletFilterChip(!resolution, { resolution = false; model.dismissError() },
                label = { Text(stringResource(R.string.proposal_payment)) }, enabled = !model.busy)
            WalletFilterChip(resolution, { resolution = true; model.dismissError() },
                label = { Text(stringResource(R.string.proposal_resolution)) }, enabled = !model.busy)
        }
        Field(stringResource(R.string.space_proposal_title), title, { title = it })
        if (space.council) Field(stringResource(R.string.governance_proposal_details), details, { details = it }, lines = 3)
        if (resolution) {
            Text(stringResource(R.string.space_resolution_fee, space.chain.label),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Field(stringResource(if (space.chain == RecipientChain.CKB) R.string.ckb_recipient else R.string.stem_recipient),
                address, { address = it; error = null }, lines = 2, identifier = true)
            RecipientIdentityHint(model, space.chain, address)
            RecipientActions(!model.busy, ::setAddress, { focus.clearFocus(); scanner = true }, {
                focus.clearFocus()
                model.dismissError()
                picker = true
            })
            if (choices.isNotEmpty() || assetId != null) Secondary(stringResource(R.string.space_choose_asset_named, selected?.label ?: "CKB"), !model.busy) {
                focus.clearFocus()
                choosingAsset = true
            }
            if (selected?.kind?.quantity == true) {
                Field(stringResource(R.string.space_asset_amount, selected.label), units, { units = it }, type = KeyboardType.Decimal)
            }
            if (assetId != null && selected == null && balance.value != null) Alert(stringResource(R.string.space_asset_no_longer_held))
            Field(stringResource(if (assetKind == null) R.string.amount_in_ckb else R.string.carried_capacity_ckb),
                amount, { amount = it }, type = KeyboardType.Decimal)
            if (assetKind != null) Text(stringResource(R.string.space_asset_capacity_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        NetworkFee(fee, { fee = it }, !model.busy)
        Field(stringResource(R.string.space_approval_period), days, { days = it }, type = KeyboardType.Number)
        if (space.unlockAt != 0L) Text(stringResource(R.string.space_approval_starts_at_unlock), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Alert(error ?: model.error ?: balance.error.takeUnless { resolution })
    }
    if (choosingAsset) SpaceAssetPicker(space.chain, choices, pick = { option ->
        if (assetId != option?.id) { units = ""; amount = "" }
        assetKind = option?.kind
        assetId = option?.id
        choosingAsset = false
        model.dismissError()
    }) { choosingAsset = false }
    if (picker) RecipientPicker(model, space.chain, address, { address = it; error = null }) { picker = false }
    if (scanner) ScanQrSheet({ scanner = false }, { setAddress(it); scanner = false })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SpaceAssetPicker(chain: RecipientChain, assets: List<PaymentAssetOption>, includeCapacity: Boolean = true,
    pick: (PaymentAssetOption?) -> Unit, close: () -> Unit) {
    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(Modifier.padding(horizontal = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Heading(stringResource(R.string.space_choose_asset), chain.label)
                if (includeCapacity) SpaceChoice("CKB", stringResource(R.string.space_pay_with_capacity)) { pick(null) }
            }
            items(assets, key = { it.kind.name + it.id }) { asset ->
                SpaceChoice(asset.label, asset.available?.let { stringResource(R.string.space_asset_available, it, asset.label) }
                    ?: stringResource(R.string.space_asset_collectible),
                    Modifier.testTag("space-pick-${asset.id}")) { pick(asset) }
            }
        }
    }
}

internal fun JSONObject?.canVote() = this != null && !getBoolean("approved") && isNull("ballot")

@Composable
internal fun ReviewSpaceProposal(model: WalletModel, clock: SpaceProposalClock, proposal: SpaceProposal, modifier: Modifier, back: () -> Unit,
    intake: () -> Unit, sendDevice: () -> Unit) {
    val saved = model.sharedProposals.any { it.id == proposal.id }
    val member = proposal.member(model.account?.optString(proposal.space.chain.profileKey))
    val receipt = model.spaceReceipt(proposal)
    val result = model.councilResult(proposal)
    val successor = result?.successor?.let { id -> model.sharedSpaces.firstOrNull { it.id == id } }
    var deleting by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var ballot by remember { mutableStateOf<String?>(null) }
    val stage = clock.stage(proposal, member.canVote())
    Page(modifier, footer = {
        when {
            successor != null -> Primary("Open updated council", !model.busy) { model.openCouncil(successor) }
            result != null && receipt == null -> Unit
            receipt != null -> WalletReceiptLink(stringResource(R.string.receipt_open), enabled = !model.busy, primary = true) { model.showReceipt(receipt.id) }
            !saved -> Primary(stringResource(R.string.space_save_local_proposal), !model.busy, model::saveSpaceProposal)
            proposal.ready -> Primary(stringResource(if (model.busy) R.string.space_broadcasting else R.string.space_broadcast),
                stage == SpaceProposalStage.READY && !model.busy, model::submitSpaceProposal)
            member.canVote() -> Primary(stringResource(R.string.space_approve), !model.busy && stage != SpaceProposalStage.EXPIRED,
                R.drawable.stemkey_ic_check, model::approveSpaceProposal)
        }
    }) {
        PageHeading(proposal.title, proposal.space.name, stringResource(R.string.back), !model.busy, back)
        if (result != null) {
            val chain = if (proposal.space.chain == RecipientChain.STEM) "Stem" else "CKB"
            val threshold = proposal.space.threshold
            ReviewRow("On-chain decision", "$chain confirmed · Block ${result.height}",
                details = listOf("$threshold of $threshold approvals verified"))
            if (successor != null && receipt != null) WalletReceiptLink(stringResource(R.string.receipt_open), enabled = !model.busy) { model.showReceipt(receipt.id) }
        } else if (saved && proposal.space.council && (receipt == null || receipt.ckbConfirmed || receipt.certified != null)) {
            Secondary("Check on-chain result", !model.busy, model::verifyCouncilResult)
        }
        ProposalFacts(proposal, confirmed = result != null)
        if (saved && receipt == null && result == null) {
            if (stage == SpaceProposalStage.EXPIRED) Text(stringResource(stage.label), style = MaterialTheme.typography.titleMedium)
            if (stage == SpaceProposalStage.CHECK_TIME || stage == SpaceProposalStage.WAITING_FOR_UNLOCK) {
                val chain = proposal.space.chain
                val message = when {
                    clock.failures[chain] == true -> R.string.space_clock_unavailable
                    stage == SpaceProposalStage.CHECK_TIME -> R.string.space_clock_checking
                    else -> R.string.space_clock_waiting
                }
                Text(stringResource(message, chain.label), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Secondary(stringResource(R.string.space_clock_refresh), !model.busy, R.drawable.stemkey_ic_arrows_clockwise) {
                    clock.refresh(chain)
                }
            }
            if (member?.getBoolean("approved") == true) Text("This account approved the proposal.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (proposal.space.council && !proposal.expired && member.canVote()) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    WalletTextButton({ ballot = "against" }, enabled = !model.busy) { Text("Against") }
                    WalletTextButton({ ballot = "abstain" }, enabled = !model.busy) { Text("Abstain") }
                }
            }
            JsonDocumentActions(if (proposal.approvals > 0) "Share approvals" else "Share proposal", "Copy proposal JSON",
                "stem-proposal-${proposal.id.takeLast(8)}.json", proposal.packet)
            if (!proposal.expired && model.peerDevices?.peers?.isNotEmpty() == true) {
                Secondary(stringResource(R.string.peer_send_to_device), !model.busy, R.drawable.stemkey_ic_devices) { sending = true }
                model.peerQueueNotice?.let {
                    Text(stringResource(R.string.peer_queued_for, it), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (!proposal.expired) Secondary("Send proposal to another device", !model.busy, R.drawable.stemkey_ic_devices, sendDevice)
            Secondary(stringResource(R.string.space_import_approvals), !model.busy, R.drawable.stemkey_ic_file_arrow_up, intake)
        }
        if (saved) WalletTextButton(onClick = { deleting = true }, enabled = !model.busy) { Text("Forget saved proposal") }
        Alert(model.error)
    }
    if (sending) SendToPeer(model, dismiss = { sending = false }, send = model::sendPeerProposal)
    ballot?.let { choice ->
        val action = if (choice == "against") "Record against" else "Record abstention"
        AlertDialog(onDismissRequest = { ballot = null }, title = { Text(action) },
            text = { Text("Sign a ballot for this proposal. Only approvals count toward broadcast.") },
            confirmButton = { WalletTextButton(onClick = { ballot = null; model.recordCouncilBallot(choice) }) { Text(action) } },
            dismissButton = { WalletTextButton(onClick = { ballot = null }) { Text("Cancel") } })
    }
    if (deleting) AlertDialog(onDismissRequest = { deleting = false }, title = { Text("Forget this proposal?") },
        text = { Text("This removes the saved proposal from this wallet.") }, confirmButton = {
            WalletDestructiveButton(onClick = { deleting = false; model.forgetSpaceProposal(proposal.id); back() }) { Text("Forget proposal") }
        }, dismissButton = { WalletTextButton(onClick = { deleting = false }) { Text("Cancel") } })
}

@Composable
internal fun ProposalFacts(proposal: SpaceProposal, confirmed: Boolean = false) {
    val locale = walletLocale()
    fun ckb(units: String) = "${localizedDecimal(capacity(units), locale)} CKB"

    val summary = proposal.summary
    val asset = summary.optJSONObject("asset")
    val motion = proposal.motion
    val successor = motion?.optJSONObject("successor")?.let(SharedSpace::read)
    val treasury = motion?.optString("kind") in setOf("resolution", "policy")
    val members = summary.getJSONArray("members").objects()
    if (motion != null) {
        val kind = when (motion.getString("kind")) {
            "resolution" -> R.string.proposal_resolution
            "policy" -> R.string.proposal_rule_change
            else -> R.string.proposal_payment
        }
        ReviewRow(stringResource(R.string.proposal_type), stringResource(kind))
        if (successor != null) {
            val current = stringResource(R.string.proposal_threshold, proposal.space.threshold, proposal.space.members.size)
            val next = stringResource(R.string.proposal_threshold, successor.threshold, successor.members.size)
            ReviewRow(stringResource(R.string.proposal_approval_rule),
                stringResource(R.string.proposal_rule_transition, current, next), emphasized = true)
        }
        motion.optString("details").takeIf { it.isNotEmpty() }?.let { ReviewRow(stringResource(R.string.balance_details_short), it) }
    }
    if (asset != null) ReviewRow(stringResource(R.string.activity_search_asset), checkNotNull(paymentAssetLabel(asset, locale)), emphasized = true)
    if (treasury && motion != null) {
        ReviewRow(stringResource(if (successor == null) R.string.proposal_council_return else R.string.proposal_vault_transfer),
            ckb(motion.getString("plain_capacity")), emphasized = true)
        for (holding in motion.getJSONArray("assets").objects()) {
            ReviewRow(stringResource(R.string.proposal_asset_moved), checkNotNull(paymentAssetLabel(holding, locale)),
                details = listOf(holding.getString("id")))
        }
        if (motion.getString("carried_capacity") != "0") {
            ReviewRow(stringResource(R.string.proposal_asset_capacity), ckb(motion.getString("carried_capacity")))
        }
        if (successor != null) {
            ReviewRow(stringResource(R.string.proposal_new_vault_address), successor.address, identifier = true)
            DetailsDisclosure(stringResource(R.string.proposal_updated_signers)) { SpacePolicyDetails(successor) }
        }
    } else {
        ReviewRow(stringResource(if (asset == null) R.string.amount else R.string.carried_capacity), ckb(summary.getString("amount")),
            emphasized = asset == null)
        ReviewRow(stringResource(R.string.recipient), summary.getString("recipient"), identifier = true)
    }
    if (!confirmed) ReviewRow(stringResource(R.string.proposal_approvals),
        stringResource(R.string.proposal_approval_progress, proposal.approvals, proposal.space.threshold))
    if (proposal.space.council) {
        val against = members.count { it.optString("ballot") == "against" }
        val abstained = members.count { it.optString("ballot") == "abstain" }
        if (against + abstained > 0) ReviewRow(stringResource(R.string.proposal_other_ballots),
            stringResource(R.string.proposal_other_ballot_counts, against, abstained))
    }
    ReviewRow(stringResource(R.string.network_fee), ckb(summary.getString("fee")))
    if (asset != null && asset.getString("kind") in setOf("token", "capped")) {
        val token = TokenTransfer.read(asset)
        val change = localizedDecimal(decimalUnits(token.change, token.decimals), locale)
        ReviewRow(stringResource(R.string.proposal_token_change), "$change ${token.symbol}")
    }
    if (proposal.space.unlockAt != 0L) ReviewRow(stringResource(R.string.proposal_on_chain_unlock), spaceDate(proposal.space.unlockAt))
    ReviewRow(stringResource(R.string.proposal_approval_deadline), spaceDate(proposal.deadline))
    DetailsDisclosure(stringResource(R.string.transaction_details)) {
        if (!treasury) ReviewRow(stringResource(R.string.proposal_capacity_change), ckb(summary.getString("change")))
        if (asset != null && asset.getString("kind") in setOf("token", "capped")) {
            val kind = if (asset.getString("kind") == "capped") stringResource(R.string.proposal_stem_token) else "xUDT"
            ReviewRow(stringResource(R.string.review_named_type_hash, kind),
                asset.getString("id"), identifier = true)
            ReviewRow(stringResource(R.string.proposal_token_change_capacity), ckb(asset.getString("change_capacity")))
            if (asset.has("native_type_hash")) ReviewRow(stringResource(R.string.proposal_wrapped_xudt_type_hash),
                asset.getString("native_type_hash"), identifier = true)
        }
        if (asset?.optString("kind") == "collectible") ReviewRow(
            stringResource(R.string.review_named_type_hash, stringResource(R.string.proposal_collectible)), asset.getString("id"), identifier = true)
        if (asset?.optString("kind") == "spore") {
            ReviewRow(stringResource(R.string.proposal_spore_id), asset.getString("note_id"), identifier = true)
            ReviewRow(stringResource(R.string.review_named_type_hash, "Spore"), asset.getString("type_hash"), identifier = true)
            if (asset.has("native_type_hash")) ReviewRow(stringResource(R.string.review_named_type_hash, "Stem Spore"),
                asset.getString("native_type_hash"), identifier = true)
            ReviewRow(stringResource(R.string.proposal_content_hash), asset.getString("content_hash"), identifier = true)
        }
        ReviewRow(stringResource(R.string.transaction_id), proposal.txId, identifier = true)
        for (point in summary.getJSONArray("inputs").objects()) {
            ReviewRow(stringResource(R.string.input_outpoint), "${point.getString("tx_hash")}:${hexLong(point.getString("index"))}", identifier = true)
        }
    }
    DetailsDisclosure(stringResource(if (confirmed) R.string.proposal_packet_signers else R.string.proposal_signers)) {
        members.forEachIndexed { index, row ->
            val status = when {
                row.getBoolean("approved") -> R.string.proposal_approved
                row.optString("ballot") == "against" -> R.string.proposal_against
                row.optString("ballot") == "abstain" -> R.string.proposal_abstained
                else -> R.string.proposal_awaiting_approval
            }
            val signer = stringResource(R.string.proposal_signer, index + 1)
            ReviewRow(stringResource(R.string.proposal_signer_status, signer, stringResource(status)),
                row.getString("address"), identifier = true)
        }
    }
}

@Composable
private fun SpacePolicyDetails(space: SharedSpace, inlineGenesis: Boolean = true) {
    ReviewRow(stringResource(R.string.proposal_approvals_required),
        stringResource(R.string.proposal_threshold, space.threshold, space.members.size))
    if (space.unlockAt != 0L) ReviewRow(stringResource(R.string.proposal_on_chain_unlock), spaceDate(space.unlockAt))
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    ReviewRow(stringResource(R.string.proposal_vault_address), space.address, identifier = true)
    if (space.council) ReviewRow(stringResource(R.string.proposal_council_id), space.id, identifier = true)
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    space.members.forEachIndexed { index, address ->
        ReviewRow(stringResource(R.string.proposal_signer, index + 1), address, identifier = true)
    }
    if (inlineGenesis) ReviewRow(stringResource(R.string.proposal_genesis, space.chain.label), space.genesis, identifier = true)
}

@Composable
internal fun ImportSpaceDocument(model: WalletModel, modifier: Modifier, communityOnly: Boolean = false, back: () -> Unit) {
    val focus = LocalFocusManager.current
    var input by remember { mutableStateOf("") }
    var txId by rememberSaveable { mutableStateOf("") }
    var txChain by rememberSaveable { mutableStateOf(RecipientChain.CKB) }
    var txBlock by rememberSaveable { mutableStateOf("") }
    var findByTx by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val open = rememberWalletFile(if (communityOnly) 4096 else MAX_SPACE_FILE_BYTES, onLoad = {
        error = null
        if (communityOnly) input = it
        else model.previewSpaceImport(it)
    }, onError = { error = it })
    val pending = model.spaceImport
    val community = model.communityImport
    val title = when {
        community != null -> R.string.space_review_community
        pending?.spend != null -> R.string.space_vault_spend_review
        pending != null -> R.string.space_review_import
        communityOnly -> R.string.join_community
        else -> R.string.space_import_page
    }
    val value = if (findByTx) txId else input
    val subtitle = community?.community?.name ?: pending?.space?.name
    Page(modifier, footer = {
        when {
            community != null -> Primary(stringResource(R.string.join_community), !model.busy, model::acceptSpaceImport)
            pending != null -> Primary(stringResource(if (pending.proposal == null) R.string.space_save_policy else R.string.space_save_proposal),
                !model.busy, model::acceptSpaceImport)
            else -> Primary(stringResource(if (model.busy) R.string.space_checking else if (communityOnly) R.string.space_review_community
                else R.string.space_review_import), value.isNotBlank() && !model.busy) {
                focus.clearFocus()
                error = null
                if (findByTx) model.previewVaultSpend(txId, txChain, txBlock)
                else model.previewSpaceImport(value, communityOnly)
            }
        }
    }) {
        PageHeading(stringResource(title), subtitle, stringResource(if (communityOnly) R.string.back_spaces else R.string.back_link),
            !model.busy, back)
        Alert(error ?: model.error)
        when {
            community != null -> GovernanceInvitationFacts(community)
            pending?.proposal != null -> ProposalFacts(pending.proposal)
            pending != null -> {
                val spend = pending.spend
                if (spend != null && spend.spaces.size > 1) {
                    Text(stringResource(R.string.space_choose_disclosed_vault), style = MaterialTheme.typography.titleSmall)
                    for (space in spend.spaces) WalletFilterChip(selected = pending.space.id == space.id,
                        onClick = { model.selectImportedVault(space.id) }, label = { Text(space.name) }, enabled = !model.busy)
                }
                if (spend != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(Modifier.weight(1f)) { ReviewRow(stringResource(R.string.network), pending.space.chain.label) }
                        Box(Modifier.weight(1f)) {
                            ReviewRow(stringResource(if (spend.reference.chain == RecipientChain.STEM) R.string.space_certified_block
                                else R.string.space_vault_spend_block),
                                NumberFormat.getIntegerInstance(walletLocale()).format(spend.height))
                        }
                    }
                    ReviewRow(stringResource(R.string.space_vault_spend_transaction), spend.reference.txId, identifier = true)
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    SpacePolicyDetails(pending.space, inlineGenesis = false)
                    DetailsDisclosure(stringResource(R.string.review_network_details)) {
                        ReviewRow(stringResource(R.string.proposal_genesis, pending.space.chain.label), pending.space.genesis, identifier = true)
                    }
                    CopySpaceInvitation(spend.reference.encode())
                } else {
                    ReviewRow(stringResource(R.string.network), pending.space.chain.label)
                    SpacePolicyDetails(pending.space)
                }
            }
            else -> {
                if (findByTx) {
                    if (model.stemVaultAvailable) {
                        Text(stringResource(R.string.network), style = MaterialTheme.typography.titleSmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (chain in listOf(RecipientChain.CKB, RecipientChain.STEM)) {
                                WalletFilterChip(selected = txChain == chain, onClick = {
                                    if (txChain != chain) {
                                        txId = ""
                                        txBlock = ""
                                        txChain = chain
                                    }
                                    model.dismissError()
                                    error = null
                                }, label = { Text(chain.label) }, enabled = !model.busy)
                            }
                        }
                    }
                    val stem = txChain == RecipientChain.STEM
                    Field(stringResource(if (stem) R.string.space_stem_vault_transaction_id else R.string.space_vault_transaction_id), txId,
                        { txId = it.take(128); error = null }, identifier = true)
                    if (stem) Field(stringResource(R.string.space_stem_vault_block_optional), txBlock,
                        { txBlock = it.take(19); error = null }, type = KeyboardType.Number)
                    Text(stringResource(if (stem) R.string.space_stem_vault_transaction_hint else R.string.space_vault_transaction_hint),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall)
                } else {
                    Secondary(stringResource(if (communityOnly) R.string.space_choose_community else R.string.space_choose_file), !model.busy, R.drawable.stemkey_ic_file_arrow_up, open)
                    Field(stringResource(if (communityOnly) R.string.space_community_json else R.string.space_invite_json),
                        input, { input = it; error = null }, lines = if (communityOnly) 4 else 3, identifier = communityOnly)
                    Text(stringResource(R.string.space_paste_link), color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall)
                }
                if (!communityOnly) WalletTextButton(enabled = !model.busy, onClick = {
                    focus.clearFocus()
                    model.dismissError()
                    error = null
                    findByTx = !findByTx
                }) { Text(stringResource(if (findByTx) R.string.space_back_to_invitation else R.string.space_find_vault_transaction)) }
            }
        }
    }
}

@Composable
internal fun CopySpaceInvitation(document: JSONObject) {
    val content = document.toString()
    val link = remember(content) { runCatching { SpaceInvitationLink.encode(document) }.getOrNull() } ?: return
    val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
    val label = stringResource(R.string.space_link_copy)
    var copied by remember(content) { mutableStateOf(false) }
    WalletTextButton(icon = if (copied) R.drawable.stemkey_ic_check else R.drawable.stemkey_ic_copy, onClick = {
        clipboard.setPrimaryClip(ClipData.newPlainText(label, link))
        copied = true
    }) { Text(stringResource(if (copied) R.string.space_link_copied else R.string.space_link_copy)) }
}

@Composable
internal fun JsonDocumentActions(action: String, copyLabel: String, filename: String, content: String,
    primary: Boolean = false, enabled: Boolean = true) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    var written by remember { mutableStateOf(false) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val output = context.contentResolver.openOutputStream(uri, "wt") ?: error("Couldn't open this destination")
                    output.use { it.write(content.toByteArray(Charsets.UTF_8)) }
                }
                written = true
                error = null
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) { error = failure.message ?: "Couldn't save the file" }
        }
    }
    if (primary) Primary(action, enabled, R.drawable.stemkey_ic_download_simple) { save.launch(filename) }
    else Secondary(action, enabled, R.drawable.stemkey_ic_download_simple) { save.launch(filename) }
    if (content.length <= 32_768) WalletTextButton(icon = R.drawable.stemkey_ic_copy, enabled = enabled, onClick = {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(filename, content))
    }) { Text(copyLabel) }
    if (written) Text(stringResource(R.string.wallet_file_saved), color = MaterialTheme.colorScheme.onSurfaceVariant)
    Alert(error)
}
