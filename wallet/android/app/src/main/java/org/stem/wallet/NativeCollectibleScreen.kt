package org.stem.wallet

import androidx.annotation.StringRes
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.NumberFormat
import java.util.Base64

internal data class NativeCollectible(val id: String, val name: String, val description: String, val artworkLink: String,
    val relatedLink: String, val properties: String, val stateHash: String, val revision: String, val imageSize: Int,
    val editable: Boolean, val retired: Boolean, val held: Boolean, val controls: Boolean, val editor: String, val image: String?,
    val contentTypeHash: String?, val seed: AssetSeed?) {
    val canEdit get() = controls && editable && !retired
    val contentHistory: CollectibleContent? get() = contentTypeHash?.let { type ->
        parseActivityId(editor)?.let { lock -> CollectibleContent(type, lock) }
    }
    @get:StringRes val rule get() = when {
        retired -> R.string.collectible_retired
        editable -> R.string.collectible_editable
        else -> R.string.collectible_fixed
    }

    companion object {
        fun read(value: JSONObject) = with(value) {
            NativeCollectible(getString("id"), getString("name"), getString("description"), getString("artwork_link"), getString("related_link"),
                getJSONArray("properties").toString(), getString("state_hash"), getString("revision"), getInt("image_size"),
                getBoolean("editable"), getBoolean("retired"), optBoolean("held"), optBoolean("controls"), getString("editor"),
                optString("image").ifBlank { null }, parseActivityId(optString("content_type_hash")),
                AssetSeed.read(optJSONObject("issuance_seed")))
        }
    }
}

internal enum class CollectibleOperation(val wire: String, val action: Action, @get:StringRes val title: Int, @get:StringRes val review: Int) {
    CREATE("create", Action.STEM_COLLECTIBLE_CREATE, R.string.collectible_create, R.string.collectible_review_create),
    EDIT("edit", Action.STEM_COLLECTIBLE_EDIT, R.string.collectible_edit, R.string.collectible_review_edit),
    SEND("send", Action.STEM_COLLECTIBLE_SEND, R.string.collectible_send, R.string.collectible_review_send),
    BURN("burn", Action.STEM_COLLECTIBLE_BURN, R.string.collectible_burn, R.string.collectible_review_burn),
}

internal data class CollectibleForm(val operation: CollectibleOperation, val asset: NativeCollectible?, val fee: String,
    val recipient: String, val editable: Boolean, val definition: JSONObject?, val expectedState: String?)

private enum class Display(@get:StringRes val label: Int) {
    ALL(R.string.collectible_all), HELD(R.string.collectible_held), CREATED(R.string.collectible_created), PINNED(R.string.asset_library_pinned),
}

@Composable
internal fun NativeCollectibleScreen(model: WalletModel, modifier: Modifier, initialId: String?, flowRevision: Int,
    browse: AssetBrowseCache, inPane: Boolean, fullScreenTask: (Boolean) -> Unit, send: (String) -> Unit, back: () -> Unit) {
    val focus = LocalFocusManager.current
    var selectedId by key(flowRevision) { rememberSaveable(initialId) { mutableStateOf(initialId) } }
    var operation by key(flowRevision) { rememberSaveable { mutableStateOf<CollectibleOperation?>(null) } }
    val listScroll = rememberScrollState()
    var display by rememberSaveable { mutableStateOf(Display.ALL) }
    var query by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    var limit by rememberSaveable { mutableIntStateOf(12) }
    var activity by key(flowRevision) { rememberSaveable { mutableStateOf(false) } }
    var contentHistory by key(flowRevision) { rememberSaveable { mutableStateOf(false) } }
    val activityBrowser = model.assetActivityBrowser
    val activityScroll = key(activityBrowser) { rememberLazyListState() }
    var artwork by key(flowRevision) { rememberSaveable { mutableStateOf(false) } }
    var revision by remember { mutableIntStateOf(0) }
    val enabled = model.profile?.has("collectible") == true && model.account != null
    val cache = browse.collectibles
    val inventory = rememberAssetInventory(model, enabled && !browse.refreshing, revision, cache, model::nativeCollectibles)
    val chosen = inventory.rows.firstOrNull { it.id == selectedId }
    val content = chosen?.contentHistory
    val detailScroll = key(flowRevision, selectedId) { rememberScrollState() }
    val cover = chosen?.let { model.assetCover(ShowcaseKind.NATIVE_COLLECTIBLE, it.id) }
    val pins = model.pinnedAssets(ShowcaseKind.NATIVE_COLLECTIBLE)
    fun closeSearch() {
        focus.clearFocus()
        searching = false
        query = ""
        limit = 12
    }
    fun edit(next: CollectibleOperation?) {
        operation = next
        fullScreenTask(next != null)
    }
    fun leave() {
        model.dismissError()
        when {
            artwork -> artwork = false
            contentHistory -> {
                contentHistory = false
                fullScreenTask(false)
            }
            activity && activityBrowser.detail != null -> activityBrowser.detail = null
            activity -> {
                activity = false
                model.resetAssetActivity()
                fullScreenTask(false)
            }
            operation != null -> edit(null)
            initialId != null -> back()
            selectedId != null -> selectedId = null
            searching -> closeSearch()
            else -> back()
        }
    }
    BackHandler { if (!model.busy) leave() }
    if (artwork && chosen != null && (chosen.imageSize > 0 || cover != null)) {
        NativeArtworkDialog(chosen, cover) { artwork = false }
    }
    val currentOperation = operation
    val canManage = !model.busy && !cache.refreshingAfterWrite && !browse.refreshing
    val availability = chosen?.takeIf { it.held && currentOperation == null && !activity && !contentHistory }?.let {
        rememberAssetSendAvailability(model, RecipientChain.STEM, PaymentAsset(PaymentAssetKind.COLLECTIBLE, it.id), held = true,
            refreshRevision = browse.refreshRevision)
    }
    when {
        initialId != null && chosen == null -> AssetLookupPage(modifier,
            pending = enabled && !inventory.loaded && !inventory.failed, failed = inventory.failed, retry = { revision++ }, back = back)
        currentOperation == CollectibleOperation.CREATE || (currentOperation != null && chosen != null) -> key(flowRevision, currentOperation, selectedId) {
            CollectibleEditor(model, modifier, currentOperation, chosen, ::leave)
        }
        contentHistory && content != null -> CollectibleContentActivity(model, content, chosen.name, modifier,
            backLabel = stringResource(R.string.back_asset), back = ::leave)
        activity && chosen != null -> key(chosen.id) {
            val scope = ActivityAsset.nativeCollectible(chosen)
            val detail = activityBrowser.detail
            if (detail == null) WalletActivity(model, activityBrowser, modifier, activityScroll, scope, back = ::leave) {
                activityBrowser.detail = ActivitySelection(it, scope, activityBrowser.allAccounts)
            } else WalletIndexedActivityDetail(model, detail, modifier, back = ::leave)
        }
        chosen != null -> Page(modifier.testTag("wallet-native-collectible-detail"), compact = inPane,
            scrollState = detailScroll, footer = {
            val sendLabel = stringResource(R.string.collectible_send)
            val editLabel = stringResource(R.string.collectible_edit)
            val canSend = !model.busy && availability?.canSend == true
            val sendAsset = { send(chosen.id) }
            val editArtwork = { edit(CollectibleOperation.EDIT) }
            if (inPane && chosen.held && chosen.canEdit) {
                WalletActionPair(sendLabel, editLabel, withIcons = true, first = { width ->
                    WalletPrimaryButton(sendLabel, sendAsset, width, enabled = canSend, icon = R.drawable.stemkey_ic_arrow_up_right)
                }, second = { width ->
                    WalletTextButton(editArtwork, width, enabled = canManage, icon = R.drawable.stemkey_ic_pencil_simple) { Text(editLabel) }
                })
            } else if (inPane && !chosen.held && chosen.canEdit) {
                WalletTextButton(editArtwork, enabled = canManage, icon = R.drawable.stemkey_ic_pencil_simple) { Text(editLabel) }
            } else if (chosen.held || chosen.canEdit) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (chosen.held) Primary(sendLabel, canSend, R.drawable.stemkey_ic_arrow_up_right, sendAsset)
                if (chosen.canEdit) Secondary(editLabel, canManage, R.drawable.stemkey_ic_pencil_simple, editArtwork)
            }
        }) {
            AssetDetailHeading(chosen.name, stringResource(R.string.collectible_status, stringResource(chosen.rule)),
                stringResource(if (initialId == null) R.string.collectible_gallery_back else R.string.back_assets), inPane, ::leave,
                model, browse, AssetBrowseSelection(ShowcaseKind.NATIVE_COLLECTIBLE, chosen.id))
            if (cache.refreshingAfterWrite) AssetInventoryUpdateLine(inventory.failed, !model.busy) { revision++ }
            if (chosen.imageSize > 0 || cover != null) {
                val openLabel = stringResource(R.string.artwork_view)
                Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = { artwork = true }),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    NativeArtworkPreview(chosen, Modifier.fillMaxWidth().height(if (inPane) 140.dp else 210.dp),
                        decorative = true, cover = cover)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        WalletGlyph(R.drawable.stemkey_ic_image_square, 18.dp, color = MaterialTheme.colorScheme.primary)
                        Text(openLabel, Modifier.weight(1f), color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge)
                        if (cover != null) Text(stringResource(R.string.spore_local_cover), color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (chosen.description.isNotBlank()) Text(chosen.description, style = MaterialTheme.typography.bodyLarge)
            if (inPane) Text(stringResource(if (chosen.held) R.string.collectible_held_here else R.string.collectible_not_held_here),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            else ReviewRow(stringResource(R.string.collectible_held_here),
                stringResource(if (chosen.held) R.string.collectible_yes else R.string.collectible_no))
            if (availability != null) AssetSendAvailabilityLine(availability, enabled = !model.busy)
            Secondary(stringResource(R.string.collectible_activity), !model.busy, R.drawable.stemkey_ic_list_bullets) {
                model.resetAssetActivity()
                activity = true
                fullScreenTask(true)
            }
            if (content != null) WalletTextButton(onClick = {
                contentHistory = true
                fullScreenTask(true)
            }, enabled = !model.busy, icon = R.drawable.stemkey_ic_clock) {
                Text(stringResource(R.string.collectible_content_history))
            }
            DetailsDisclosure(stringResource(R.string.collectible_manage)) {
                WalletTextButton(onClick = { model.toggleAssetPin(ShowcaseKind.NATIVE_COLLECTIBLE, chosen.id) }, enabled = !model.busy,
                    icon = if (chosen.id in pins) R.drawable.stemkey_ic_push_pin_slash else R.drawable.stemkey_ic_push_pin) {
                    Text(stringResource(if (chosen.id in pins) R.string.collectible_unpin else R.string.collectible_pin))
                }
                if (chosen.held && chosen.controls) {
                    val canBurn = canManage && availability?.canSend == true
                    WalletTextButton(onClick = { edit(CollectibleOperation.BURN) }, enabled = canBurn) {
                        Text(stringResource(R.string.collectible_burn),
                            color = if (canBurn) MaterialTheme.colorScheme.error else LocalContentColor.current)
                    }
                }
            }
            val explorers = model.explorers()
            DetailsDisclosure(stringResource(R.string.collectible_metadata), shortAssetId(chosen.id)) {
                ReviewRow(stringResource(R.string.collectible_content_editing), stringResource(when {
                    chosen.retired || !chosen.editable -> R.string.collectible_read_only
                    chosen.controls -> R.string.collectible_this_account
                    else -> R.string.collectible_creator_controls
                }))
                ReviewRow(stringResource(R.string.collectible_revision), localizedDecimal(chosen.revision, walletLocale()))
                CollectibleMetadata(chosen, includeDescription = false, explorers = explorers, browseMetadata = true)
                ExplorerAction(explorers.asset(RecipientChain.STEM, chosen.id))
            }
            key(chosen.id) { AssetCoverControls(model, ShowcaseKind.NATIVE_COLLECTIBLE, chosen.id, cover) }
            Alert(if (inventory.failed) stringResource(R.string.collectible_load_error) else model.showcaseIssue ?: model.error)
        }
        else -> Page(modifier.testTag("wallet-native-collectibles"), scrollState = listScroll, footer = {
            Primary(stringResource(R.string.collectible_create), enabled && !model.busy, R.drawable.stemkey_ic_plus) {
                edit(CollectibleOperation.CREATE)
            }
        }) {
            PageHeading(stringResource(R.string.collectible_gallery_title), model.accounts.selected.displayName(),
                stringResource(R.string.back_assets), back = ::leave)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (option in Display.entries) WalletFilterChip(display == option, { display = option; limit = 12 },
                    { Text(stringResource(option.label)) })
                WalletTextButton(onClick = { if (searching) closeSearch() else searching = true },
                    icon = if (searching) R.drawable.stemkey_ic_x else R.drawable.stemkey_ic_magnifying_glass) {
                    Text(stringResource(if (searching) R.string.close_search else R.string.search))
                }
            }
            if (searching) Field(stringResource(R.string.collectible_search), query, { query = it.take(128); limit = 12 },
                autoCorrect = false, clearSearch = { query = ""; limit = 12 })
            val matches = inventory.rows.filter { asset ->
                when (display) { Display.ALL -> true; Display.HELD -> asset.held; Display.CREATED -> asset.controls; Display.PINNED -> asset.id in pins } &&
                    (asset.name.contains(query.trim(), true) || asset.id.contains(query.trim(), true))
            }.sortedByDescending { it.id in pins }
            ArtworkGallery(matches.take(limit)) { asset, tile, wide ->
                key(asset.id) {
                    NativeCollectibleTile(asset, tile, wide, "wallet-native-collectible-${asset.id}",
                        cover = model.assetCover(ShowcaseKind.NATIVE_COLLECTIBLE, asset.id)) {
                        focus.clearFocus()
                        selectedId = asset.id
                    }
                }
            }
            if (matches.size > limit) Secondary(stringResource(R.string.collectible_more)) { limit += 12 }
            if (matches.isEmpty() && !inventory.failed) Text(stringResource(when {
                !enabled -> R.string.collectible_no_network
                !inventory.loaded -> R.string.collectible_loading
                query.isNotBlank() -> R.string.collectible_no_match
                else -> R.string.collectible_none
            }), color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (inventory.failed) {
                Alert(stringResource(R.string.collectible_load_error))
                Secondary(stringResource(R.string.collectible_refresh), true, R.drawable.stemkey_ic_arrows_clockwise) { revision++ }
            }
        }
    }
}

@Composable
internal fun NativeCollectibleTile(asset: NativeCollectible, modifier: Modifier, wide: Boolean, tag: String,
    pinned: Boolean = false, selected: Boolean = false, compact: Boolean = false, cover: String? = null,
    identity: LibraryAssetIdentity? = null, open: () -> Unit) {
    val hasArtwork = asset.imageSize > 0 || cover != null
    val colors = MaterialTheme.colorScheme
    if (compact) {
        AssetArtworkRow(modifier, tag, asset.name, stringResource(asset.rule), pinned, selected, open, identity = identity) {
            if (hasArtwork) NativeArtworkPreview(asset, Modifier.fillMaxSize(), decorative = true, cover = cover, maximumSide = 128)
            else WalletGlyph(R.drawable.stemkey_ic_image_square, 20.dp, color = colors.onSurfaceVariant)
        }
        return
    }
    Column(modifier.testTag(tag).assetSelection(selected).walletDetailLink(tag, open),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (hasArtwork) NativeArtworkPreview(asset, Modifier.fillMaxWidth().height(if (wide) 202.dp else 138.dp),
            decorative = true, cover = cover)
        Row(Modifier.fillMaxWidth().then(if (hasArtwork) Modifier else Modifier.heightIn(min = 64.dp).padding(vertical = 4.dp)),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!hasArtwork) WalletGlyph(R.drawable.stemkey_ic_image_square, 20.dp, color = colors.onSurfaceVariant)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(asset.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(stringResource(asset.rule), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                identity?.let { PaymentAssetIdentity(it.hash, it.chain) }
                if (pinned) Text(stringResource(R.string.asset_library_pinned), style = MaterialTheme.typography.labelMedium,
                    color = colors.primary)
            }
            if (!hasArtwork) WalletGlyph(R.drawable.stemkey_ic_caret_right, 16.dp, color = colors.onSurfaceVariant)
        }
        if (!hasArtwork) HorizontalDivider(color = colors.outlineVariant)
    }
}

@Composable
internal fun NativeCollectiblePayment(model: WalletModel, modifier: Modifier, paymentScope: PaymentDraftScope, back: () -> Unit) {
    var retry by remember { mutableIntStateOf(0) }
    val enabled = model.profile?.has("collectible") == true && model.account != null
    val inventory = rememberAssetInventory(model, enabled, retry, load = model::nativeCollectibles)
    val asset = inventory.rows.firstOrNull { it.id == paymentScope.asset }
    if (asset == null) AssetLookupPage(modifier, pending = enabled && !inventory.loaded && !inventory.failed, failed = inventory.failed,
        retry = { retry++ }, back = back)
    else key(paymentScope) { CollectibleEditor(model, modifier, CollectibleOperation.SEND, asset, back, paymentScope) }
}

@Composable
internal fun CollectibleEditor(model: WalletModel, modifier: Modifier, operation: CollectibleOperation, asset: NativeCollectible?,
    back: () -> Unit, paymentScope: PaymentDraftScope? = null, header: (@Composable ColumnScope.() -> Unit)? = null) {
    val focus = LocalFocusManager.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val creating = operation == CollectibleOperation.CREATE
    val editing = creating || operation == CollectibleOperation.EDIT
    val sending = operation == CollectibleOperation.SEND
    val editAsset = asset?.takeIf { operation == CollectibleOperation.EDIT }
    val editScope = editAsset?.let(model::collectibleEditScope)
    val editDraft = editScope?.let(model::collectibleEdit)
    val initial = remember(asset?.id, asset?.stateHash) { CollectibleFields.initial(asset) }
    val localFields = if (editAsset == null) rememberSaveable(stateSaver = CollectibleFields.StateSaver) { mutableStateOf(initial) } else null
    val metadata = editDraft?.fields ?: localFields?.value ?: initial
    val openedState by rememberSaveable { mutableStateOf(asset?.stateHash) }
    val staleEdit = editDraft != null && editDraft.stateHash != editAsset.stateHash
    val expectedState = editDraft?.stateHash ?: if (editAsset != null) editAsset.stateHash else openedState
    var editable by rememberSaveable { mutableStateOf(asset?.editable ?: false) }
    var discardEdit by remember { mutableStateOf(false) }
    val draft = paymentScope?.let(model::paymentDraft)
    val blank = remember(paymentScope) { paymentScope?.emptyDraft() }
    val form = draft?.form ?: blank
    val recipient = form?.recipient.orEmpty()
    var scanner by rememberSaveable { mutableStateOf(false) }
    var recipients by rememberSaveable { mutableStateOf(false) }
    val fee = form?.fee ?: metadata.fee
    val feeValue = fee.capacity()
    var artworkLoading by remember { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<Int?>(null) }

    fun updateMetadata(change: CollectibleFields.() -> CollectibleFields) {
        if (editAsset != null && editScope != null) {
            val previous = model.collectibleEdit(editScope)
            if (previous != null && previous.stateHash != editAsset.stateHash) return
            val next = (previous?.fields ?: initial).change()
            model.saveCollectibleEdit(editScope, editAsset.stateHash, next.takeUnless { it == initial })
        } else if (localFields != null) localFields.value = localFields.value.change()
    }

    fun editPayment(change: PaymentDraft.() -> PaymentDraft) {
        if (paymentScope == null || blank == null) return
        val next = (model.paymentDraft(paymentScope)?.form ?: blank).change()
        model.savePaymentDraft(paymentScope, next.takeUnless { it == blank })
    }

    fun updateRecipient(value: String) {
        editPayment { copy(recipient = value) }
        error = null
        model.dismissError()
    }

    fun acceptRecipient(raw: String?): String? {
        if (raw.isNullOrBlank()) {
            error = R.string.collectible_copy_address_first
            return null
        }
        return try {
            model.normalizeRecipient(RecipientChain.STEM, raw.trim()).also(::updateRecipient)
        } catch (_: IllegalStateException) {
            error = R.string.collectible_invalid_recipient
            null
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            artworkLoading = true
            try {
                val encoded = withContext(Dispatchers.IO) { readLocalAssetCover(context.contentResolver, uri, 32 * 1024) }
                updateMetadata { copy(image = "0x" + Base64.getDecoder().decode(encoded).toHexString()) }
                error = null
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = R.string.artwork_open_error }
            finally { artworkLoading = false }
        }
    }
    val availability = if (sending && asset != null) {
        rememberAssetSendAvailability(model, RecipientChain.STEM, PaymentAsset(PaymentAssetKind.COLLECTIBLE, asset.id), held = asset.held)
    } else null
    val canEditMetadata = !model.busy && !staleEdit && (editAsset == null || editScope != null)
    val allowed = canEditMetadata && !artworkLoading && feeValue.canonical != null && (!editing || metadata.name.isNotBlank()) &&
        (!sending || recipient.isNotBlank() && asset?.held == true && availability?.blocked != true)
    Page(modifier.testTag("wallet-native-collectible-editor"), footer = {
        if (staleEdit) Secondary(stringResource(R.string.discard_payment_draft), !model.busy) { discardEdit = true }
        else Primary(stringResource(if (model.busy) R.string.preparing else operation.review), allowed) {
            focus.clearFocus()
            val destination = if (sending) acceptRecipient(recipient) ?: return@Primary else ""
            val definition = if (editing) metadata.definition() else null
            model.reviewCollectible(CollectibleForm(operation, asset, checkNotNull(feeValue.canonical), destination, editable, definition, expectedState),
                draft?.id, editDraft?.id)
        }
    }) {
        if (header != null) header()
        else PageHeading(stringResource(operation.title), asset?.name ?: "Stem", stringResource(when {
            sending -> R.string.back_link
            creating -> R.string.collectible_gallery_back
            else -> R.string.collectible_detail_back
        }), !model.busy, back)
        if (editing) {
            if (staleEdit) Alert(stringResource(R.string.collectible_edit_draft_stale))
            if (editScope != null && model.collectibleEditStorageIssue) Alert(stringResource(R.string.collectible_edit_draft_storage))
            Field(stringResource(R.string.collectible_name), metadata.name, { value -> updateMetadata { copy(name = value.take(96)) } }, enabled = canEditMetadata)
            val replacement = metadata.image
            if (replacement != null && replacement != "0x") ArtworkBytes(replacement, metadata.name, Modifier.fillMaxWidth().height(142.dp))
            else if (replacement == null && asset?.imageSize?.let { it > 0 } == true) NativeArtworkPreview(asset, Modifier.fillMaxWidth().height(142.dp))
            Secondary(stringResource(if (artworkLoading) R.string.artwork_preparing else R.string.artwork_choose),
                canEditMetadata && !artworkLoading, R.drawable.stemkey_ic_image_square) {
                picker.launch(arrayOf("image/png", "image/jpeg", "image/webp"))
            }
            if (replacement != "0x" && (replacement != null || asset?.imageSize?.let { it > 0 } == true)) {
                WalletTextButton(onClick = { updateMetadata { copy(image = "0x") } }, enabled = canEditMetadata && !artworkLoading) {
                    Text(stringResource(R.string.artwork_remove))
                }
            }
            Field(stringResource(R.string.collectible_description), metadata.description,
                { value -> updateMetadata { copy(description = value.take(2048)) } }, lines = 3, enabled = canEditMetadata)
            DetailsDisclosure(stringResource(R.string.collectible_properties)) {
                Field(stringResource(R.string.collectible_artwork_link), metadata.artworkLink,
                    { value -> updateMetadata { copy(artworkLink = value.take(512)) } }, type = KeyboardType.Uri, enabled = canEditMetadata)
                Field(stringResource(R.string.collectible_related_link), metadata.relatedLink,
                    { value -> updateMetadata { copy(relatedLink = value.take(512)) } }, type = KeyboardType.Uri, enabled = canEditMetadata)
                val rows = JSONArray(metadata.properties).objects()
                for ((index, property) in rows.withIndex()) {
                    Field(stringResource(R.string.collectible_property_name, index + 1), property.getString("name"),
                        { property.put("name", it.take(64)); updateMetadata { copy(properties = rows.asJson().toString()) } }, enabled = canEditMetadata)
                    Field(stringResource(R.string.collectible_property_value, index + 1), property.getString("value"),
                        { property.put("value", it.take(128)); updateMetadata { copy(properties = rows.asJson().toString()) } }, enabled = canEditMetadata)
                    WalletTextButton(enabled = canEditMetadata, onClick = {
                        updateMetadata { copy(properties = rows.filterIndexed { i, _ -> i != index }.asJson().toString()) }
                    }) {
                        Text(stringResource(R.string.collectible_remove_property, index + 1))
                    }
                }
                WalletTextButton(enabled = canEditMetadata && rows.size < 16, onClick = {
                    updateMetadata { copy(properties = (rows + JSONObject().put("name", "").put("value", "")).asJson().toString()) }
                }) {
                    Text(stringResource(R.string.collectible_add_property))
                }
            }
            if (creating) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("wallet-collectible-editable")
                .toggleable(editable, enabled = !model.busy, role = Role.Checkbox, onValueChange = { editable = it }),
                verticalAlignment = Alignment.CenterVertically) {
                Checkbox(editable, null, modifier = Modifier.padding(end = 8.dp), enabled = !model.busy)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.collectible_allow_creator_edits), style = MaterialTheme.typography.titleSmall)
                    CollectibleCreationRule(editable)
                }
            }
        } else if (sending) {
            if (asset != null && asset.imageSize > 0) NativeArtworkPreview(asset, Modifier.fillMaxWidth().height(128.dp))
            if (asset != null) PaymentAssetIdentity(asset.id)
            if (asset?.held == false) Alert(stringResource(R.string.asset_send_unavailable))
            else if (availability != null) AssetSendAvailabilityLine(availability, enabled = !model.busy)
            Field(stringResource(R.string.stem_recipient), recipient, { updateRecipient(it.take(160)) }, lines = 2, identifier = true)
            RecipientIdentityHint(model, RecipientChain.STEM, recipient, manageContact = true)
            RecipientActions(!model.busy, paste = { acceptRecipient(it) }, scan = { focus.clearFocus(); scanner = true },
                saved = { focus.clearFocus(); recipients = true })
            Text(stringResource(R.string.collectible_creator_keeps_editing), color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else Text(stringResource(R.string.collectible_burn_notice), color = MaterialTheme.colorScheme.onSurfaceVariant)
        NetworkFee(fee, feeValue, { value ->
            if (paymentScope == null) updateMetadata { copy(fee = value) } else editPayment { copy(fee = value) }
        }, canEditMetadata)
        if (paymentScope != null) PaymentDraftActions(draft != null, model.paymentDraftStorageIssue, !model.busy) {
            focus.clearFocus()
            error = null
            model.dismissError()
            model.savePaymentDraft(paymentScope, null)
        }
        if (editDraft != null && !staleEdit) WalletTextButton(onClick = { discardEdit = true }, enabled = !model.busy) {
            Text(stringResource(R.string.discard_payment_draft))
        }
        Alert(error?.let { stringResource(it) } ?: model.error)
    }
    if (editScope != null && editDraft != null && discardEdit) AlertDialog(onDismissRequest = { discardEdit = false },
        title = { Text(stringResource(R.string.discard_payment_draft)) }, text = { Text(stringResource(R.string.collectible_edit_draft_discard)) },
        confirmButton = {
            WalletTextButton(onClick = {
                if (model.saveCollectibleEdit(editScope, editDraft.stateHash, null)) {
                    discardEdit = false
                    error = null
                    model.dismissError()
                }
            }) { Text(stringResource(R.string.discard_payment_draft_confirm)) }
        }, dismissButton = { WalletTextButton(onClick = { discardEdit = false }) { Text(stringResource(R.string.cancel)) } })
    if (sending && recipients) RecipientPicker(model, RecipientChain.STEM, recipient, { acceptRecipient(it) }) { recipients = false }
    if (sending && scanner) ScanQrSheet({ scanner = false }, { scanner = false; acceptRecipient(it) }, QrScanTarget.ADDRESS)
}

@Composable
internal fun CollectibleMetadata(asset: NativeCollectible, includeDescription: Boolean = true, explorers: WalletExplorers? = null,
    browseMetadata: Boolean = false) {
    ReviewRow(stringResource(R.string.collectible_type_hash), asset.id, identifier = true)
    asset.contentTypeHash?.let { ReviewRow(stringResource(R.string.asset_content_type), it, identifier = true) }
    AssetSeedRow(asset.seed, explorers)
    ReviewRow(stringResource(R.string.collectible_creator_hash), asset.editor, identifier = true)
    ReviewRow(stringResource(R.string.asset_revision_hash), asset.stateHash, identifier = true)
    if (includeDescription && asset.description.isNotBlank()) ReviewRow(stringResource(R.string.collectible_description), asset.description)
    AssetMetadataLink(stringResource(R.string.collectible_artwork_link), asset.artworkLink,
        stringResource(R.string.asset_open_artwork).takeIf { browseMetadata })
    AssetMetadataLink(stringResource(R.string.collectible_related_link), asset.relatedLink,
        stringResource(R.string.asset_open_related).takeIf { browseMetadata })
    for (entry in JSONArray(asset.properties).objects()) ReviewRow(entry.getString("name"), entry.getString("value"))
}

@Composable
internal fun CollectibleRuleRevision(asset: NativeCollectible) {
    ReviewRow(stringResource(R.string.collectible_content_rules), stringResource(R.string.collectible_rule_revision,
        stringResource(asset.rule), localizedDecimal(asset.revision, walletLocale())))
}

@Composable
internal fun CollectibleCreationRule(editable: Boolean) {
    Text(stringResource(if (editable) R.string.collectible_creation_editable else R.string.collectible_creation_fixed),
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
}

private data class CollectibleFieldChange(val label: String, val before: String?, val after: String?)

@Composable
internal fun CollectibleRevisionChanges(summary: JSONObject, current: NativeCollectible, previousArtwork: String? = null,
    artwork: String? = null, showHeading: Boolean = true) {
    val before = remember(summary) { summary.optJSONObject("previous")?.let(NativeCollectible::read) } ?: return
    val previousProperties = remember(before.properties) { collectibleProperties(before.properties) }
    val currentProperties = remember(current.properties) { collectibleProperties(current.properties) }
    val name = stringResource(R.string.collectible_name)
    val description = stringResource(R.string.collectible_description)
    val artworkLink = stringResource(R.string.collectible_artwork_link)
    val relatedLink = stringResource(R.string.collectible_related_link)
    val propertyOrder = stringResource(R.string.collectible_property_order)
    val propertyNames = previousProperties.keys + currentProperties.keys
    val properties = propertyNames.map { key ->
        CollectibleFieldChange(stringResource(R.string.collectible_change_property, key), previousProperties[key], currentProperties[key])
    }
    val beforeOrder = previousProperties.keys.filter { it in currentProperties }
    val afterOrder = currentProperties.keys.filter { it in previousProperties }
    val fields = (listOf(
        CollectibleFieldChange(name, before.name, current.name),
        CollectibleFieldChange(description, before.description.takeIf(String::isNotEmpty), current.description.takeIf(String::isNotEmpty)),
        CollectibleFieldChange(artworkLink, before.artworkLink.takeIf(String::isNotEmpty), current.artworkLink.takeIf(String::isNotEmpty)),
        CollectibleFieldChange(relatedLink, before.relatedLink.takeIf(String::isNotEmpty), current.relatedLink.takeIf(String::isNotEmpty)),
    ) + properties + CollectibleFieldChange(propertyOrder, beforeOrder.joinToString("\n"), afterOrder.joinToString("\n")))
        .filter { it.before != it.after }
    val imageChanged = summary.optBoolean("image_changed")
    Column(Modifier.fillMaxWidth().testTag("wallet-collectible-changes"), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        if (showHeading) Text(stringResource(R.string.collectible_content_changes), Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium)
        for (field in fields) {
            CollectibleChangeRow(field.label, before = { CollectibleChangedText(field.before) },
                after = { CollectibleChangedText(field.after) })
        }
        if (imageChanged) {
            val label = stringResource(when {
                before.imageSize == 0 -> R.string.collectible_artwork_added
                current.imageSize == 0 -> R.string.collectible_artwork_removed
                else -> R.string.collectible_artwork_replaced
            })
            CollectibleChangeRow(label, before = { CollectibleChangedArtwork(before, previousArtwork) },
                after = { CollectibleChangedArtwork(current, artwork) })
        }
    }
}

private fun collectibleProperties(json: String): Map<String, String> =
    JSONArray(json).objects().associate { it.getString("name") to it.getString("value") }

@Composable
private fun CollectibleChangeRow(label: String, before: @Composable () -> Unit, after: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        val old: @Composable (Modifier) -> Unit = { modifier ->
            CollectibleChangeValue(R.string.collectible_before, modifier, before)
        }
        val new: @Composable (Modifier) -> Unit = { modifier ->
            CollectibleChangeValue(R.string.collectible_after, modifier, after)
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth >= 320.dp && LocalDensity.current.fontScale <= 1.3f) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    old(Modifier.weight(1f))
                    new(Modifier.weight(1f))
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    old(Modifier.fillMaxWidth())
                    new(Modifier.fillMaxWidth())
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun CollectibleChangeValue(@StringRes label: Int, modifier: Modifier, value: @Composable () -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(stringResource(label), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
        value()
    }
}

@Composable
private fun CollectibleChangedText(value: String?) {
    val text = when {
        value == null -> stringResource(R.string.collectible_value_unset)
        value.isEmpty() -> stringResource(R.string.collectible_value_empty)
        else -> value
    }
    SelectionContainer { Text(text, style = MaterialTheme.typography.bodyMedium) }
}

@Composable
private fun CollectibleChangedArtwork(asset: NativeCollectible, bytes: String?) {
    if (asset.imageSize == 0) {
        CollectibleChangedText(null)
    } else {
        if (!bytes.isNullOrEmpty()) ArtworkBytes(bytes, asset.name, Modifier.fillMaxWidth().height(88.dp))
        val size = NumberFormat.getIntegerInstance(walletLocale()).format(asset.imageSize)
        Text(stringResource(R.string.collectible_artwork_bytes, size), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun ArtworkBytes(hex: String, name: String, modifier: Modifier) {
    PicturePreview(rememberArtworkBytes(hex, 680), name, modifier)
}

@Composable
private fun NativeArtworkPreview(asset: NativeCollectible, modifier: Modifier, decorative: Boolean = false, cover: String? = null,
    maximumSide: Int = 480) {
    val image = rememberArtworkBytes(asset.image, maximumSide, cover)
    PicturePreview(image, asset.name, modifier, decorative)
}

private data class ArtworkLoad(val picture: ArtworkContent.Picture?)

@Composable
private fun PicturePreview(image: ArtworkLoad?, name: String, modifier: Modifier, decorative: Boolean = false) {
    val picture = image?.picture
    val preview = if (picture != null) modifier.testTag("wallet-native-collectible-artwork") else modifier
    Box(preview.clip(MaterialTheme.shapes.large).background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
        if (picture != null) Image(picture.bitmap, if (decorative) null else stringResource(R.string.artwork_for, name),
            Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        else Text(stringResource(if (image == null) R.string.artwork_loading else R.string.artwork_unavailable),
            Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun rememberArtworkBytes(hex: String?, size: Int, cover: String? = null): ArtworkLoad? {
    val result by produceState<ArtworkLoad?>(null, hex, size, cover) {
        value = null
        value = withContext(Dispatchers.Default) {
            val picture = runCatching {
                if (cover != null) decodeLocalAssetCover(cover, size)
                else hex?.let { readSporeArtwork(JSONObject().put("mime", "image/webp").put("content", it), size) as? ArtworkContent.Picture }
            }.getOrNull()
            ArtworkLoad(picture)
        }
    }
    return result
}

@Composable
private fun NativeArtworkDialog(asset: NativeCollectible, cover: String?, close: () -> Unit) {
    var local by rememberSaveable(asset.id, cover) { mutableStateOf(cover != null) }
    val result = rememberArtworkBytes(asset.image, 1200, cover.takeIf { local })
    val art = result?.picture
    ArtworkDialog(close) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(asset.name, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                WalletTextButton(onClick = close, icon = R.drawable.stemkey_ic_x) { Text(stringResource(R.string.artwork_close)) }
            }
            if (cover != null) ArtworkSourcePicker(local, { local = it })
            else Text(stringResource(R.string.spore_on_chain_artwork), color = MaterialTheme.colorScheme.onSurfaceVariant)
            when {
                !local && asset.imageSize == 0 -> Text(stringResource(R.string.collectible_no_embedded_artwork),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                art != null -> ZoomableArtwork(art.bitmap, asset.name, Modifier.weight(1f))
                else -> Text(stringResource(if (result == null) R.string.artwork_loading else R.string.artwork_unavailable),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
