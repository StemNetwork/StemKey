package org.stem.wallet

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import org.json.JSONArray
import org.json.JSONObject
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.fragment.app.FragmentActivity
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.ui.res.stringResource
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.text.NumberFormat
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    private val model: WalletModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val transparent = Color.Transparent.toArgb()
        val systemBars = if (model.appearance.isDark(resources.configuration)) SystemBarStyle.dark(transparent)
            else SystemBarStyle.light(transparent, transparent)
        enableEdgeToEdge(statusBarStyle = systemBars, navigationBarStyle = systemBars)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (savedInstanceState == null) readWalletIntent(intent)
        else {
            if (model.pendingPaymentLink == null) model.queuePaymentLink(savedInstanceState.getString(PAYMENT_STATE))
            if (model.pendingAppLink == null) model.queueAppLink(savedInstanceState.getString(APP_STATE))
            if (model.pendingMessageLink == null) model.queueMessageLink(savedInstanceState.getString(MESSAGE_STATE))
            if (model.pendingContractLink == null) model.queueContractLink(savedInstanceState.getString(CONTRACT_STATE))
            if (model.pendingSpaceLink == null) model.queueSpaceLink(savedInstanceState.getString(SPACE_STATE))
        }
        setContent {
            val dark = model.appearance.isDark()
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            StemTheme(dark) { Wallet(model) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        readWalletIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(PAYMENT_STATE, model.pendingPaymentLink)
        outState.putString(APP_STATE, model.pendingAppLink)
        outState.putString(MESSAGE_STATE, model.pendingMessageLink)
        outState.putString(CONTRACT_STATE, model.pendingContractLink)
        outState.putString(SPACE_STATE, model.pendingSpaceLink)
    }

    private fun readWalletIntent(intent: Intent) {
        if (intent.action != Intent.ACTION_VIEW) return
        val value = intent.dataString ?: return
        when {
            SpaceInvitationLink.looksLike(value) -> model.queueSpaceLink(value)
            ContractRequestLink.looksLike(value) -> model.queueContractLink(value)
            MessageRequestLink.looksLike(value) -> model.queueMessageLink(value)
            AppSite.looksLikeLink(value) -> model.queueAppLink(value)
            else -> model.queuePaymentLink(value)
        }
    }

    override fun onStart() {
        super.onStart()
        model.start()
    }

    override fun onStop() {
        model.background()
        super.onStop()
    }

    private companion object {
        const val PAYMENT_STATE = "pending-payment-request"
        const val APP_STATE = "pending-app-link"
        const val MESSAGE_STATE = "pending-message-link"
        const val CONTRACT_STATE = "pending-contract-link"
        const val SPACE_STATE = "pending-space-link"
    }
}

private val Tile = RoundedCornerShape(12.dp)
internal val ControlShape = RoundedCornerShape(10.dp)
internal val PageGutter = 20.dp
private val SectionGap = 10.dp
internal val CardPadding = 12.dp
internal val CardInsets = PaddingValues(horizontal = CardPadding, vertical = 8.dp)
internal val ControlHeight = 48.dp
private val AmountAutoSize = TextAutoSize.StepBased(minFontSize = 16.sp, maxFontSize = 34.sp, stepSize = 1.sp)
private val HomeBalanceAutoSize = TextAutoSize.StepBased(minFontSize = 16.sp, maxFontSize = 40.sp, stepSize = 1.sp)
private val CompactAmountAutoSize = TextAutoSize.StepBased(minFontSize = 16.sp, maxFontSize = 30.sp, stepSize = 1.sp)

private enum class View { ASSETS, BRIDGE, ACTIVITY, PENDING_ACTIVITY, SETTINGS, SEND, QUICK_SEND, PAYMENT_DRAFTS, RECEIVE, PROOF, INTERCELL, SPORES, STAKE, REWARDS, MARKETS, MARKET_ORDER,
    PASSWORD, BACKUPS, BACKUP_EXPORT, BACKUP_CHECK, ACTIVITY_DETAIL, WALLETS, ASSET_LIBRARY, TOKEN_DETAIL, TOKEN_RECEIVE, ASSET_ACTIVITY, FUNDING_CELLS,
    NETWORK_SETTINGS, EXPLORERS, MANAGE_ACCOUNTS,
    SPACES, SPACE_CREATE, SPACE_DETAIL, SPACE_RECEIVE, SPACE_PROPOSE, SPACE_COUNCIL_RULES, SPACE_REVIEW, SPACE_IMPORT, SPACE_FUND_ASSETS,
    GOVERNANCE_CREATE, GOVERNANCE_JOIN, GOVERNANCE_HOME, GOVERNANCE_FUND_ASSETS,
    APPS, APP_SITE, APP_CONNECTIONS, APP_INBOX, APP_REQUEST, APP_SAVED_RESULT, CONTRACT_REQUESTS, CONTRACT_DETAIL,
    APPROVAL_INBOX, PEER_DEVICES, PEER_REVIEW,
    SEND_WALLET_TRANSFER, SEND_PROPOSAL_TRANSFER, RECEIVE_PROPOSAL_TRANSFER, SEND_CONTRACT_TRANSFER, RECEIVE_CONTRACT_TRANSFER,
    BIOMETRIC, PASSKEY, BACKUP_PASSKEY_EXPORT, BACKUP_RESTORE, BACKUP_RESTORE_FILE, BACKUP_RESTORE_PHRASE,
    BACKUP_RESTORE_GOOGLE, BACKUP_RESTORE_DEVICE, RECOVERY_PHRASE,
    BACKUP_GOOGLE_EXPORT, BACKUP_GOOGLE_CHECK, MESSAGE_PROOFS, CAPPED_TOKENS, NATIVE_COLLECTIBLES, ASSET_CREATE, TOKEN_SWAP }

private fun View.entranceKey() = when (this) {
    View.RECEIVE, View.BRIDGE, View.FUNDING_CELLS, View.WALLETS, View.PEER_DEVICES, View.PAYMENT_DRAFTS,
    View.APPROVAL_INBOX, View.CONTRACT_REQUESTS -> this
    else -> null
}

private enum class NetworkStatus(val label: Int) {
    OFFLINE(R.string.not_connected),
    CONNECTING(R.string.connecting),
    CONNECTED(R.string.connected),
    NEEDS_ATTENTION(R.string.connection_attention),
}

@Stable
private class TransactionDraft {
    var payload by mutableStateOf("")
    var signature by mutableStateOf("")
    var proof by mutableStateOf("")
    var fundingRecipient by mutableStateOf<String?>(null)
}

@Composable
internal fun Wallet(model: WalletModel) {
    key(model.walletLibrary.active) { WalletSession(model) }
}

@Composable
private fun WalletSession(model: WalletModel) {
    val focus = LocalFocusManager.current
    var route by rememberSaveable { mutableStateOf(View.ASSETS) }
    LaunchedEffect(Unit) {
        if (route == View.ASSET_LIBRARY) route = View.ASSETS
    }
    var backupsFrom by rememberSaveable { mutableStateOf(View.SETTINGS) }
    var action by rememberSaveable { mutableStateOf(Action.CKB) }
    var bridgeAssetId by rememberSaveable { mutableStateOf<String?>(null) }
    val bridgeAsset = model.tokens.firstOrNull { it.id == bridgeAssetId }
    var tokenDetailId by rememberSaveable { mutableStateOf<String?>(null) }
    val detailToken = model.tokens.firstOrNull { it.id == tokenDetailId }
    var paymentAssetId by rememberSaveable { mutableStateOf<String?>(null) }
    var sendReturn by rememberSaveable { mutableStateOf<View?>(null) }
    var sporesBack by rememberSaveable { mutableStateOf(View.BRIDGE) }
    val paymentAsset = model.tokens.firstOrNull { it.id == paymentAssetId }
    var sporeId by rememberSaveable { mutableStateOf<String?>(null) }
    var validatorKey by rememberSaveable { mutableStateOf("") }
    var stakePosition by rememberSaveable { mutableStateOf("") }
    var marketId by rememberSaveable { mutableStateOf<String?>(null) }
    var orderId by rememberSaveable { mutableStateOf("") }
    var accountPicker by rememberSaveable { mutableStateOf(false) }
    var accountPickerFromActivity by rememberSaveable { mutableStateOf(false) }
    var accountPickerMode by rememberSaveable { mutableStateOf(AccountPickerMode.LIST) }
    fun openAccountPicker(fromActivity: Boolean = false, mode: AccountPickerMode = AccountPickerMode.LIST) {
        focus.clearFocus()
        model.dismissError()
        accountPickerFromActivity = fromActivity
        accountPickerMode = mode
        accountPicker = true
    }
    var walletLibraryFrom by rememberSaveable { mutableStateOf(View.SETTINGS) }
    var reviewingLink by rememberSaveable { mutableStateOf(false) }
    var networkSettingsReturn by rememberSaveable { mutableStateOf<View?>(null) }
    var requestNetworkLink by rememberSaveable { mutableStateOf<String?>(null) }
    var reviewingAppLink by remember { mutableStateOf(false) }
    var reviewingMessageLink by rememberSaveable { mutableStateOf<String?>(null) }
    val messageLink = reviewingMessageLink
    var appSite by remember { mutableStateOf<AppSite?>(null) }
    var appSiteFrom by rememberSaveable { mutableStateOf(View.APPS) }
    var appInboxFromSite by remember { mutableStateOf(false) }
    var appInboxFrom by rememberSaveable { mutableStateOf(View.APPS) }
    var contractInboxFrom by rememberSaveable { mutableStateOf(View.APPS) }
    var approvalInboxFrom by rememberSaveable { mutableStateOf(View.SETTINGS) }
    var appConnectionsFrom by rememberSaveable { mutableStateOf(View.APPS) }
    var appRequestId by rememberSaveable { mutableStateOf<String?>(null) }
    val websiteRecovery = model.signingRecovery.filterIsInstance<AppSigningRecovery.Website>().firstOrNull { it.id == appRequestId }
    val viewedAppRequest = model.appRequests.firstOrNull { it.id == appRequestId } ?: websiteRecovery?.request
    var appResultId by rememberSaveable { mutableStateOf<String?>(null) }
    val viewedAppResult = model.savedWebsiteResults.firstOrNull { it.id == appResultId }
    var contractId by rememberSaveable { mutableStateOf<String?>(null) }
    val contractRecovery = model.signingRecovery.filterIsInstance<AppSigningRecovery.External>().firstOrNull { it.id == contractId }
    val viewedContract = model.externalContracts.firstOrNull { it.id == contractId } ?: contractRecovery?.request
    val market = model.markets.firstOrNull { it.id == marketId } ?: model.markets.firstOrNull()
    val profileKey = model.profile?.let {
        val ckb = it.optJSONObject("ckb")?.optString("genesis")
        val stem = it.optJSONObject("stem")?.optString("genesis")
        "$ckb/$stem/${model.accounts.selectedIndex}"
    }
    val marketState = rememberSaveableStateHolder()
    var marketRetryReceipt by rememberSaveable(profileKey) { mutableStateOf<String?>(null) }
    var marketRetryOrigin by rememberSaveable(profileKey) { mutableStateOf<View?>(null) }
    val settingsState = rememberSaveableStateHolder()
    val sendState = key(profileKey) { rememberSaveableStateHolder() }
    val assetState = key(profileKey) { rememberSaveableStateHolder() }
    val assetCache = remember(profileKey, model.profile, model.unlocked) { AssetBrowseCache() }
    val assetCreationDrafts = key(profileKey, model.unlocked) { rememberSaveableStateHolder() }
    var assetCreationKind by rememberSaveable(profileKey) { mutableStateOf(AssetCreationKind.TOKEN) }
    var assetCreationFrom by rememberSaveable(profileKey) { mutableStateOf(View.ASSETS) }
    var assetCreationScope by rememberSaveable { mutableStateOf<String?>(null) }
    var createdAssetKind by rememberSaveable(profileKey) { mutableStateOf<AssetCreationKind?>(null) }
    var assetDetailScope by rememberSaveable { mutableStateOf<String?>(null) }
    var assetTaskOpen by rememberSaveable(profileKey) { mutableStateOf(false) }
    var initialCappedId by rememberSaveable(profileKey) { mutableStateOf<String?>(null) }
    var initialCollectibleId by rememberSaveable(profileKey) { mutableStateOf<String?>(null) }
    val cappedState = if (initialCappedId == null) "capped-gallery" else "capped-detail"
    val collectibleState = if (initialCollectibleId == null) "collectible-gallery" else "collectible-detail"
    var cappedFlowRevision by rememberSaveable(profileKey) { mutableIntStateOf(0) }
    var collectibleFlowRevision by rememberSaveable(profileKey) { mutableIntStateOf(0) }
    var assetOperationReceipt by rememberSaveable(profileKey) { mutableStateOf<String?>(null) }
    var postedSwap by rememberSaveable(profileKey) { mutableStateOf<String?>(null) }
    var recentCreationReceipt by rememberSaveable(profileKey) { mutableStateOf<String?>(null) }
    fun openAssetCreation(kind: AssetCreationKind) {
        assetCreationScope = profileKey ?: return
        assetCreationFrom = route
        assetCreationKind = kind
        model.dismissError()
        route = View.ASSET_CREATE
    }
    fun closeAssetCreation(destination: View = assetCreationFrom) {
        model.dismissError()
        route = destination.takeIf { assetCreationScope == profileKey } ?: View.ASSETS
        assetCreationScope = null
    }
    val spaceState = key(profileKey) { rememberSaveableStateHolder() }
    var spaceId by rememberSaveable(profileKey) { mutableStateOf<String?>(null) }
    var governanceId by rememberSaveable(profileKey) { mutableStateOf<String?>(null) }
    var governanceTreasury by rememberSaveable(profileKey) { mutableStateOf("") }
    var spaceReviewFrom by rememberSaveable { mutableStateOf(View.SPACES) }
    var spaceImportFrom by rememberSaveable { mutableStateOf(View.SPACES) }
    var peerDevicesFrom by rememberSaveable { mutableStateOf(View.SETTINGS) }
    var peerReviewFrom by rememberSaveable { mutableStateOf(View.PEER_DEVICES) }
    var selectedPeerItem by remember { mutableStateOf<PeerInboxItem?>(null) }
    val peerItem = selectedPeerItem ?: model.peerContractReview?.item ?: model.peerReview?.item
    val proposalClock = rememberSpaceProposalClock(model,
        route == View.SPACES || route == View.APPROVAL_INBOX || route == View.SPACE_REVIEW || route == View.SPACE_DETAIL || route == View.SETTINGS)
    val sharedSpace = model.sharedSpaces.firstOrNull { it.id == spaceId }
    val community = model.governanceCommunities.firstOrNull { it.id == governanceId }
    var fundingChain by rememberSaveable(profileKey) { mutableStateOf(RecipientChain.STEM) }
    var draft by remember(profileKey) { mutableStateOf(TransactionDraft()) }
    var draftVersion by rememberSaveable { mutableIntStateOf(0) }
    var sendDraftScope by rememberSaveable { mutableStateOf<PaymentDraftScope?>(null) }
    var sendSourceReceipt by rememberSaveable { mutableStateOf<String?>(null) }
    var sendSourceView by rememberSaveable { mutableStateOf<View?>(null) }
    val spore = model.spores.firstOrNull { it.id == sporeId } ?: model.spores.firstOrNull()
    val backFromSend = when {
        action.spore -> View.SPORES
        action.staking -> View.STAKE
        action.intercell -> View.INTERCELL
        action.bridge -> View.BRIDGE
        else -> View.ASSETS
    }
    var receiveCkb by rememberSaveable(profileKey) { mutableStateOf(true) }
    var chooseReceiveNetwork by rememberSaveable(profileKey) { mutableStateOf(false) }
    var chooseAdvancedNetwork by rememberSaveable { mutableStateOf(false) }
    var receiveCkbTokenId by rememberSaveable(profileKey) { mutableStateOf<String?>(null) }
    val activityScroll = key(model.accounts.selectedIndex, profileKey) { rememberLazyListState() }
    val activityBrowser = model.activityBrowser
    var assetActivityFrom by rememberSaveable { mutableStateOf(View.TOKEN_DETAIL) }
    var assetActivityId by rememberSaveable { mutableStateOf<String?>(null) }
    var assetActivityScript by rememberSaveable(profileKey) { mutableStateOf<String?>(null) }
    val activityAsset = when (assetActivityFrom) {
        View.ASSETS -> model.ckbPaymentTokens.firstOrNull { it.id == assetActivityId }?.let(ActivityAsset::ckbToken)
            ?: remember(assetActivityId, assetActivityScript) {
            val id = assetActivityId
            val script = assetActivityScript
            if (id == null || script == null) null else ActivityAsset.ckbType(id, JSONObject(script))
        }
        View.SPORES -> model.spores.firstOrNull { it.id == assetActivityId }?.let(ActivityAsset::spore)
        else -> model.tokens.firstOrNull { it.id == assetActivityId }?.let(ActivityAsset::token)
    }
    val assetActivityBrowser = model.assetActivityBrowser
    val assetActivityScroll = key(assetActivityBrowser) { rememberLazyListState() }

    fun openAssetActivity(source: View, id: String, script: JSONObject? = null) {
        assetActivityFrom = source
        assetActivityId = id
        assetActivityScript = script?.toString()
        model.resetAssetActivity()
        route = View.ASSET_ACTIVITY
    }
    val current = remember(model) {
        derivedStateOf(structuralEqualityPolicy()) { model.displayedReceipt() }
    }.value
    val assetActivity = route == View.ASSET_ACTIVITY && activityAsset != null
    val pendingActivity = route == View.PENDING_ACTIVITY
    val showingActivity = route == View.ACTIVITY || route == View.ACTIVITY_DETAIL || assetActivity || pendingActivity
    val wide = expandedWalletLayout()
    val twoPaneActivity = showingActivity && wide
    val assetSelection = when (route) {
        View.TOKEN_DETAIL -> tokenDetailId?.let { AssetBrowseSelection(ShowcaseKind.TOKEN, it) }
        View.CAPPED_TOKENS -> initialCappedId?.let { AssetBrowseSelection(ShowcaseKind.CAPPED_TOKEN, it) }
        View.NATIVE_COLLECTIBLES -> initialCollectibleId?.let { AssetBrowseSelection(ShowcaseKind.NATIVE_COLLECTIBLE, it) }
        View.SPORES -> sporeId?.takeIf { sporesBack == View.ASSETS }?.let { AssetBrowseSelection(ShowcaseKind.SPORE, it) }
        else -> null
    }
    val expandedAsset = assetSelection?.takeIf { wide && !assetTaskOpen && current == null && model.plan == null && messageLink == null }
    LaunchedEffect(profileKey, assetDetailScope, route) {
        if (assetDetailScope != null && assetDetailScope != profileKey &&
            route in setOf(View.TOKEN_DETAIL, View.TOKEN_RECEIVE, View.SPORES, View.CAPPED_TOKENS, View.NATIVE_COLLECTIBLES)) {
            assetDetailScope = null
            route = View.ASSETS
        }
    }
    LaunchedEffect(profileKey, assetCreationScope, route, model.unlocked) {
        if (route == View.ASSET_CREATE && (!model.unlocked || assetCreationScope != profileKey)) {
            closeAssetCreation(View.ASSETS)
        }
    }
    val topLevel = route in setOf(View.ASSETS, View.BRIDGE, View.SPACES, View.ACTIVITY, View.APPS, View.SETTINGS) ||
        (route == View.ACTIVITY_DETAIL && twoPaneActivity) || expandedAsset != null
    val networkStatus by remember(model) {
        derivedStateOf {
            when {
                model.profile == null -> NetworkStatus.OFFLINE
                listOf(model.ckbStatus, model.stemStatus).any { it != null && it != NODE_CATCHING_UP } -> NetworkStatus.NEEDS_ATTENTION
                model.ckbStatus == NODE_CATCHING_UP || model.stemStatus == NODE_CATCHING_UP -> NetworkStatus.CONNECTING
                model.ckbBalance != null && model.stemBalance != null -> NetworkStatus.CONNECTED
                else -> NetworkStatus.CONNECTING
            }
        }
    }
    fun clearDraft() {
        sendState.removeState("transaction-$draftVersion")
        draftVersion++
        draft = TransactionDraft()
        sendDraftScope = null
        sendSourceReceipt = null
        sendSourceView = null
        model.clearStakeChallenge()
    }
    fun openSend(operation: Action) {
        clearDraft()
        model.dismissError()
        paymentAssetId = null
        sendReturn = null
        action = operation
        route = View.SEND
    }
    fun backFromForm() {
        val original = sendSourceReceipt
        val origin = sendSourceView
        clearDraft()
        model.dismissError()
        if (original == null) route = sendReturn ?: backFromSend
        else {
            route = origin ?: View.ACTIVITY
            model.showReceipt(original)
        }
    }
    fun openSavedPayment(scope: PaymentDraftScope, returnTo: View?) {
        openSend(scope.chain.payment)
        sendDraftScope = scope
        paymentAssetId = scope.asset.takeIf { scope.assetKind == null }
        sendReturn = returnTo
    }
    fun openAssetPayment(chain: RecipientChain, kind: PaymentAssetKind, id: String, from: View) {
        openSavedPayment(model.paymentDraftScope(chain, id, assetKind = kind), from)
    }
    fun closeReceipt() {
        if (route == View.ASSET_CREATE && model.busy) return
        model.showReceipt(null)
        if (route == View.GOVERNANCE_HOME && current?.action == Action.STEM_GOVERNANCE) {
            spaceState.removeState("governance-$governanceId")
        }
        when (route) {
            View.SEND -> backFromForm()
            View.QUICK_SEND -> route = View.ASSETS
            View.SPACE_FUND_ASSETS -> route = View.SPACE_DETAIL
            View.GOVERNANCE_FUND_ASSETS -> route = View.GOVERNANCE_HOME
            View.MARKET_ORDER -> {
                marketRetryReceipt = null
                marketRetryOrigin = null
                route = View.MARKETS
            }
            View.FUNDING_CELLS -> assetState.removeState("funding-cells")
            View.TOKEN_SWAP -> if (current?.action?.tokenSwap == true && current.rejected == null) {
                assetCache.capped.refreshAfterWrite()
                if (current.action == Action.STEM_TOKEN_OFFER) postedSwap = current.id
            }
            View.ASSET_CREATE -> if (current != null && current.id == assetOperationReceipt) {
                assetOperationReceipt = null
                val kind = AssetCreationKind.entries.firstOrNull { it.action == current.action }
                if (kind != null && current.rejected == null) {
                    recentCreationReceipt = current.id
                    assetCreationDrafts.removeState(kind.name)
                    when (kind) {
                        AssetCreationKind.TOKEN -> assetCache.capped.refreshAfterWrite()
                        AssetCreationKind.COLLECTIBLE -> assetCache.collectibles.refreshAfterWrite()
                    }
                    createdAssetKind = kind
                    assetDetailScope = null
                    assetTaskOpen = false
                    closeAssetCreation(View.ASSETS)
                }
            }
            View.CAPPED_TOKENS, View.NATIVE_COLLECTIBLES -> if (current != null && current.id == assetOperationReceipt) {
                val supplyWrite = route == View.CAPPED_TOKENS && current.action.changesCappedSupply
                if (route == View.CAPPED_TOKENS) {
                    if (!supplyWrite || current.rejected == null) {
                        cappedFlowRevision++
                        assetCache.capped.refreshAfterWrite()
                    }
                } else {
                    collectibleFlowRevision++
                    assetCache.collectibles.refreshAfterWrite()
                }
                assetOperationReceipt = null
                if (!supplyWrite || current.rejected == null) assetTaskOpen = false
            }
            else -> Unit
        }
    }
    fun repeatReceipt(payment: Receipt) {
        val scope = model.repeatPaymentDraft(payment.id) ?: return
        val origin = route
        val returnView = sendReturn.takeIf { origin == View.SEND }
        model.showReceipt(null)
        openSavedPayment(scope, returnView)
        sendSourceReceipt = payment.id
        sendSourceView = origin
    }
    fun openFreshSwap(receiptId: String) {
        if (model.displayedReceipt()?.id != receiptId) return
        val initial = model.receipt(receiptId)?.freshMarketSwap(model.markets) ?: return
        marketRetryReceipt = receiptId
        marketRetryOrigin = route
        marketState.removeState("market-form")
        marketId = initial.marketId
        action = Action.MARKET_SWAP
        orderId = ""
        model.showReceipt(null)
        model.dismissError()
        route = View.MARKET_ORDER
    }
    fun backFromMarketForm() {
        val original = marketRetryReceipt
        val origin = marketRetryOrigin
        marketRetryReceipt = null
        marketRetryOrigin = null
        model.dismissError()
        route = origin ?: View.MARKETS
        if (original != null) model.showReceipt(original)
    }
    fun closeSpaceReview() {
        val viewed = model.spaceReview
        val saved = viewed != null && model.sharedProposals.any { it.id == viewed.id }
        model.clearSpaceReview()
        model.dismissError()
        route = if (saved && spaceReviewFrom in setOf(View.SPACE_PROPOSE, View.SPACE_COUNCIL_RULES)) View.SPACE_DETAIL else spaceReviewFrom
    }
    fun closeNetworkSettings() {
        model.clearNetworkCheck()
        model.dismissError()
        route = networkSettingsReturn ?: View.SETTINGS
        reviewingLink = requestNetworkLink != null && requestNetworkLink == model.pendingPaymentLink
        networkSettingsReturn = null
        requestNetworkLink = null
    }
    fun openWebsite(site: AppSite) {
        model.dismissError()
        model.clearAppReview()
        appSiteFrom = if (route == View.APP_CONNECTIONS) View.APP_CONNECTIONS else View.APPS
        appSite = site
        appInboxFromSite = false
        route = View.APP_SITE
    }
    fun closeWebsite() {
        appSite = null
        appInboxFromSite = false
        route = appSiteFrom
    }
    fun openAppInbox(fromSite: Boolean = false) {
        appInboxFromSite = fromSite
        appInboxFrom = route.takeIf { it == View.APPROVAL_INBOX } ?: View.APPS
        route = View.APP_INBOX
    }
    fun closeAppInbox() {
        route = if (appInboxFromSite && appSite != null) View.APP_SITE else appInboxFrom
        appInboxFromSite = false
    }
    fun openContractInbox() {
        contractInboxFrom = route.takeIf { it == View.APPROVAL_INBOX } ?: View.APPS
        route = View.CONTRACT_REQUESTS
    }
    fun openApprovalInbox() {
        model.dismissError()
        approvalInboxFrom = route
        route = View.APPROVAL_INBOX
    }
    fun openAppConnections() {
        model.dismissError()
        appConnectionsFrom = if (route == View.SETTINGS) View.SETTINGS else View.APPS
        route = View.APP_CONNECTIONS
    }
    fun openAppRequest(request: AppRequest) {
        model.dismissError()
        model.clearAppReview()
        appRequestId = request.id
        route = View.APP_REQUEST
    }
    fun closeAppRequest() {
        if (model.appReview != null) model.clearAppReview()
        else { appRequestId = null; route = View.APP_INBOX }
        model.dismissError()
    }
    fun closeAppResult() {
        appResultId = null
        route = View.APP_INBOX
        model.dismissError()
    }
    fun openExternalContract(item: ExternalContract) {
        model.dismissError()
        model.clearExternalContractReview()
        model.clearPeerQueueNotice()
        contractId = item.id
        route = View.CONTRACT_DETAIL
    }
    fun closeExternalContract() {
        if (model.externalContractReview != null || model.externalContractMerge != null) model.clearExternalContractReview()
        else {
            contractId = null
            model.clearPeerQueueNotice()
            route = View.CONTRACT_REQUESTS
        }
        model.dismissError()
    }
    fun openPeerDevices() {
        peerDevicesFrom = route
        selectedPeerItem = null
        model.clearPeerReview()
        model.dismissError()
        route = View.PEER_DEVICES
    }
    fun closePeerReview() {
        selectedPeerItem = null
        model.clearPeerReview()
        model.dismissError()
        route = peerReviewFrom
    }
    fun openPeerRequest(item: PeerInboxItem) {
        peerReviewFrom = route
        selectedPeerItem = item
        model.clearPeerReview()
        route = View.PEER_REVIEW
        model.openPeerRequest(item)
    }
    fun closeTransfer(next: View) {
        model.resetTransferReview()
        model.dismissError()
        route = next
    }
    fun openSpaceImport() {
        model.clearSpaceImport()
        model.dismissError()
        spaceImportFrom = route
        route = View.SPACE_IMPORT
    }
    fun closeSpaceImport() {
        model.clearSpaceImport()
        model.dismissError()
        route = spaceImportFrom
    }
    fun openSpaceProposal(proposal: SpaceProposal) {
        val receipt = model.spaceReceipt(proposal)?.takeIf(Receipt::pending)
        if (receipt != null) {
            model.dismissError()
            model.showReceipt(receipt.id)
            return
        }
        spaceId = proposal.space.id
        model.openSpaceProposal(proposal.id)
    }
    LaunchedEffect(model.openedSpaceId) {
        val id = model.openedSpaceId ?: return@LaunchedEffect
        spaceId = id
        model.clearSpaceReview()
        model.closeOpenedSpace()
        route = View.SPACE_DETAIL
    }
    LaunchedEffect(model.openedGovernanceId) {
        val id = model.openedGovernanceId ?: return@LaunchedEffect
        governanceId = id
        model.closeOpenedGovernance()
        route = View.GOVERNANCE_HOME
    }
    LaunchedEffect(model.spaceReview?.id, route) {
        if (model.spaceReview != null && route in setOf(View.SPACES, View.SPACE_DETAIL, View.SPACE_PROPOSE, View.SPACE_COUNCIL_RULES,
                View.PEER_DEVICES, View.APPROVAL_INBOX)) {
            spaceReviewFrom = route
            route = View.SPACE_REVIEW
        } else if (model.spaceReview == null && route == View.SPACE_REVIEW) {
            route = if (sharedSpace == null) View.SPACES else View.SPACE_DETAIL
        }
    }
    LaunchedEffect(Unit) {
        // An earlier build could save this route during an activity recreation.
        if (route == View.PROOF) route = View.SETTINGS
    }
    LaunchedEffect(route, activityBrowser.detail) {
        if (route == View.ACTIVITY_DETAIL && activityBrowser.detail == null) route = View.ACTIVITY
    }
    LaunchedEffect(route, appSite, viewedAppRequest) {
        if (route == View.APP_SITE && appSite == null) route = appSiteFrom
        if (route == View.APP_REQUEST && viewedAppRequest == null) {
            model.clearAppReview()
            model.dismissError()
            route = View.APP_INBOX
        }
    }
    val appRouteActive = route == View.APP_SITE || appInboxFromSite &&
        route in setOf(View.APP_INBOX, View.APP_REQUEST, View.APP_SAVED_RESULT)
    LaunchedEffect(appRouteActive) {
        if (!appRouteActive) {
            appSite = null
            appInboxFromSite = false
        }
    }
    LaunchedEffect(model.openedExternalContract) {
        val opened = model.openedExternalContract
        if (opened != null) {
            if (route == View.PEER_REVIEW) closePeerReview()
            model.externalContracts.firstOrNull { it.id == opened }?.let(::openExternalContract)
            model.clearOpenedExternalContract()
        }
    }
    LaunchedEffect(route, model.unlocked, viewedContract) {
        if (route in setOf(View.CONTRACT_DETAIL, View.SEND_CONTRACT_TRANSFER) && model.unlocked && viewedContract == null) {
            contractId = null
            model.clearExternalContractReview()
            route = View.CONTRACT_REQUESTS
        }
    }
    LaunchedEffect(route, model.unlocked, viewedAppResult) {
        if (route == View.APP_SAVED_RESULT && model.unlocked && viewedAppResult == null) closeAppResult()
    }
    LaunchedEffect(route, peerItem) {
        if (route == View.PEER_REVIEW && peerItem == null) route = peerReviewFrom
    }
    LaunchedEffect(model.unlocked, model.selectedReceipt) {
        if (!model.unlocked) {
            if (route == View.SEND && sendDraftScope != null) route = View.PAYMENT_DRAFTS
            if (route == View.QUICK_SEND) route = View.ASSETS
            chooseAdvancedNetwork = false
            accountPicker = false
            reviewingLink = false
            networkSettingsReturn = null
            requestNetworkLink = null
            reviewingAppLink = false
            reviewingMessageLink = null
            appSite = null
            selectedPeerItem = null
            if (route == View.MESSAGE_PROOFS) route = View.SETTINGS
        }
        if (!model.unlocked || (route == View.SEND && model.selectedReceipt != null)) clearDraft()
    }
    BackHandler(enabled = model.unlocked && model.watchSession == null && messageLink == null &&
        (!topLevel || route in setOf(View.BRIDGE, View.SPACES, View.APPS, View.ACTIVITY_DETAIL) || expandedAsset != null || current != null || model.plan != null) &&
        route != View.MESSAGE_PROOFS &&
        (route !in setOf(View.CAPPED_TOKENS, View.NATIVE_COLLECTIBLES) || current != null || model.plan != null) && !model.busy) {
        when {
            model.plan != null -> model.cancelReview()
            route == View.WALLETS -> route = walletLibraryFrom
            current != null -> closeReceipt()
            route == View.SEND -> backFromForm()
            route == View.ASSET_CREATE -> closeAssetCreation()
            route == View.SPORES -> route = if (sporesBack == View.BRIDGE) View.BRIDGE else View.ASSETS
            route in setOf(View.SPACES, View.APPS) -> route = View.SETTINGS
            route == View.INTERCELL -> route = View.BRIDGE
            route in setOf(View.BRIDGE, View.PAYMENT_DRAFTS, View.TOKEN_SWAP) -> route = View.ASSETS
            route == View.APP_REQUEST -> closeAppRequest()
            route == View.APP_SAVED_RESULT -> closeAppResult()
            route == View.CONTRACT_DETAIL -> closeExternalContract()
            route == View.APP_SITE -> closeWebsite()
            route == View.APP_CONNECTIONS -> route = appConnectionsFrom
            route == View.APP_INBOX -> closeAppInbox()
            route == View.CONTRACT_REQUESTS -> route = contractInboxFrom
            route == View.SPACE_REVIEW -> closeSpaceReview()
            route == View.SPACE_IMPORT -> closeSpaceImport()
            route == View.GOVERNANCE_JOIN -> {
                model.clearSpaceImport()
                model.dismissError()
                route = View.SPACES
            }
            route == View.PEER_REVIEW -> closePeerReview()
            route == View.PEER_DEVICES -> route = peerDevicesFrom
            route == View.APPROVAL_INBOX -> route = approvalInboxFrom
            route == View.SEND_WALLET_TRANSFER -> closeTransfer(View.BACKUPS)
            route == View.SEND_PROPOSAL_TRANSFER -> closeTransfer(View.SPACE_REVIEW)
            route == View.RECEIVE_PROPOSAL_TRANSFER -> closeTransfer(View.SPACES)
            route == View.SEND_CONTRACT_TRANSFER -> closeTransfer(View.CONTRACT_DETAIL)
            route == View.RECEIVE_CONTRACT_TRANSFER -> closeTransfer(View.CONTRACT_REQUESTS)
            route in setOf(View.SPACE_RECEIVE, View.SPACE_PROPOSE, View.SPACE_COUNCIL_RULES, View.SPACE_FUND_ASSETS) -> route = View.SPACE_DETAIL
            route == View.SPACE_CREATE || route == View.SPACE_DETAIL -> route = View.SPACES
            route == View.GOVERNANCE_CREATE -> route = View.SPACE_CREATE
            route == View.GOVERNANCE_FUND_ASSETS -> route = View.GOVERNANCE_HOME
            route == View.GOVERNANCE_HOME -> route = View.SPACES
            route == View.FUNDING_CELLS -> {
                assetState.removeState("funding-cells")
                model.dismissError()
                route = View.ASSETS
            }
            route == View.TOKEN_DETAIL -> route = View.ASSETS
            route == View.TOKEN_RECEIVE -> route = View.TOKEN_DETAIL
            route == View.ASSET_ACTIVITY -> if (assetActivityBrowser.detail != null) assetActivityBrowser.detail = null else route = assetActivityFrom
            route == View.BACKUPS -> route = backupsFrom
            route == View.BACKUP_RESTORE || route == View.RECOVERY_PHRASE -> route = View.BACKUPS
            route == View.BACKUP_RESTORE_PHRASE -> {
                model.dismissError()
                route = View.BACKUP_RESTORE
            }
            route == View.BACKUP_RESTORE_DEVICE -> closeTransfer(View.BACKUP_RESTORE)
            route == View.BACKUP_RESTORE_FILE || route == View.BACKUP_RESTORE_GOOGLE -> {
                model.resetBackup()
                model.dismissError()
                route = View.BACKUP_RESTORE
            }
            route == View.NETWORK_SETTINGS -> closeNetworkSettings()
            route == View.EXPLORERS -> route = View.NETWORK_SETTINGS
            route in setOf(View.PASSWORD, View.BIOMETRIC, View.PASSKEY, View.MANAGE_ACCOUNTS) -> route = View.SETTINGS
            route in setOf(View.BACKUP_EXPORT, View.BACKUP_CHECK, View.BACKUP_GOOGLE_EXPORT, View.BACKUP_GOOGLE_CHECK, View.BACKUP_PASSKEY_EXPORT) -> {
                model.resetBackup()
                model.dismissError()
                route = View.BACKUPS
            }
            route == View.REWARDS -> route = View.STAKE
            route == View.MARKET_ORDER -> backFromMarketForm()
            route == View.ACTIVITY_DETAIL -> {
                activityBrowser.detail = null
                route = View.ACTIVITY
            }
            else -> route = View.ASSETS
        }
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        val watched = model.watchSession
        if (!model.unlocked) {
            Gate(model)
        } else if (watched != null) {
            WatchedWallet(model, watched, showWallets = route == View.WALLETS,
                closeWallets = { model.dismissError(); route = walletLibraryFrom }, openAccounts = { fromActivity ->
                route = if (fromActivity) View.ACTIVITY else View.ASSETS
                openAccountPicker(fromActivity)
            }, leave = {
                model.dismissError()
                model.stopWatching()
                route = View.ASSETS
            })
        } else {
            val tab = when {
                expandedAsset != null || route == View.BRIDGE || pendingActivity -> View.ASSETS
                route == View.ACTIVITY_DETAIL -> View.ACTIVITY
                route == View.SPACES || route == View.APPS -> View.SETTINGS
                else -> route
            }
            val tabs = if (messageLink == null && (topLevel || pendingActivity) && (current == null || twoPaneActivity) && model.plan == null) {
                listOf(View.ASSETS to stringResource(R.string.assets), View.ACTIVITY to stringResource(R.string.activity),
                    View.SETTINGS to stringResource(R.string.wallet_more))
            } else emptyList()
            fun selectTab(destination: View) {
                if (twoPaneActivity && model.busy) return
                if (destination == route && current == null && (route != View.ACTIVITY || activityBrowser.detail == null)) return
                focus.clearFocus()
                model.dismissError()
                if (twoPaneActivity) {
                    if (!pendingActivity) activityBrowser.detail = null
                    model.showReceipt(null)
                }
                route = destination
            }
            val peerRequestCount = if (tabs.isNotEmpty() && route != View.SPACES) model.pendingPeerApprovals.size else 0
            WalletNavigationLayout(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), wide, tab, tabs,
                ::selectTab, peerRequestCount = peerRequestCount) {
                fun openNetworkSettings() {
                    focus.clearFocus()
                    model.cancelReview()
                    model.showReceipt(null)
                    if (route in setOf(View.BACKUP_CHECK, View.BACKUP_EXPORT, View.BACKUP_GOOGLE_CHECK, View.BACKUP_GOOGLE_EXPORT,
                            View.BACKUP_PASSKEY_EXPORT, View.BACKUP_RESTORE_FILE, View.BACKUP_RESTORE_GOOGLE)) model.resetBackup()
                    if (route == View.SEND) clearDraft()
                    model.clearSpaceReview()
                    model.clearSpaceImport()
                    model.clearPeerReview()
                    model.resetTransferReview()
                    selectedPeerItem = null
                    model.clearAppReview()
                    model.clearExternalContractReview()
                    appSite = null
                    route = View.NETWORK_SETTINGS
                }
                @Composable
                fun AssetOverview(pane: Modifier) {
                    fun openAsset(destination: View, selected: Boolean) {
                        assetDetailScope = profileKey.takeIf { selected }
                        assetTaskOpen = false
                        model.dismissError()
                        route = destination
                    }
                    assetState.SaveableStateProvider("asset-home") {
                        Assets(model, pane, browsingDetail = expandedAsset != null, send = {
                                model.dismissError()
                                sendState.removeState("quick-send")
                                route = View.QUICK_SEND
                            }, receive = {
                                receiveCkb = true
                                receiveCkbTokenId = null
                                chooseReceiveNetwork = true
                                route = View.RECEIVE
                            },
                            swap = { model.dismissError(); route = View.TOKEN_SWAP },
                            setup = {
                                networkSettingsReturn = View.ASSETS
                                openNetworkSettings()
                            }, stake = { route = View.STAKE }, markets = { route = View.MARKETS },
                            library = { searching, changeSearch ->
                                AssetLibrary(model, assetCache, expandedAsset, searching, changeSearch, closeDetail = {
                                    assetDetailScope = null
                                    route = View.ASSETS
                                }, openToken = {
                                    tokenDetailId = it.id
                                    openAsset(View.TOKEN_DETAIL, selected = true)
                                }, openSpore = {
                                    sporeId = it.id
                                    sporesBack = View.ASSETS
                                    openAsset(View.SPORES, selected = true)
                                }, cappedTokens = { id ->
                                    if (id != null && id != initialCappedId) assetState.removeState("capped-detail")
                                    initialCappedId = id
                                    openAsset(View.CAPPED_TOKENS, selected = id != null)
                                }, nativeCollectibles = { id ->
                                    if (id != null && id != initialCollectibleId) assetState.removeState("collectible-detail")
                                    initialCollectibleId = id
                                    openAsset(View.NATIVE_COLLECTIBLES, selected = id != null)
                                }, create = ::openAssetCreation, createdKind = createdAssetKind, consumeCreated = { createdAssetKind = null },
                                    recentCreationReceipt = recentCreationReceipt, consumeCreationReceipt = { recentCreationReceipt = null },
                                    openCkbTypeActivity = { openAssetActivity(View.ASSETS, it.id, it.ckbType) },
                                    sendCkbToken = { openAssetPayment(RecipientChain.CKB, PaymentAssetKind.TOKEN, it, View.ASSETS) },
                                    receiveCkbToken = {
                                        receiveCkb = true
                                        receiveCkbTokenId = it
                                        chooseReceiveNetwork = false
                                        route = View.RECEIVE
                                    })
                            },
                            manageCells = { chain ->
                                model.dismissError()
                                if (chain != null) fundingChain = chain
                                route = View.FUNDING_CELLS
                            },
                            bridge = { model.dismissError(); route = View.BRIDGE },
                            pendingActivity = {
                                model.dismissError()
                                model.showReceipt(null)
                                route = View.PENDING_ACTIVITY
                            },
                            backups = { backupsFrom = View.ASSETS; route = View.BACKUPS }, drafts = { route = View.PAYMENT_DRAFTS })
                    }
                }

                @Composable
                fun SelectedAsset(pane: Modifier) {
                    when (route) {
                        View.NATIVE_COLLECTIBLES -> assetState.SaveableStateProvider(collectibleState) {
                            NativeCollectibleScreen(model, pane, initialCollectibleId, collectibleFlowRevision, assetCache,
                                inPane = expandedAsset != null, fullScreenTask = { assetTaskOpen = it },
                                send = { openAssetPayment(RecipientChain.STEM, PaymentAssetKind.COLLECTIBLE, it, View.NATIVE_COLLECTIBLES) }) {
                                route = View.ASSETS
                            }
                        }
                        View.CAPPED_TOKENS -> assetState.SaveableStateProvider(cappedState) {
                            CappedTokensScreen(model, pane, initialCappedId, cappedFlowRevision, assetCache,
                                inPane = expandedAsset != null, fullScreenTask = { assetTaskOpen = it },
                                send = { openAssetPayment(RecipientChain.STEM, PaymentAssetKind.CAPPED, it, View.CAPPED_TOKENS) },
                                openSupplyReceipt = { id ->
                                    assetOperationReceipt = id
                                    model.showReceipt(id)
                                }) {
                                route = View.ASSETS
                            }
                        }
                        View.TOKEN_DETAIL, View.TOKEN_RECEIVE -> {
                            if (detailToken == null) AssetUnavailable(pane) { route = View.ASSETS }
                            else if (route == View.TOKEN_DETAIL) TokenDetail(model, detailToken, pane, assetCache, inPane = expandedAsset != null, send = { chain ->
                                openSend(chain.payment)
                                paymentAssetId = detailToken.id
                                sendReturn = View.TOKEN_DETAIL
                            }, receive = { chain ->
                                receiveCkb = chain == RecipientChain.CKB
                                route = View.TOKEN_RECEIVE
                            }, activity = { openAssetActivity(View.TOKEN_DETAIL, detailToken.id) }) { route = View.ASSETS }
                            else {
                                val chain = if (receiveCkb) RecipientChain.CKB else RecipientChain.STEM
                                val option = detailToken.paymentOption(chain)
                                ReceiveAddress(chain, model.account?.optString(chain.profileKey).orEmpty(), model.profile,
                                    model.accounts.selected.displayName(), pane, assetSymbol = detailToken.symbol, explorers = model.explorers(),
                                    assetTypeHash = option.typeHash, requestToken = option) {
                                    route = View.TOKEN_DETAIL
                                }
                            }
                        }
                        View.SPORES -> Spores(model, pane, spore, assetCache, { sporeId = it }, ::openSend,
                            send = { chain, id -> openAssetPayment(chain, PaymentAssetKind.SPORE, id, View.SPORES) },
                            activity = { spore?.let { openAssetActivity(View.SPORES, it.id) } },
                            inPane = expandedAsset != null,
                            backLabel = stringResource(if (sporesBack == View.BRIDGE) R.string.bridge else R.string.back_assets)) {
                            model.dismissError()
                            route = if (sporesBack == View.BRIDGE) View.BRIDGE else View.ASSETS
                        }
                        else -> Unit
                    }
                }

                val browserVisible = route == View.APP_SITE && appSite != null && messageLink == null &&
                    model.plan == null && current == null
                if (messageLink == null && model.plan == null && (current == null || twoPaneActivity) &&
                    (route == View.ASSETS || expandedAsset != null || showingActivity)) {
                    WalletToolbar(model.accounts.selected.displayName(), model.profile?.optString("name"),
                        networkStatus, !model.busy, wide,
                        accounts = { openAccountPicker(fromActivity = showingActivity) }, networkSettings = {
                            networkSettingsReturn = route
                            openNetworkSettings()
                        })
                }
                if (messageLink == null && model.pendingPaymentLink != null && model.plan == null && current == null &&
                    !accountPicker && requestNetworkLink == null) {
                    PendingRequestBanner(stringResource(R.string.payment_request), stringResource(R.string.review_request),
                        !model.busy, reviewIcon = R.drawable.stemkey_ic_clipboard_text, review = { reviewingLink = true }, dismiss = {
                        reviewingLink = false
                        model.clearPaymentLink()
                    })
                }
                if (messageLink == null && model.pendingAppLink != null && model.plan == null && current == null &&
                    model.appReview == null && route != View.APP_SITE && !accountPicker) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = PageGutter), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.app_link_received), Modifier.weight(1f))
                        WalletTextButton(onClick = { reviewingAppLink = true }, enabled = !model.busy) {
                            Text(stringResource(R.string.app_link_review))
                        }
                    }
                }
                val pendingMessage = model.pendingMessageLink
                if (pendingMessage != null && messageLink == null && model.plan == null && current == null &&
                    model.appReview == null && model.externalContractReview == null && model.spaceReview == null &&
                    !accountPicker && route != View.MESSAGE_PROOFS) {
                    PendingRequestBanner(stringResource(R.string.message_request_received), stringResource(R.string.message_review), !model.busy,
                        review = { focus.clearFocus(); model.dismissError(); reviewingMessageLink = pendingMessage },
                        dismiss = { model.clearMessageLink(pendingMessage) })
                }
                val pendingContract = model.pendingContractLink
                if (pendingContract != null && messageLink == null && model.plan == null && current == null &&
                    model.appReview == null && model.externalContractReview == null && model.spaceReview == null &&
                    !accountPicker && route !in setOf(View.MESSAGE_PROOFS, View.CONTRACT_DETAIL)) {
                    PendingRequestBanner("Contract request received", "Open request", !model.busy, review = {
                        focus.clearFocus()
                        model.dismissError()
                        openContractInbox()
                        if (model.profile != null) model.importExternalContract(pendingContract, ContractRequestSource.LINK)
                    }, dismiss = { model.clearContractLink(pendingContract) })
                }
                val pendingSpace = model.pendingSpaceLink
                if (pendingSpace != null && messageLink == null && model.plan == null && current == null &&
                    model.watchSession == null && model.appReview == null && model.externalContractReview == null &&
                    model.spaceReview == null && !accountPicker &&
                    route !in setOf(View.MESSAGE_PROOFS, View.SPACE_IMPORT, View.GOVERNANCE_JOIN)) {
                    PendingRequestBanner(stringResource(R.string.space_link_received), stringResource(R.string.space_link_review),
                        !model.busy, review = {
                            focus.clearFocus()
                            if (model.profile == null) openNetworkSettings()
                            else {
                                openSpaceImport()
                                model.previewSpaceLink(pendingSpace)
                            }
                        }, dismiss = { model.clearSpaceLink(pendingSpace) })
                }
                val entrance = if (messageLink == null && model.plan == null && (current == null || showingActivity)) {
                    route.entranceKey()
                } else null
                Box(Modifier.weight(1f).fillMaxWidth().walletPageEntrance(entrance), contentAlignment = Alignment.TopCenter) {
                    val width = Modifier.widthIn(max = 720.dp).fillMaxWidth()
                    val plan = model.plan
                    appSite?.takeIf { appRouteActive }?.let { site -> key(site, model.profile, model.walletLibrary.active) {
                        AppBrowser(model, site, width, browserVisible,
                            stringResource(if (appSiteFrom == View.APP_CONNECTIONS) R.string.back_app_connections else R.string.contract_back_apps),
                            ::closeWebsite, { openAppInbox(fromSite = true) })
                    } }
                    when {
                        messageLink != null -> key(messageLink) {
                            MessageLinkScreen(model, messageLink, width, close = { reviewingMessageLink = null }, dismiss = {
                                model.clearMessageLink(messageLink)
                                reviewingMessageLink = null
                            }, setup = {
                                reviewingMessageLink = null
                                route = View.NETWORK_SETTINGS
                            })
                        }
                        plan?.action == Action.STEM_GOVERNANCE -> GovernanceReview(model, plan, width,
                            confirm = model::confirm, cancel = model::cancelReview)
                        plan != null -> Review(model, plan, width, networkSettings = ::openNetworkSettings, networkStatus = networkStatus, confirm = {
                            if (plan.action.nativeCollectible || plan.action.cappedToken) assetOperationReceipt = plan.review.getString("id")
                            model.confirm()
                        })
                        route == View.WALLETS -> WalletLibraryPage(model, width,
                            backLabel = stringResource(when (walletLibraryFrom) {
                                View.ASSETS -> R.string.back_assets
                                View.ACTIVITY, View.ACTIVITY_DETAIL, View.ASSET_ACTIVITY -> R.string.back_activity
                                View.PENDING_ACTIVITY -> R.string.activity_pending
                                View.MANAGE_ACCOUNTS -> R.string.back_account_management
                                else -> R.string.back_settings
                            })) {
                            model.dismissError()
                            route = walletLibraryFrom
                        }
                        showingActivity -> {
                            val browser = if (assetActivity) assetActivityBrowser else activityBrowser
                            val selected = browser.detail.takeUnless { pendingActivity }
                            val asset = activityAsset.takeIf { assetActivity }
                            val selectedKey = current?.let { ActivityListItem.Local(it).key }
                                ?: selected?.let { ActivityListItem.Chain(it.row).key }
                            ActivityWorkspace(twoPaneActivity, current != null || selected != null, width,
                                detailMotionKey = selectedKey, timeline = { pane ->
                                if (pendingActivity) PendingActivity(model, pane, selectedKey.takeIf { twoPaneActivity },
                                    back = {
                                        model.showReceipt(null)
                                        route = View.ASSETS
                                    }, openActivity = {
                                        model.showReceipt(null)
                                        activityScroll.requestScrollToItem(0)
                                        route = View.ACTIVITY
                                    })
                                else WalletActivity(model, browser, pane, if (assetActivity) assetActivityScroll else activityScroll, asset,
                                    back = if (assetActivity) ({ route = assetActivityFrom }) else null,
                                    backLabel = if (assetActivityFrom == View.ASSETS) stringResource(R.string.back_assets) else null,
                                    selectedKey = selectedKey.takeIf { twoPaneActivity }, openReceipt = { id ->
                                        if (!model.busy) {
                                            focus.clearFocus()
                                            browser.detail = null
                                            model.showActivityReceipt(id, browser.allAccounts)
                                        }
                                    }) { indexed ->
                                    if (!model.busy) {
                                        focus.clearFocus()
                                        model.showReceipt(null)
                                        browser.detail = ActivitySelection(indexed, asset ?: browser.assetFilter?.asset, browser.allAccounts)
                                        if (!assetActivity) route = View.ACTIVITY_DETAIL
                                    }
                                }
                            }, detail = { pane ->
                                if (current != null) key(current.network, current.id) {
                                    ReceiptView(model, current, pane, ::openNetworkSettings, networkStatus, ::repeatReceipt, ::openFreshSwap,
                                        embedded = twoPaneActivity, backLabel = when {
                                            pendingActivity -> stringResource(R.string.activity_pending)
                                            selected?.row?.matchesReceipt(current) == true -> stringResource(R.string.back_on_chain_activity)
                                            else -> null
                                        }) { id ->
                                        if (id == null) closeReceipt() else model.showReceipt(id)
                                    }
                                } else if (selected != null) key(selected.row.chain, selected.row.effect.id) {
                                    WalletIndexedActivityDetail(model, selected, pane, embedded = twoPaneActivity) {
                                        browser.detail = null
                                        if (!assetActivity) route = View.ACTIVITY
                                    }
                                }
                            })
                        }
                        current != null -> ReceiptView(model, current, width, ::openNetworkSettings, networkStatus, ::repeatReceipt, ::openFreshSwap,
                            returnToSupply = route == View.CAPPED_TOKENS && current.id == assetOperationReceipt &&
                                current.action.changesCappedSupply && current.certified != null && current.rejected == null,
                            backLabel = when {
                                route == View.ASSET_CREATE && current.id == assetOperationReceipt && current.rejected == null ->
                                    stringResource(R.string.back_assets)
                                current.spaceProposal != null && route == View.APPROVAL_INBOX -> stringResource(R.string.back_approval_inbox)
                                current.spaceProposal != null && route == View.SPACES -> stringResource(R.string.back_spaces)
                                current.spaceProposal != null && route == View.SPACE_DETAIL -> stringResource(R.string.back_space)
                                route in setOf(View.CAPPED_TOKENS, View.NATIVE_COLLECTIBLES) &&
                                    assetActivityBrowser.detail?.row?.matchesReceipt(current) == true -> stringResource(R.string.back_on_chain_activity)
                                else -> null
                            }) { id ->
                            if (id == null) closeReceipt() else model.showReceipt(id)
                        }
                        route == View.ASSET_CREATE -> AssetCreationScreen(model, width, assetCreationKind, assetCreationDrafts,
                            back = { closeAssetCreation() })
                        route == View.TOKEN_SWAP -> assetState.SaveableStateProvider("token-swap") {
                            TokenSwapScreen(model, width, postedSwap, { postedSwap = null }) {
                                model.dismissError()
                                route = View.ASSETS
                            }
                        }
                        route in setOf(View.ASSETS, View.TOKEN_DETAIL, View.TOKEN_RECEIVE, View.CAPPED_TOKENS,
                            View.NATIVE_COLLECTIBLES, View.SPORES) -> key(profileKey) {
                            val detailKey = assetSelection ?: route.takeUnless { it == View.ASSETS }
                            AssetWorkspace(expandedAsset, detailKey, width, { AssetOverview(it) }, { SelectedAsset(it) })
                        }
                        route == View.PAYMENT_DRAFTS -> SavedPaymentDrafts(model, width, open = { scope ->
                            if (!model.busy && model.paymentDraft(scope) != null) openSavedPayment(scope, View.PAYMENT_DRAFTS)
                        }) { route = View.ASSETS }
                        route == View.APPS -> AppsHome(model, width, open = ::openWebsite, requests = { openAppInbox() },
                            connections = ::openAppConnections, contracts = ::openContractInbox,
                            review = ::openAppRequest, setup = ::openNetworkSettings, back = { route = View.SETTINGS })
                        route == View.CONTRACT_REQUESTS -> ExternalContractRequests(model, width, back = {
                            model.dismissError()
                            route = contractInboxFrom
                        }, setup = ::openNetworkSettings, open = ::openExternalContract, openPeer = ::openPeerRequest,
                            receive = { closeTransfer(View.RECEIVE_CONTRACT_TRANSFER) },
                            backLabel = stringResource(R.string.back_approval_inbox).takeIf { contractInboxFrom == View.APPROVAL_INBOX })
                        route == View.CONTRACT_DETAIL && contractRecovery != null -> SigningRecoveryPage(model, contractRecovery,
                            width, stringResource(R.string.back_contract_requests), ::closeExternalContract,
                            sendWithCode = { closeTransfer(View.SEND_CONTRACT_TRANSFER) })
                        route == View.CONTRACT_DETAIL -> viewedContract?.let { entry ->
                            ExternalContractDetail(model, entry, width, ::closeExternalContract, chooseAccount = {
                                openAccountPicker()
                            }, sendWithCode = { closeTransfer(View.SEND_CONTRACT_TRANSFER) })
                        }
                        route == View.RECEIVE_CONTRACT_TRANSFER -> ReceiveContractTransfer(model, width) { closeTransfer(View.CONTRACT_REQUESTS) }
                        route == View.SEND_CONTRACT_TRANSFER -> contractId?.let(model::contractForTransfer)?.let { entry ->
                            SendContractTransfer(model, entry, width) { closeTransfer(View.CONTRACT_DETAIL) }
                        }
                        route == View.APP_CONNECTIONS -> AppConnections(model, width,
                            stringResource(if (appConnectionsFrom == View.SETTINGS) R.string.back_settings else R.string.contract_back_apps),
                            { route = appConnectionsFrom }, ::openWebsite)
                        route == View.APP_INBOX -> AppRequests(model, width, appSite?.takeIf { appInboxFromSite },
                            ::closeAppInbox, ::openAppRequest,
                            inboxBackLabel = stringResource(R.string.back_approval_inbox).takeIf { appInboxFrom == View.APPROVAL_INBOX }) { saved ->
                            model.dismissError()
                            appResultId = saved.id
                            route = View.APP_SAVED_RESULT
                        }
                        route == View.APP_SAVED_RESULT -> viewedAppResult?.let { AppSavedResult(model, it, width, ::closeAppResult) }
                        route == View.APP_REQUEST && websiteRecovery != null -> SigningRecoveryPage(model, websiteRecovery,
                            width, stringResource(R.string.signing_recovery_back_requests), ::closeAppRequest)
                        route == View.APP_REQUEST -> viewedAppRequest?.let { request -> model.appGrant(request)?.let { grant ->
                            val review = model.appReview?.takeIf { it.requestId == request.id }
                            val payment = review?.payment
                            val contract = review?.contract
                            val message = review?.message
                            if (contract != null) AppContractReview(model, request, grant, contract, width, ::closeAppRequest)
                            else if (message != null) AppMessageReview(model, request, grant, message, width, ::closeAppRequest)
                            else if (payment?.action == Action.STEM_GOVERNANCE) GovernanceReview(model, payment, width,
                                confirm = { model.signAppRequest(request.id) }, cancel = ::closeAppRequest, appOrigin = grant.origin,
                                appDevice = model.appDevice(grant))
                            else if (payment != null) Review(model, payment, width, appOrigin = grant.origin,
                                appTitle = request.title, appDevice = model.appDevice(grant),
                                confirm = { model.signAppRequest(request.id) }, cancel = ::closeAppRequest)
                            else AppRequestDetail(model, request, grant, width, ::closeAppRequest, ::openWebsite,
                                resumeWebsite = if (appInboxFromSite && appSite?.origin == grant.origin && grant.peer == null) ({
                                    model.dismissError()
                                    model.clearAppReview()
                                    appRequestId = null
                                    closeAppInbox()
                                }) else null)
                        } }
                        route == View.FUNDING_CELLS -> assetState.SaveableStateProvider("funding-cells") {
                            ManageCells(model, fundingChain, { fundingChain = it }, width) {
                                model.dismissError()
                                assetState.removeState("funding-cells")
                                route = View.ASSETS
                            }
                        }
                        route == View.SPACES -> SpacesHome(model, proposalClock, width, create = { route = View.SPACE_CREATE }, intake = ::openSpaceImport,
                            open = { spaceId = it.id; route = View.SPACE_DETAIL }, proposal = ::openSpaceProposal,
                            setup = ::openNetworkSettings, devices = ::openPeerDevices, approvals = ::openApprovalInbox, receiveDevice = {
                                closeTransfer(View.RECEIVE_PROPOSAL_TRANSFER)
                            }, joinGovernance = {
                                model.clearSpaceImport()
                                model.dismissError()
                                route = View.GOVERNANCE_JOIN
                            }, openGovernance = {
                                model.dismissError()
                                governanceId = it.id
                                route = View.GOVERNANCE_HOME
                            }, back = { route = View.SETTINGS })
                        route == View.APPROVAL_INBOX -> ApprovalInbox(model, proposalClock, width, back = {
                            model.dismissError()
                            route = approvalInboxFrom
                        }, backLabel = stringResource(if (approvalInboxFrom == View.SPACES) R.string.back_spaces else R.string.wallet_more),
                            websites = { openAppInbox() }, contracts = ::openContractInbox,
                            devices = ::openPeerDevices, openRequest = ::openPeerRequest, openProposal = ::openSpaceProposal)
                        route == View.RECEIVE_PROPOSAL_TRANSFER -> ReceiveDeviceTransfer(model, TransferKind.PROPOSAL, width) {
                            closeTransfer(View.SPACES)
                        }
                        route == View.SEND_PROPOSAL_TRANSFER -> SendDeviceTransfer(model, TransferKind.PROPOSAL, width) {
                            closeTransfer(View.SPACE_REVIEW)
                        }
                        route == View.SEND_WALLET_TRANSFER -> SendDeviceTransfer(model, TransferKind.WALLET, width) {
                            closeTransfer(View.BACKUPS)
                        }
                        route == View.PEER_DEVICES -> PeerDevicePage(model, width, { route = peerDevicesFrom }, ::openPeerRequest)
                        route == View.PEER_REVIEW -> peerItem?.let { item ->
                            val back = stringResource(when (peerReviewFrom) {
                                View.APPROVAL_INBOX -> R.string.back_approval_inbox
                                View.CONTRACT_REQUESTS -> R.string.back_contract_requests
                                else -> R.string.back_paired_devices
                            })
                            val contract = model.peerContractReview?.takeIf { it.item == item }
                            if (contract != null) PeerContractPage(model, contract, width, back, ::closePeerReview)
                            else {
                                PeerProposalPage(model, item, width, back, ::closePeerReview) { proposal ->
                                    closePeerReview()
                                    openSpaceProposal(proposal)
                                }
                            }
                        }
                        route == View.SPACE_CREATE -> CreateSpace(model, width, governance = {
                            spaceState.removeState("governance-create")
                            route = View.GOVERNANCE_CREATE
                        }) { route = View.SPACES }
                        route == View.GOVERNANCE_CREATE -> spaceState.SaveableStateProvider("governance-create") {
                            CreateGovernance(model, width) { model.dismissError(); route = View.SPACE_CREATE }
                        }
                        route == View.GOVERNANCE_JOIN -> ImportSpaceDocument(model, width, communityOnly = true) {
                            model.clearSpaceImport()
                            model.dismissError()
                            route = View.SPACES
                        }
                        route == View.GOVERNANCE_HOME -> if (community == null) AssetUnavailable(width) { route = View.SPACES }
                            else spaceState.SaveableStateProvider("governance-${community.id}") {
                                GovernanceHome(model, community, width, fund = { address ->
                                    openSend(Action.STEM)
                                    draft.fundingRecipient = address
                                    sendReturn = View.GOVERNANCE_HOME
                                }, fundAssets = { address ->
                                    governanceTreasury = address
                                    spaceState.removeState("governance-funding-${community.id}")
                                    route = View.GOVERNANCE_FUND_ASSETS
                                }, back = { model.dismissError(); route = View.SPACES })
                            }
                        route == View.GOVERNANCE_FUND_ASSETS -> if (community == null) AssetUnavailable(width) { route = View.SPACES }
                            else spaceState.SaveableStateProvider("governance-funding-${community.id}") {
                                FundStemSpaceAssets(model, community.name, governanceTreasury, width) { route = View.GOVERNANCE_HOME }
                            }
                        route == View.SPACE_IMPORT -> ImportSpaceDocument(model, width, back = ::closeSpaceImport)
                        route == View.SPACE_REVIEW -> model.spaceReview?.let { reviewed ->
                            ReviewSpaceProposal(model, proposalClock, reviewed, width, ::closeSpaceReview, ::openSpaceImport) {
                                closeTransfer(View.SEND_PROPOSAL_TRANSFER)
                            }
                        }
                        route in setOf(View.SPACE_DETAIL, View.SPACE_RECEIVE, View.SPACE_PROPOSE, View.SPACE_COUNCIL_RULES, View.SPACE_FUND_ASSETS) -> {
                            if (sharedSpace == null) AssetUnavailable(width) { route = View.SPACES }
                            else when (route) {
                                View.SPACE_DETAIL -> SpaceDetail(model, proposalClock, sharedSpace, width, back = { route = View.SPACES }, fund = {
                                    openSend(sharedSpace.chain.payment)
                                    draft.fundingRecipient = sharedSpace.address
                                    sendReturn = View.SPACE_DETAIL
                                }, fundAssets = {
                                    spaceState.removeState("fund-assets-${sharedSpace.id}")
                                    route = View.SPACE_FUND_ASSETS
                                }, receive = { route = View.SPACE_RECEIVE }, propose = {
                                    spaceState.removeState("proposal-${sharedSpace.id}")
                                    route = View.SPACE_PROPOSE
                                }, proposeRules = {
                                    spaceState.removeState("council-rules-${sharedSpace.id}")
                                    route = View.SPACE_COUNCIL_RULES
                                }, intake = ::openSpaceImport, open = ::openSpaceProposal)
                                View.SPACE_RECEIVE -> ReceiveAddress(sharedSpace.chain, sharedSpace.address, model.profile,
                                    sharedSpace.name, width, backLabel = stringResource(R.string.back_space),
                                    explorers = model.explorers()) { route = View.SPACE_DETAIL }
                                View.SPACE_FUND_ASSETS -> spaceState.SaveableStateProvider("fund-assets-${sharedSpace.id}") {
                                    FundSpaceAssets(model, sharedSpace, width) { route = View.SPACE_DETAIL }
                                }
                                View.SPACE_COUNCIL_RULES -> spaceState.SaveableStateProvider("council-rules-${sharedSpace.id}") {
                                    DraftCouncilRules(model, sharedSpace, width) { route = View.SPACE_DETAIL }
                                }
                                else -> spaceState.SaveableStateProvider("proposal-${sharedSpace.id}") {
                                    DraftSpaceProposal(model, sharedSpace, width) { route = View.SPACE_DETAIL }
                                }
                            }
                        }
                        route == View.BRIDGE -> Bridge(model, width, bridgeAsset, { bridgeAssetId = it },
                            send = ::openSend,
                            setup = ::openNetworkSettings, intercell = { route = View.INTERCELL }, spores = {
                                sporesBack = View.BRIDGE
                                assetDetailScope = null
                                assetTaskOpen = false
                                route = View.SPORES
                            }, back = { route = View.ASSETS })
                        route == View.SETTINGS -> settingsState.SaveableStateProvider("settings") {
                            Settings(model, width, spaces = { route = View.SPACES }, apps = { route = View.APPS },
                                pendingApprovals = model.approvalRequestCount() + model.pendingPeerApprovals.size +
                                    model.proposalWork(proposalClock).count { it.member && it.needsAttention },
                                approvals = ::openApprovalInbox, password = {
                                model.resetPasswordChange()
                                route = View.PASSWORD
                            }, backups = { backupsFrom = View.SETTINGS; route = View.BACKUPS }, devices = ::openPeerDevices, biometric = {
                                model.dismissError()
                                route = View.BIOMETRIC
                            }, passkey = {
                                model.dismissError()
                                route = View.PASSKEY
                            }, messages = {
                                route = View.MESSAGE_PROOFS
                            }, wallets = {
                                model.dismissError()
                                walletLibraryFrom = View.SETTINGS
                                route = View.WALLETS
                            }, accounts = { route = View.MANAGE_ACCOUNTS }, network = ::openNetworkSettings)
                        }
                        route == View.MANAGE_ACCOUNTS -> ManageAccountsPage(model, width, manage = { openAccountPicker(mode = it) }) {
                            route = View.SETTINGS
                        }
                        route == View.NETWORK_SETTINGS -> settingsState.SaveableStateProvider("network-${model.walletLibrary.active}") {
                            NetworkSettingsScreen(model, width, back = ::closeNetworkSettings, explorers = { route = View.EXPLORERS },
                                backLabel = when {
                                    requestNetworkLink != null -> stringResource(R.string.payment_request)
                                    networkSettingsReturn in setOf(View.ACTIVITY, View.ACTIVITY_DETAIL, View.ASSET_ACTIVITY, View.PENDING_ACTIVITY) ->
                                        stringResource(R.string.back_activity)
                                    networkSettingsReturn in setOf(View.ASSETS, View.TOKEN_DETAIL, View.CAPPED_TOKENS, View.NATIVE_COLLECTIBLES, View.SPORES) ->
                                        stringResource(R.string.back_assets)
                                    else -> null
                                })
                        }
                        route == View.EXPLORERS -> ExplorerSettingsScreen(model, width) { route = View.NETWORK_SETTINGS }
                        route == View.MESSAGE_PROOFS -> key(model.profile, model.accounts.selectedIndex) {
                            MessageProofScreen(model, width) { route = View.SETTINGS }
                        }
                        route == View.PASSWORD -> ChangePassword(model, width) { route = View.SETTINGS }
                        route == View.BIOMETRIC -> BiometricSettings(model, width) {
                            model.dismissError()
                            route = View.SETTINGS
                        }
                        route == View.PASSKEY -> PasskeySettings(model, width) {
                            model.dismissError()
                            route = View.SETTINGS
                        }
                        route == View.BACKUPS -> settingsState.SaveableStateProvider("backups") {
                            BackupHome(model, width,
                                stringResource(if (backupsFrom == View.ASSETS) R.string.back_assets else R.string.back_settings), next = { check ->
                                model.resetBackup()
                                model.dismissError()
                                route = if (check) View.BACKUP_CHECK else View.BACKUP_EXPORT
                            }, sendDevice = { closeTransfer(View.SEND_WALLET_TRANSFER) }, google = { check ->
                                model.resetBackup()
                                model.dismissError()
                                route = if (check) View.BACKUP_GOOGLE_CHECK else View.BACKUP_GOOGLE_EXPORT
                            }, passkey = {
                                model.resetBackup()
                                model.dismissError()
                                route = View.BACKUP_PASSKEY_EXPORT
                            }, restore = { route = View.BACKUP_RESTORE }, viewPhrase = { route = View.RECOVERY_PHRASE }) { route = backupsFrom }
                        }
                        route == View.BACKUP_RESTORE -> BackupRestoreSources(width, model.walletLibrary.canAdd,
                            file = { route = View.BACKUP_RESTORE_FILE }, phrase = { route = View.BACKUP_RESTORE_PHRASE },
                            drive = { route = View.BACKUP_RESTORE_GOOGLE }, device = { closeTransfer(View.BACKUP_RESTORE_DEVICE) }) {
                            route = View.BACKUPS
                        }
                        route == View.BACKUP_RESTORE_PHRASE -> RestoreWalletPhrasePage(model, width, nameWallet = true, addToLibrary = true) {
                            model.dismissError()
                            route = View.BACKUP_RESTORE
                        }
                        route == View.BACKUP_RESTORE_DEVICE -> ReceiveDeviceTransfer(model, TransferKind.WALLET, width,
                            nameWallet = true, addToLibrary = true) { closeTransfer(View.BACKUP_RESTORE) }
                        route == View.RECOVERY_PHRASE -> RecoveryPhrasePage(model, width) { route = View.BACKUPS }
                        route == View.BACKUP_RESTORE_FILE || route == View.BACKUP_RESTORE_GOOGLE -> {
                            val back = {
                                model.resetBackup()
                                model.dismissError()
                                route = View.BACKUP_RESTORE
                            }
                            if (route == View.BACKUP_RESTORE_FILE)
                                OpenBackup(model, width, checkWallet = false, nameWallet = true, addToLibrary = true, back = back)
                            else OpenGoogleBackup(model, width, checkWallet = false, nameWallet = true, addToLibrary = true, back = back)
                        }
                        route == View.BACKUP_GOOGLE_EXPORT || route == View.BACKUP_GOOGLE_CHECK -> {
                            val back = {
                                model.resetBackup()
                                model.dismissError()
                                route = View.BACKUPS
                            }
                            if (route == View.BACKUP_GOOGLE_EXPORT) ExportGoogleBackup(model, width, back)
                            else OpenGoogleBackup(model, width, checkWallet = true, back = back)
                        }
                        route in setOf(View.BACKUP_EXPORT, View.BACKUP_CHECK, View.BACKUP_PASSKEY_EXPORT) -> {
                            val back = {
                                model.resetBackup()
                                model.dismissError()
                                route = View.BACKUPS
                            }
                            if (route != View.BACKUP_CHECK) ExportBackup(model, width, back, withPasskey = route == View.BACKUP_PASSKEY_EXPORT)
                            else OpenBackup(model, width, checkWallet = true, back = back)
                        }
                        route == View.QUICK_SEND -> sendState.SaveableStateProvider("quick-send") {
                            QuickSend(model, width, advanced = { chain, scope, form ->
                                when {
                                    chain == null -> chooseAdvancedNetwork = true
                                    scope != null && form != null && model.savePaymentDraft(scope, form) -> openSavedPayment(scope, View.ASSETS)
                                    scope == null -> openSend(chain.payment)
                                }
                            }, back = { model.dismissError(); route = View.ASSETS })
                            if (chooseAdvancedNetwork) AdvancedPaymentChainPicker(model, dismiss = { chooseAdvancedNetwork = false }) { chain ->
                                chooseAdvancedNetwork = false
                                openSend(chain.payment)
                            }
                        }
                        route == View.SEND -> sendState.SaveableStateProvider("transaction-$draftVersion") {
                            val savedScope = sendDraftScope
                            when {
                                action.staking -> StakeTransaction(model, action, validatorKey, stakePosition, draft, width, ::backFromForm)
                                action.intercell && action != Action.INTERCELL -> CkbMessageForm(model, action, draft, width, ::backFromForm)
                                savedScope != null && !model.isCurrentPaymentDraft(savedScope) -> AssetUnavailable(width, ::backFromForm)
                                savedScope?.assetKind == PaymentAssetKind.COLLECTIBLE ->
                                    NativeCollectiblePayment(model, width, savedScope, ::backFromForm)
                                paymentAssetId != null && paymentAsset == null -> AssetUnavailable(width, ::backFromForm)
                                else -> Send(model, action, if (action.bridge && !action.spore) bridgeAsset else paymentAsset,
                                    spore.takeIf { action.spore }, draft, width, ::backFromForm, savedScope)
                            }
                        }
                        route == View.STAKE -> assetState.SaveableStateProvider("staking") {
                            StakeScreen(model, width, { operation, key, identity ->
                                validatorKey = key
                                stakePosition = identity
                                openSend(operation)
                            }, rewards = { route = View.REWARDS }) { route = View.ASSETS }
                        }
                        route == View.REWARDS -> StakeRewards(model, width) { route = View.STAKE }
                        route == View.MARKETS -> marketState.SaveableStateProvider("market-screen-$profileKey-${market?.id}") {
                            MarketsScreen(model, market, width, { marketId = it }, { operation, order ->
                                marketState.removeState("market-form")
                                marketRetryReceipt = null
                                marketRetryOrigin = null
                                action = operation
                                orderId = order
                                route = View.MARKET_ORDER
                            }) { route = View.ASSETS }
                        }
                        route == View.MARKET_ORDER && market != null -> marketState.SaveableStateProvider("market-form") {
                            val initial = marketRetryReceipt?.let(model::receipt)?.freshMarketSwap(model.markets)
                                ?.takeIf { it.marketId == market.id }
                            if (marketRetryReceipt != null && initial == null) AssetUnavailable(width, ::backFromMarketForm)
                            else MarketForm(model, market, action, orderId, width, initial, ::backFromMarketForm)
                        }
                        route == View.MARKET_ORDER -> AssetUnavailable(width, ::backFromMarketForm)
                        route == View.ASSET_ACTIVITY -> AssetUnavailable(width) { route = assetActivityFrom }
                        route == View.RECEIVE -> {
                            val chain = if (receiveCkb) RecipientChain.CKB else RecipientChain.STEM
                            Receive(chain, model.account?.optString(chain.profileKey).orEmpty(), model.profile,
                                model.accounts.selected.displayName(), width, model.explorers(), model.ckbPaymentTokens,
                                receiveCkbTokenId, selectCkbToken = { receiveCkbTokenId = it },
                                selectNetwork = if (chooseReceiveNetwork) ({ next ->
                                    receiveCkb = next == RecipientChain.CKB
                                    receiveCkbTokenId = null
                                }) else null) { route = View.ASSETS }
                        }
                        route == View.INTERCELL -> Intercell(model, width,
                            ::openSend, { route = View.BRIDGE })
                    }
                }
            }
            val appLink = model.pendingAppLink
            if (reviewingAppLink && appLink != null) {
                val site = remember(appLink) { runCatching { AppSite.fromLink(appLink) } }
                val dismiss = { reviewingAppLink = false; model.clearAppLink() }
                AppLinkReview(site, dismiss) { target ->
                    dismiss()
                    openWebsite(target)
                }
            }
            val pendingLink = model.pendingPaymentLink
            if (reviewingLink && pendingLink != null) {
                var attempt by remember(pendingLink) { mutableIntStateOf(0) }
                val reviewedProfile = model.profile
                val reviewedAccount = model.account
                val parsed by key(pendingLink, reviewedProfile, reviewedAccount, attempt) {
                    produceState<Result<PaymentRequest>?>(null) {
                        value = try {
                            Result.success(model.readPaymentLink(pendingLink))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            Result.failure(failure)
                        }
                    }
                }
                ReviewPaymentRequest(model, parsed, onDismiss = { reviewingLink = false }, onUse = use@{ request ->
                    if (!reviewingLink || model.busy || model.pendingPaymentLink != pendingLink ||
                        model.profile !== reviewedProfile || model.account !== reviewedAccount) return@use
                    val ckbToken = request.token?.option?.id?.takeIf { id ->
                        request.chain == RecipientChain.CKB && model.ckbPaymentTokens.any { it.id == id }
                    }
                    val scope = model.startPaymentDraft(request.chain, ckbToken, request.newDraft(), PaymentDraftOrigin.REQUEST,
                        assetKind = PaymentAssetKind.TOKEN.takeIf { ckbToken != null })
                    if (scope != null) {
                        val returnTo = if (route == View.SEND) View.PAYMENT_DRAFTS else route
                        model.showReceipt(null)
                        openSavedPayment(scope, returnTo)
                        model.clearPaymentLink()
                        reviewingLink = false
                    }
                }, newDraft = true, retry = { attempt++ },
                    networkSettings = if (!model.busy) ({
                        networkSettingsReturn = route.takeUnless { it == View.NETWORK_SETTINGS } ?: networkSettingsReturn ?: View.SETTINGS
                        requestNetworkLink = pendingLink
                        reviewingLink = false
                        route = View.NETWORK_SETTINGS
                    }) else null)
            }
        }
        if (model.unlocked && accountPicker) AccountPicker(model, accountPickerFromActivity, accountPickerMode, wallets = {
            accountPicker = false
            model.dismissError()
            walletLibraryFrom = when (route) {
                View.SETTINGS, View.MANAGE_ACCOUNTS, View.ACTIVITY, View.ACTIVITY_DETAIL, View.ASSET_ACTIVITY, View.PENDING_ACTIVITY -> route
                else -> View.ASSETS
            }
            route = View.WALLETS
        }) { accountPicker = false }
    }
}

@Composable
private fun WalletNavigationLayout(modifier: Modifier, wide: Boolean, route: View, tabs: List<Pair<View, String>>,
    select: (View) -> Unit, peerRequestCount: Int = 0, content: @Composable ColumnScope.() -> Unit) {
    val locale = walletLocale()
    val formattedCount = remember(peerRequestCount, locale) { NumberFormat.getIntegerInstance(locale).format(peerRequestCount) }
    val peerRequestDescription = if (peerRequestCount > 0) {
        pluralStringResource(R.plurals.peer_pending_requests, peerRequestCount, formattedCount)
    } else null
    Row(modifier) {
        if (wide && tabs.isNotEmpty()) {
            val colors = MaterialTheme.colorScheme
            Column(Modifier.width(84.dp).fillMaxHeight().testTag("wallet-navigation-rail").selectableGroup()
                .verticalScroll(rememberScrollState()).padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                for ((tab, label) in tabs) NavigationRailItem(
                    selected = route == tab, onClick = { select(tab) },
                    modifier = Modifier.fillMaxWidth().testTag("wallet-tab-${tab.name.lowercase()}").semantics {
                        if (tab == View.SETTINGS && peerRequestDescription != null) stateDescription = peerRequestDescription
                    },
                    icon = { WalletTabIcon(tab, route == tab, peerRequestCount, formattedCount) },
                    label = { Text(label, Modifier.padding(horizontal = 4.dp), textAlign = TextAlign.Center, maxLines = 2,
                        color = if (route == tab) colors.onSurface else colors.onSurfaceVariant) },
                    colors = NavigationRailItemDefaults.colors(indicatorColor = Color.Transparent,
                        selectedIconColor = colors.primary, selectedTextColor = colors.onSurface,
                        unselectedIconColor = colors.onSurfaceVariant, unselectedTextColor = colors.onSurfaceVariant),
                )
            }
            VerticalDivider(color = colors.outlineVariant)
        }
        Column(Modifier.weight(1f).fillMaxHeight()) {
            content()
            if (!wide && tabs.isNotEmpty()) WalletTabs(route, tabs, select, peerRequestCount, formattedCount, peerRequestDescription)
        }
    }
}

@Composable
private fun WalletTabs(route: View, tabs: List<Pair<View, String>>, select: (View) -> Unit,
    peerRequestCount: Int, formattedCount: String, peerRequestDescription: String?) {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    val colors = MaterialTheme.colorScheme
    NavigationBar(containerColor = MaterialTheme.colorScheme.background, windowInsets = WindowInsets(0, 0, 0, 0)) {
        for ((tab, label) in tabs) NavigationBarItem(
            selected = route == tab, onClick = { select(tab) },
            modifier = Modifier.testTag("wallet-tab-${tab.name.lowercase()}").semantics {
                if (tab == View.SETTINGS && peerRequestDescription != null) stateDescription = peerRequestDescription
            },
            icon = { WalletTabIcon(tab, route == tab, peerRequestCount, formattedCount) },
            label = { Text(label, maxLines = 1, color = if (route == tab) colors.primary else colors.onSurfaceVariant) },
            colors = NavigationBarItemDefaults.colors(indicatorColor = Color.Transparent, selectedIconColor = MaterialTheme.colorScheme.primary,
                selectedTextColor = MaterialTheme.colorScheme.primary, unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant, unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant),
        )
    }
}

@Composable
private fun WalletTabIcon(tab: View, selected: Boolean, peerRequestCount: Int, count: String) {
    val icon = when (tab) {
        View.ASSETS -> R.drawable.stemkey_ic_wallet
        View.ACTIVITY -> R.drawable.stemkey_ic_list_bullets
        else -> R.drawable.stemkey_ic_gear_six
    }
    val scheme = MaterialTheme.colorScheme
    val ink = if (selected) scheme.primary else scheme.onSurfaceVariant
    val indicator = if (selected) walletTabIndicator() else null
    Box(Modifier.size(24.dp).drawBehind {
        if (indicator != null) {
            val width = (8f + 6f * indicator.value).dp.toPx()
            drawRoundRect(ink, topLeft = Offset(center.x - width / 2, -4.dp.toPx()),
                size = androidx.compose.ui.geometry.Size(width, 2.dp.toPx()),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(1.dp.toPx()))
        }
    }) {
        if (tab != View.SETTINGS || peerRequestCount == 0) WalletGlyph(icon, 24.dp, color = ink)
        else BadgedBox(badge = {
            Badge(Modifier.clearAndSetSemantics {}, containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary) {
                Text(if (peerRequestCount > 99) stringResource(R.string.peer_badge_limit) else count)
            }
        }) { WalletGlyph(icon, 24.dp, color = ink) }
    }
}

@Composable
private fun WatchedWallet(model: WalletModel, session: WatchSession, showWallets: Boolean, closeWallets: () -> Unit,
    openAccounts: (Boolean) -> Unit, leave: () -> Unit) {
    val entry = session.entry
    var route by rememberSaveable(entry.key) { mutableStateOf(if (session.openActivity) View.ACTIVITY else View.ASSETS) }
    var receiveTokenId by rememberSaveable(entry.key) { mutableStateOf<String?>(null) }
    var artworkContent by remember(session) { mutableStateOf<Pair<CollectibleContent, String>?>(null) }
    val scroll = key(entry.key) { rememberLazyListState() }
    val assetScroll = key(entry.key) { rememberLazyListState() }
    val history = model.watchedActivityBrowser
    val assetSearch by remember(model, session) { derivedStateOf { model.watchedActivityAssetSearch(session) } }
    val portfolio = rememberWatchPortfolio(model, session)
    val expanded = expandedWalletLayout()
    val activityRoute = route == View.ACTIVITY || route == View.ACTIVITY_DETAIL
    fun closeDetails() {
        history.detail = null
        route = View.ACTIVITY
    }
    fun openReceive(token: String?) {
        receiveTokenId = token
        route = View.RECEIVE
    }
    BackHandler(enabled = !model.busy) {
        when {
            showWallets -> closeWallets()
            artworkContent != null -> artworkContent = null
            route == View.ACTIVITY_DETAIL -> closeDetails()
            route in setOf(View.RECEIVE, View.ACTIVITY, View.STAKE) -> route = View.ASSETS
            else -> leave()
        }
    }
    if (showWallets) {
        Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
            WalletLibraryPage(model, Modifier.widthIn(max = 720.dp).fillMaxWidth(),
                backLabel = stringResource(if (activityRoute) R.string.back_activity else R.string.back_assets),
                back = closeWallets)
        }
        return
    }
    val tabs = if (artworkContent == null && (route == View.ASSETS || route == View.ACTIVITY || activityRoute && expanded)) {
        listOf(View.ASSETS to stringResource(R.string.assets), View.ACTIVITY to stringResource(R.string.activity))
    } else emptyList()
    fun selectTab(destination: View) {
        if (destination == View.ASSETS) history.detail = null
        if (destination == View.ASSETS || !activityRoute) route = destination
    }
    WalletNavigationLayout(Modifier.fillMaxSize().safeDrawingPadding().imePadding().testTag("read-only-wallet"),
        expanded, if (activityRoute) View.ACTIVITY else route, tabs, ::selectTab) {
        if (route == View.ASSETS || activityRoute) {
            AccountToolbarLayout(expanded) {
                ToolbarAccount(entry.name, !model.busy, Modifier.weight(1f)) { openAccounts(activityRoute) }
                Text(stringResource(R.string.read_only), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelLarge)
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth().walletPageEntrance(route.entranceKey().takeIf { artworkContent == null }),
            contentAlignment = Alignment.TopCenter) {
            val width = Modifier.widthIn(max = 720.dp).fillMaxWidth()
            val content = artworkContent
            if (content != null) CollectibleContentActivity(model, content.first, content.second,
                width.walletDetailEntrance(content.first.typeHash),
                backLabel = stringResource(R.string.back_assets), session = session) { artworkContent = null }
            else when (route) {
                View.RECEIVE -> Receive(entry.chain, entry.address, session.profile, entry.name, width,
                    model.explorers(session.profile), session.ckbPaymentTokens, receiveTokenId,
                    selectCkbToken = { receiveTokenId = it }, readOnly = true) { route = View.ASSETS }
                View.STAKE -> WatchStakeScreen(model, session, width) { route = View.ASSETS }
                View.ACTIVITY, View.ACTIVITY_DETAIL -> {
                    val selected = history.detail
                    ActivityWorkspace(expanded, selected != null, width,
                        detailMotionKey = selected?.let { ActivityListItem.Chain(it.row).key }, timeline = { pane ->
                        AccountActivity(history, pane, scroll, connected = true, multipleAccounts = false, local = emptyList(),
                            loader = { _, _, previous, asset -> model.watchedHistory(session, previous, asset) },
                            fixedChain = entry.activityChain, assetSearch = assetSearch, readOnly = true,
                            selectedKey = selected?.let { ActivityListItem.Chain(it.row).key }.takeIf { expanded },
                            recheckBalance = { portfolio.load { model.watchedPortfolio(session) } }) {
                            history.detail = ActivitySelection(it, history.assetFilter?.asset, allAccounts = false)
                            route = View.ACTIVITY_DETAIL
                        }
                    }, detail = { pane ->
                        if (selected != null) key(selected.row.chain, selected.row.effect.id) {
                            WalletIndexedActivityDetail(model, selected, pane, embedded = expanded, session = session, back = ::closeDetails)
                        }
                    })
                    if (route == View.ACTIVITY_DETAIL && selected == null) LaunchedEffect(session) { closeDetails() }
                }
                else -> WatchAssets(entry, portfolio, assetScroll, width, openActivity = { asset ->
                    history.detail = null
                    history.direction = ActivityDirection.ANY
                    history.showSearch = false
                    history.filterAsset(asset)
                    scroll.requestScrollToItem(0)
                    route = View.ACTIVITY
                }, openContent = { identity, title -> artworkContent = identity to title },
                    openStake = if (session.hasStake) ({ route = View.STAKE }) else null,
                    receiveCkbToken = ::openReceive) { openReceive(null) }
            }
        }
    }
}

@Composable
private fun WalletBrandMark(size: Dp) {
    Icon(painterResource(R.drawable.ic_wallet), contentDescription = null, modifier = Modifier.size(size),
        tint = if (LocalDarkWallet.current) Color(0xFFB8D0F8) else Color(0xFF285097))
}

@Composable
internal fun ChainMark(chain: RecipientChain, size: Dp = 22.dp) {
    if (chain == RecipientChain.STEM) WalletBrandMark(size)
    else Icon(painterResource(R.drawable.ic_nervos), contentDescription = null, modifier = Modifier.size(size),
        tint = if (LocalDarkWallet.current) Color.White else Color.Black)
}

@Composable
private fun WalletWordmark(modifier: Modifier = Modifier) {
    Text(stringResource(R.string.wallet_app_name), modifier,
        style = MaterialTheme.typography.titleLarge.copy(lineHeight = 24.sp, letterSpacing = (-0.3f).sp),
        maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun AccountToolbarLayout(wide: Boolean, content: @Composable RowScope.() -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Row(Modifier.widthIn(max = if (wide) 1360.dp else 720.dp).fillMaxWidth()
            .padding(horizontal = PageGutter).heightIn(min = 48.dp).testTag("wallet-account-toolbar"),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
private fun ToolbarAccount(name: String, enabled: Boolean, modifier: Modifier, open: () -> Unit) {
    val label = stringResource(R.string.choose_account)
    Box(modifier, contentAlignment = Alignment.CenterStart) {
        Row(Modifier.heightIn(min = 48.dp).testTag("wallet-account-picker").clip(ControlShape)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = label, onClick = open)
            .padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleLarge,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            WalletGlyph(R.drawable.stemkey_ic_caret_down, 16.dp, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WalletToolbar(accountName: String, network: String?, status: NetworkStatus, enabled: Boolean, wide: Boolean,
    accounts: () -> Unit, networkSettings: () -> Unit) {
    var networkOpen by rememberSaveable { mutableStateOf(false) }
    val description = stringResource(status.label)
    val networkLabel = stringResource(R.string.network)
    AccountToolbarLayout(wide) {
        ToolbarAccount(accountName, enabled, Modifier.weight(1f), accounts)
        WalletTextButton(onClick = { if (network == null) networkSettings() else networkOpen = true }, enabled = enabled,
            modifier = Modifier.testTag("wallet-network-menu").semantics { stateDescription = description },
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)) {
            NetworkIndicator(status)
            Text(networkLabel, Modifier.padding(horizontal = 5.dp), maxLines = 1)
            if (network != null) WalletGlyph(R.drawable.stemkey_ic_caret_down, 14.dp)
        }
    }
    if (networkOpen && network != null) {
        ModalBottomSheet(onDismissRequest = { networkOpen = false },
            modifier = Modifier.testTag("wallet-network-sheet"), containerColor = MaterialTheme.colorScheme.surface,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = PageGutter, end = PageGutter, bottom = 12.dp)) {
                Row(Modifier.padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    NetworkIndicator(status)
                    Column(Modifier.weight(1f)) {
                        Text(network, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                        Text(description, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                PreferenceRow(stringResource(R.string.network_settings),
                    enabled = enabled, tag = "wallet-network-sheet-settings", icon = R.drawable.stemkey_ic_gear_six) {
                    networkOpen = false
                    networkSettings()
                }
            }
        }
    }
}

@Composable
private fun NetworkIndicator(status: NetworkStatus) {
    val colors = MaterialTheme.colorScheme
    when (status) {
        NetworkStatus.CONNECTED -> Box(Modifier.size(7.dp).background(colors.tertiary, CircleShape))
        NetworkStatus.CONNECTING -> WalletGlyph(R.drawable.stemkey_ic_spinner_gap, 16.dp, color = colors.primary)
        NetworkStatus.NEEDS_ATTENTION -> WalletGlyph(R.drawable.stemkey_ic_warning, 16.dp, color = colors.error)
        NetworkStatus.OFFLINE -> WalletGlyph(R.drawable.stemkey_ic_wifi_slash, 16.dp, color = colors.onSurfaceVariant)
    }
}

@Composable
internal fun Page(modifier: Modifier, footer: (@Composable () -> Unit)? = null, compact: Boolean = false,
    scrollState: ScrollState = rememberScrollState(),
    content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxHeight()) {
        Column(Modifier.weight(1f).verticalScroll(scrollState).padding(horizontal = PageGutter, vertical = if (compact) 4.dp else 8.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else SectionGap), content = content)
        if (footer != null) Box(Modifier.fillMaxWidth().padding(horizontal = PageGutter, vertical = 8.dp)) { footer() }
    }
}

@Composable
internal fun Heading(title: String, subtitle: String? = null, compact: Boolean = false) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, Modifier.semantics { heading() },
            style = if (compact) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.headlineMedium)
        if (subtitle != null) Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun UpLink(label: String, enabled: Boolean = true, action: () -> Unit) {
    val focus = LocalFocusManager.current
    val backAction = stringResource(R.string.back)
    val description = if (label == backAction) backAction else stringResource(R.string.back_to_destination, label)
    WalletTextButton(
        onClick = { focus.clearFocus(); action() }, enabled = enabled,
        modifier = Modifier.testTag("wallet-up-link").semantics {
            contentDescription = description
            onClick(label = backAction, action = null)
        },
        contentPadding = PaddingValues(start = 0.dp, end = 12.dp),
        icon = R.drawable.stemkey_ic_arrow_left,
    ) {
        Text(label)
    }
}

@Composable
internal fun PageHeading(title: String, subtitle: String? = null, backLabel: String, enabled: Boolean = true, back: () -> Unit) {
    Column {
        UpLink(backLabel, enabled, back)
        Heading(title, subtitle)
    }
}

@Composable
internal fun Primary(label: String, enabled: Boolean = true, action: () -> Unit) = Primary(label, enabled, null, action)

@Composable
internal fun Primary(label: String, enabled: Boolean = true, icon: Int?, action: () -> Unit) {
    WalletPrimaryButton(label, action, modifier = Modifier.fillMaxWidth(), enabled = enabled, icon = icon)
}

@Composable
internal fun Secondary(label: String, enabled: Boolean = true, action: () -> Unit) = Secondary(label, enabled, null, action)

@Composable
internal fun Secondary(label: String, enabled: Boolean = true, icon: Int?, action: () -> Unit) {
    WalletSecondaryButton(action, modifier = Modifier.fillMaxWidth(), enabled = enabled, icon = icon) {
        Text(label, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun Field(label: String, value: String, onChange: (String) -> Unit,
    lines: Int = 1, type: KeyboardType = KeyboardType.Text, identifier: Boolean = false, modifier: Modifier = Modifier,
    autoCorrect: Boolean = !identifier, onSearch: (() -> Unit)? = null, isError: Boolean = false, leadingIcon: Int? = null,
    enabled: Boolean = true, placeholder: String? = null, clearSearch: (() -> Unit)? = null, onDone: (() -> Unit)? = null,
    supportingText: String? = null) {
    val fieldModifier = if (isError && supportingText != null) modifier.semantics { error(supportingText) } else modifier
    OutlinedTextField(value, onChange, fieldModifier.fillMaxWidth().testTag("wallet-field:$label"), label = { Text(label) },
        leadingIcon = leadingIcon?.let { icon -> { WalletGlyph(icon, 18.dp, color = MaterialTheme.colorScheme.onSurfaceVariant) } },
        trailingIcon = clearSearch?.takeIf { value.isNotEmpty() }?.let { clear ->
            {
                val clearLabel = stringResource(R.string.clear_search)
                WalletIconButton(clear, Modifier.semantics { contentDescription = clearLabel }, enabled) {
                    WalletGlyph(R.drawable.stemkey_ic_x)
                }
            }
        },
        placeholder = placeholder?.let { hint -> { Text(hint, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
        supportingText = supportingText?.let { hint -> { Text(hint, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) } },
        shape = ControlShape, enabled = enabled, isError = isError, singleLine = lines == 1, minLines = lines,
        maxLines = if (identifier) maxOf(lines, 6) else 7,
        textStyle = if (identifier) MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
            else MaterialTheme.typography.bodyLarge,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = autoCorrect,
            imeAction = when {
                onSearch != null -> ImeAction.Search
                onDone != null -> ImeAction.Done
                else -> ImeAction.Default
            },
            keyboardType = if (identifier) KeyboardType.Ascii else type),
        keyboardActions = when {
            onSearch != null -> KeyboardActions(onSearch = { onSearch() })
            onDone != null -> KeyboardActions(onDone = { onDone() })
            else -> KeyboardActions.Default
        })
}

@Composable
internal fun Alert(text: String?) {
    if (text == null) return
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().background(colors.errorContainer, RoundedCornerShape(12.dp)).padding(12.dp)
        .semantics { liveRegion = LiveRegionMode.Polite }, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        WalletGlyph(R.drawable.stemkey_ic_x_circle, 18.dp, color = colors.error)
        Text(localizedWalletError(text), color = colors.error)
    }
}

@Composable
internal fun rememberWalletFile(maxBytes: Int, onLoad: (String) -> Unit, onError: (String?) -> Unit): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try {
                val raw = withContext(Dispatchers.IO) {
                    val input = context.contentResolver.openInputStream(uri) ?: error("Couldn't open the file.")
                    input.use {
                        val sink = java.io.ByteArrayOutputStream()
                        val chunk = ByteArray(4096)
                        while (true) {
                            val count = it.read(chunk)
                            if (count < 0) break
                            require(sink.size() + count <= maxBytes) { "This file is too large." }
                            sink.write(chunk, 0, count)
                        }
                        sink.toString("UTF-8").trim().also { text -> require(text.isNotEmpty()) { "This file is empty." } }
                    }
                }
                onError(null)
                onLoad(raw)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                onError(failure.message ?: "Couldn't read the file.")
            }
        }
    }
    return { picker.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
}

@Composable
private fun Gate(model: WalletModel) {
    val host = LocalContext.current as? android.app.Activity
    val enrollment = !model.exists || model.addingWallet
    var mode by rememberSaveable(enrollment) { mutableStateOf(if (model.restoringWallet) "restore" else "welcome") }
    var managing by rememberSaveable(enrollment) { mutableStateOf(false) }
    var name by remember(enrollment) { mutableStateOf("") }
    val password = rememberPasswordInput(enrollment)
    val confirm = rememberPasswordInput(enrollment)
    val focus = LocalFocusManager.current
    var savedPhrase by remember(enrollment) { mutableStateOf(false) }
    val generated = model.recovery
    val gateWidth = Modifier.widthIn(max = 480.dp).fillMaxWidth()
    val insets = Modifier.fillMaxSize().safeDrawingPadding().imePadding()
    if (managing && !enrollment) {
        val back = { managing = false; model.dismissError() }
        BackHandler(enabled = !model.busy, onBack = back)
        Box(insets, contentAlignment = Alignment.Center) {
            WalletLibraryPage(model, gateWidth, backLabel = stringResource(R.string.back_unlock), back = back)
        }
        return
    }
    if (enrollment && mode in setOf("backup", "phrase", "receive-device", "google-backup")) {
        val back = {
            model.resetBackup()
            model.resetTransferReview()
            model.dismissError()
            mode = "restore"
        }
        BackHandler(enabled = !model.busy, onBack = back)
        Box(insets, contentAlignment = Alignment.Center) {
            when (mode) {
                "backup" -> OpenBackup(model, gateWidth, checkWallet = false, nameWallet = model.addingWallet, back = back)
                "phrase" -> RestoreWalletPhrasePage(model, gateWidth, nameWallet = model.addingWallet, back = back)
                "google-backup" -> OpenGoogleBackup(model, gateWidth, checkWallet = false, nameWallet = model.addingWallet, back = back)
                else -> ReceiveDeviceTransfer(model, TransferKind.WALLET, gateWidth, nameWallet = model.addingWallet, back = back)
            }
        }
        return
    }
    val backFromGate = {
        val leavingRestore = mode == "restore" && model.restoringWallet
        model.discardRecovery()
        model.dismissError()
        mode = "welcome"
        password.clearText()
        confirm.clearText()
        savedPhrase = false
        if (leavingRestore) model.cancelWalletAdd()
    }
    BackHandler(enabled = enrollment && (model.addingWallet || mode != "welcome" || generated != null) && !model.busy) {
        if (mode != "welcome" || generated != null) backFromGate() else model.cancelWalletAdd()
    }
    val canUnlock = !model.busy && password.text.isNotEmpty()
    val canSave = !model.busy && generated != null && savedPhrase && passwordsReady(password, confirm)
    val unlock: () -> Unit = {
        if (canUnlock) {
            focus.clearFocus()
            model.unlock(password.text.toString())
        }
    }
    val save: () -> Unit = {
        if (canSave && generated != null) {
            focus.clearFocus()
            model.create(generated, password.text.toString(), confirm.text.toString(), name.takeIf { it.isNotBlank() }, savedPhrase)
        }
    }
    val wrongPassword = model.error?.takeIf { !enrollment && it == WRONG_WALLET_PASSWORD }
    Box(insets, contentAlignment = Alignment.Center) {
        Page(gateWidth, footer = {
            when {
                !enrollment -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Primary(if (model.busy) stringResource(R.string.unlocking) else stringResource(R.string.unlock),
                        canUnlock, R.drawable.stemkey_ic_lock_simple_open, unlock)
                    if (model.biometricEnabled && host is FragmentActivity) Secondary(stringResource(R.string.use_biometric), !model.busy, R.drawable.stemkey_ic_fingerprint) {
                        model.unlockBiometric(host)
                    }
                    if (model.passkeyEnabled && host != null) Secondary(stringResource(R.string.use_passkey), !model.busy, R.drawable.stemkey_ic_key) { model.unlockPasskey(host) }
                }
                generated != null -> Primary(stringResource(if (model.busy) R.string.saving else R.string.save_wallet), canSave, action = save)
                mode == "restore" -> Unit
                else -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Primary(if (model.busy) stringResource(R.string.creating) else stringResource(R.string.create_wallet), !model.busy, R.drawable.stemkey_ic_plus, model::generate)
                    Secondary(stringResource(R.string.restore_wallet), !model.busy, R.drawable.stemkey_ic_archive) { mode = "restore" }
                    if (model.addingWallet) Secondary(stringResource(R.string.cancel), !model.busy, model::cancelWalletAdd)
                }
            }
        }) {
            val pending = listOfNotNull(
                (if (model.exists) R.string.request_payment_pending else R.string.request_payment_waiting).takeIf { model.pendingPaymentLink != null },
                (if (model.exists) R.string.app_link_pending else R.string.app_link_waiting).takeIf { model.pendingAppLink != null },
                (if (model.exists) R.string.message_link_pending else R.string.message_link_waiting).takeIf { model.pendingMessageLink != null },
                (if (model.exists) R.string.contract_link_pending else R.string.contract_link_waiting).takeIf { model.pendingContractLink != null },
                (if (model.exists) R.string.space_link_pending else R.string.space_link_waiting).takeIf { model.pendingSpaceLink != null },
            )
            val notice = when {
                pending.size > 1 -> stringResource(if (model.exists) R.string.wallet_pending_requests_unlock else R.string.wallet_pending_requests_connect)
                else -> pending.singleOrNull()?.let { stringResource(it) }
            }
            if (notice != null) Text(notice, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                LanguageEntry(!model.busy, compact = true)
            }
            val welcome = enrollment && mode == "welcome" && generated == null
            Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (welcome && !model.addingWallet) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        WalletBrandMark(46.dp)
                        WalletWordmark(Modifier.semantics { heading() })
                    }
                    Text(stringResource(R.string.wallet_scope_hint), color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium)
                } else {
                    WalletBrandMark(40.dp)
                    Heading(when {
                        !enrollment -> stringResource(R.string.unlock_wallet)
                        generated != null -> stringResource(R.string.save_recovery_heading)
                        mode == "restore" -> stringResource(R.string.restore_wallet)
                        else -> stringResource(R.string.add_wallet)
                    }, when {
                        !enrollment -> model.walletLibrary.current?.displayName()
                        generated != null -> stringResource(R.string.save_recovery_hint)
                        mode == "restore" && model.addingWallet -> stringResource(R.string.restore_adds_wallet)
                        else -> null
                    })
                }
            }
            if (!enrollment) model.passwordChangeOutcome?.let { outcome ->
                val message = when (outcome) {
                    PasswordChangeOutcome.UPDATED -> R.string.password_changed_unlock
                    PasswordChangeOutcome.INTERRUPTED -> R.string.password_interrupted_unlock
                }
                Text(stringResource(message), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            if (!welcome) {
                if (generated != null) {
                    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface, Tile).padding(CardInsets),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        generated.split(" ").chunked(3).forEachIndexed { row, entries ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                entries.forEachIndexed { col, word ->
                                    Text("${row * 3 + col + 1}  $word", Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurface)
                                }
                            }
                        }
                    }
                    RecoveryConfirmation(stringResource(R.string.saved_recovery), savedPhrase, !model.busy) { savedPhrase = it }
                }
                if (enrollment && mode == "restore") {
                    WalletRestoreMethods(!model.busy, file = {
                        model.dismissError()
                        mode = "backup"
                    }, phrase = {
                        model.dismissError()
                        mode = "phrase"
                    }, drive = {
                        model.resetBackup()
                        model.dismissError()
                        mode = "google-backup"
                    }, device = {
                        model.resetTransferReview()
                        model.dismissError()
                        mode = "receive-device"
                    })
                }
                if (enrollment && generated != null) {
                    if (model.addingWallet) Field(stringResource(R.string.wallet_name), name, { name = it.take(64) })
                    NewWalletPasswordFields(password, confirm, stringResource(R.string.password_min), stringResource(R.string.confirm_password),
                        enabled = !model.busy, onDone = save, onEdit = model::dismissError)
                }
                if (enrollment) {
                    WalletTextButton(enabled = !model.busy, onClick = backFromGate) {
                        Text(stringResource(R.string.back))
                    }
                } else {
                    PasswordField(stringResource(R.string.password), password, enabled = !model.busy,
                        error = wrongPassword, onDone = unlock, onEdit = model::dismissError)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        WalletTextButton(enabled = !model.busy, icon = R.drawable.stemkey_ic_wallet, onClick = {
                            password.clearText()
                            model.dismissError()
                            managing = true
                        }) { Text(stringResource(R.string.wallets)) }
                        if (model.walletLibrary.canAdd) {
                            WalletTextButton(enabled = !model.busy, icon = R.drawable.stemkey_ic_archive, onClick = {
                                focus.clearFocus()
                                password.clearText()
                                model.beginWalletRestore()
                            }) { Text(stringResource(R.string.restore_wallet)) }
                        }
                    }
                }
            }
            Alert(model.error.takeUnless { it == wrongPassword })
        }
    }
}

@Composable
private fun Assets(model: WalletModel, modifier: Modifier, browsingDetail: Boolean, send: () -> Unit, receive: () -> Unit,
    swap: () -> Unit, setup: () -> Unit, stake: () -> Unit, markets: () -> Unit,
    library: @Composable (Boolean, (Boolean) -> Unit) -> Unit, manageCells: (RecipientChain?) -> Unit,
    bridge: () -> Unit, pendingActivity: () -> Unit, backups: () -> Unit, drafts: () -> Unit) {
    var details by rememberSaveable(model.profile, model.accounts.selectedIndex) { mutableStateOf<RecipientChain?>(null) }
    val colors = MaterialTheme.colorScheme
    val available = model.account != null && !model.busy
    val hasSendBalance = model.stemBalance != null || model.ckbBalance != null
    val bothBalancesUnavailable = listOf(model.stemStatus, model.ckbStatus).all { it != null && it != NODE_CATCHING_UP }
    val sharedBalanceError = model.account != null && model.profile != null && !hasSendBalance && bothBalancesUnavailable
    val canBrowse = model.account != null || model.tokens.isNotEmpty() || model.spores.isNotEmpty() ||
        model.profile?.has("capped_token") == true || model.profile?.has("collectible") == true
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    val searching = canBrowse && searchOpen
    val overviewScroll = rememberScrollState()
    val searchScroll = rememberScrollState()
    val browseScroll = rememberScrollState()
    val overview = !searching && !browsingDetail
    val coroutine = rememberCoroutineScope()
    val scroll = when {
        browsingDetail -> browseScroll
        searching -> searchScroll
        else -> overviewScroll
    }
    Page(modifier, compact = browsingDetail, scrollState = scroll) {
        if (overview) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                key(model.profile, model.accounts.selectedIndex) {
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val paired = maxWidth >= 310.dp && LocalDensity.current.fontScale <= 1.2f
                        val stem: @Composable () -> Unit = {
                            AssetBalanceRow(RecipientChain.STEM, model.stemBalance, model.stemStatus, model.account != null, sharedBalanceError) {
                                details = RecipientChain.STEM
                            }
                        }
                        val ckb: @Composable () -> Unit = {
                            AssetBalanceRow(RecipientChain.CKB, model.ckbBalance, model.ckbStatus, model.account != null, sharedBalanceError) {
                                details = RecipientChain.CKB
                            }
                        }
                        if (paired) {
                            Row(Modifier.fillMaxWidth().drawBehind {
                                drawLine(colors.outlineVariant, Offset(center.x, 0f), Offset(center.x, size.height), 1.dp.toPx())
                            }) {
                                Box(Modifier.weight(1f).padding(end = 10.dp)) { stem() }
                                Box(Modifier.weight(1f).padding(start = 10.dp)) { ckb() }
                            }
                        } else Column {
                            stem()
                            HorizontalDivider(color = colors.outlineVariant)
                            ckb()
                        }
                    }
                }
                HorizontalDivider(color = colors.outlineVariant)
            }
            Row(Modifier.fillMaxWidth().testTag("asset-home-actions"), horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                WalletPrimaryButton(stringResource(R.string.send), send, Modifier.weight(1f).testTag("wallet-send"),
                    available && hasSendBalance, icon = R.drawable.stemkey_ic_arrow_up_right)
                AssetHomeAction(stringResource(R.string.receive), R.drawable.stemkey_ic_arrow_down_left,
                    Modifier.weight(1f).testTag("wallet-receive"), available, receive)
                if (model.profile?.has("intent_lock") == true && model.account != null) {
                    AssetHomeAction(stringResource(R.string.asset_swap_action), R.drawable.stemkey_ic_arrows_left_right,
                        Modifier.weight(1f).testTag("wallet-open-swap"), available, swap)
                }
            }
            if (model.account != null && model.profile != null && !hasSendBalance) {
                val status = stringResource(if (bothBalancesUnavailable) R.string.balance_overview_unavailable else R.string.balance_checking)
                if (bothBalancesUnavailable) {
                    WalletTextButton(onClick = setup, enabled = !model.busy, icon = R.drawable.stemkey_ic_wifi_slash,
                        modifier = Modifier.fillMaxWidth().testTag("wallet-send-balance-status")) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(status, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                            Text(stringResource(R.string.node_check_connection))
                        }
                    }
                } else {
                    Text(status, Modifier.testTag("wallet-send-balance-status").semantics { liveRegion = LiveRegionMode.Polite },
                        color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
            val pending = model.activeReceipts().filter(Receipt::pending)
            if (pending.size == 1) {
                PendingReceiptRow(pending.single(), enabled = !model.busy) { model.openPendingReceipt(pending.single().id) }
            } else if (pending.isNotEmpty()) {
                PendingActivityRow(pending, enabled = !model.busy, open = pendingActivity)
            }
            val draftCount = model.activePaymentDrafts().size
            if (draftCount > 0 || model.paymentDraftStorageIssue) PreferenceRow(stringResource(R.string.payment_drafts),
                draftCount.takeIf { it > 0 }?.let { NumberFormat.getIntegerInstance(walletLocale()).format(it) },
                enabled = !model.busy, tag = "wallet-payment-drafts", icon = R.drawable.stemkey_ic_pencil_simple, action = drafts)
            if (model.profile == null) {
                Text(stringResource(R.string.assets_connect_hint), color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
                PreferenceRow(stringResource(R.string.connect_networks), icon = R.drawable.stemkey_ic_tree_structure,
                    enabled = !model.busy, action = setup)
            }
        }
        if (canBrowse) library(searching) { open ->
            searchOpen = open
            if (open) coroutine.launch {
                searchScroll.scrollTo(0)
                if (browsingDetail) browseScroll.scrollTo(0)
            }
        }
        if (overview) {
            RecoveryReminder(model, backups)
            DetailsDisclosure(stringResource(R.string.asset_management)) {
                PreferenceRow(stringResource(R.string.bridge), icon = R.drawable.stemkey_ic_arrows_left_right, enabled = !model.busy, action = bridge)
                if (model.account != null) PreferenceRow(stringResource(R.string.manage_cells), icon = R.drawable.stemkey_ic_cube, enabled = !model.busy) { manageCells(null) }
                if (model.profile?.optJSONObject("staking") != null) PreferenceRow(stringResource(R.string.ckb_staking), icon = R.drawable.stemkey_ic_coins, action = stake)
                if (model.markets.isNotEmpty()) PreferenceRow(stringResource(R.string.stem_markets), icon = R.drawable.stemkey_ic_chart_line_up, action = markets)
            }
        }
    }
    details?.takeIf { model.account != null }?.let { chain ->
        val openStake = if (chain == RecipientChain.CKB && model.profile?.optJSONObject("staking") != null) {
            { details = null; stake() }
        } else null
        BalanceDetailsScreen(model, chain, manage = {
            details = null
            manageCells(chain)
        }, stake = openStake) { details = null }
    }
}

@Composable
private fun AssetHomeAction(label: String, icon: Int, modifier: Modifier, enabled: Boolean, action: () -> Unit) {
    WalletSecondaryButton(action, modifier, enabled, icon = icon) {
        Text(label, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AdvancedPaymentChainPicker(model: WalletModel, dismiss: () -> Unit, select: (RecipientChain) -> Unit) {
    val title = stringResource(R.string.choose_send_chain)
    val colors = MaterialTheme.colorScheme
    val formatter = capacityNumberFormat(walletLocale())
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = colors.surface,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().testTag("wallet-transfer-chain")
            .padding(start = PageGutter, end = PageGutter, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Heading(title, compact = true)
            for (chain in listOf(RecipientChain.STEM, RecipientChain.CKB)) {
                val (balance, status) = if (chain == RecipientChain.STEM) model.stemBalance to model.stemStatus
                    else model.ckbBalance to model.ckbStatus
                val enabled = !model.busy && model.account != null && balance != null
                Row(Modifier.fillMaxWidth().heightIn(min = ControlHeight).testTag("wallet-send-${chain.profileKey}")
                    .clickable(enabled = enabled, role = Role.Button) { select(chain) }
                    .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ChainMark(chain)
                    Column(Modifier.weight(1f)) {
                        Text(chain.label, style = MaterialTheme.typography.titleMedium)
                        val amount = balance?.let { "${formatter.format(it.shannons.toBigDecimal().movePointLeft(8))} CKB" }
                        val detail = when {
                            amount != null && status != null -> stringResource(R.string.transfer_last_balance, amount)
                            amount != null -> amount
                            status == null || status == NODE_CATCHING_UP -> stringResource(R.string.balance_checking)
                            else -> stringResource(R.string.balance_overview_unavailable)
                        }
                        Text(detail, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                    if (enabled) WalletGlyph(R.drawable.stemkey_ic_caret_right, 16.dp, color = colors.onSurfaceVariant)
                }
                HorizontalDivider(color = colors.outlineVariant)
            }
        }
    }
}

@Composable
private fun PendingActivityRow(receipts: List<Receipt>, enabled: Boolean, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val unconfirmed = receipts.count { it.phase == ReceiptPhase.READY }
    val action = stringResource(R.string.activity_open_pending)
    Column {
        Row(Modifier.fillMaxWidth().heightIn(min = ControlHeight).testTag("wallet-pending-activity")
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = action, onClick = open)
            .padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WalletGlyph(if (unconfirmed > 0) R.drawable.stemkey_ic_warning else R.drawable.stemkey_ic_clock,
                18.dp, color = if (unconfirmed > 0) colors.error else colors.onSurfaceVariant)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(pluralStringResource(R.plurals.activity_pending_count, receipts.size, receipts.size),
                    style = MaterialTheme.typography.titleSmall)
                if (unconfirmed > 0) Text(pluralStringResource(R.plurals.activity_unconfirmed_count, unconfirmed, unconfirmed),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            WalletGlyph(R.drawable.stemkey_ic_caret_right, 16.dp, color = colors.onSurfaceVariant)
        }
        HorizontalDivider(color = colors.outlineVariant)
    }
}

@Composable
private fun PendingActivity(model: WalletModel, modifier: Modifier, selectedKey: String?, back: () -> Unit, openActivity: () -> Unit) {
    val receipts by remember(model) {
        derivedStateOf { model.activeReceipts().filter(Receipt::pending) }
    }
    val entries = remember(receipts) {
        activityItems(receipts, emptyList(), null, ActivityDirection.ANY, null, allAccounts = false, preferIndexed = false)
    }
    val scroll = key(model.accounts.selectedIndex, model.profile) { rememberLazyListState() }
    ActivityTimeline(entries, modifier, scroll, stringResource(R.string.activity_no_pending),
        openReceipt = { if (!model.busy) model.openPendingReceipt(it.id) },
        back = back, selectedKey = selectedKey, pendingPage = true, controls = {
            WalletTextButton(onClick = openActivity, enabled = !model.busy, modifier = Modifier.testTag("activity-open"),
                icon = R.drawable.stemkey_ic_list_bullets) {
                Text(stringResource(R.string.activity_open))
            }
        })
}

@Composable
private fun PendingReceiptRow(receipt: Receipt, enabled: Boolean, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val chain = if (receipt.action.ckbSource) RecipientChain.CKB else RecipientChain.STEM
    val creation = receipt.creationKind()?.takeIf { receipt.certified == null && receipt.rejected == null }
    val actionLabel = stringResource(if (creation == null) R.string.receipt_view_status else R.string.asset_creation_status)
    Column {
        Row(Modifier.fillMaxWidth().heightIn(min = ControlHeight).testTag("wallet-pending-receipt")
            .clickable(enabled = enabled, onClickLabel = actionLabel, role = Role.Button, onClick = open)
            .padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WalletGlyph(receipt.phase.statusGlyph, 18.dp, color = receipt.phase.color())
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val status = if (receipt.phase == ReceiptPhase.ACCEPTED) stringResource(R.string.receipt_node_accepted)
                    else localizedPhase(receipt.phase)
                val title = creation?.let { receipt.creationAsset(it)?.optString("name")?.takeIf(String::isNotBlank) ?: stringResource(it.label) }
                Text(title ?: status, style = MaterialTheme.typography.titleSmall)
                val description = if (creation == null) "${chain.label} · ${receipt.amountLabel()}" else "$status · $actionLabel"
                Text(description, style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (creation == null && receipt.phase == ReceiptPhase.READY) Text(stringResource(R.string.receipt_submission_unknown_hint),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            WalletGlyph(R.drawable.stemkey_ic_caret_right, 16.dp, color = colors.onSurfaceVariant)
        }
        HorizontalDivider(color = colors.outlineVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AccountPicker(model: WalletModel, fromActivity: Boolean, mode: AccountPickerMode, wallets: () -> Unit, dismiss: () -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true,
        confirmValueChange = { it != SheetValue.Hidden || !model.busy })
    val suggestedName = stringResource(R.string.account_number, (model.accounts.entries.size + 1).toString())
    val initialName = when (mode) {
        AccountPickerMode.RENAME -> model.accounts.selected.displayName()
        AccountPickerMode.ADD -> suggestedName
        else -> ""
    }
    var editing by remember { mutableStateOf(mode == AccountPickerMode.RENAME || mode == AccountPickerMode.ADD) }
    var editIndex by remember { mutableStateOf(model.accounts.selectedIndex.takeIf { mode == AccountPickerMode.RENAME }) }
    var name by remember { mutableStateOf(initialName) }
    var saving by remember { mutableStateOf(false) }
    var openingTarget by remember { mutableStateOf<String?>(null) }
    var editingWatch by remember { mutableStateOf(mode == AccountPickerMode.ADD_READ_ONLY) }
    var watchEdit by remember { mutableStateOf<WatchAccount?>(null) }
    var removeWatch by remember { mutableStateOf<WatchAccount?>(null) }
    var query by remember { mutableStateOf("") }
    val focus = LocalFocusManager.current
    fun closeEditor() {
        model.dismissError()
        if (mode != AccountPickerMode.LIST) dismiss()
        else {
            editing = false
            editingWatch = false
        }
    }
    LaunchedEffect(model.busy, saving) {
        if (saving && !model.busy) {
            saving = false
            if (model.error == null) closeEditor()
        }
    }
    LaunchedEffect(model.busy, openingTarget) {
        if (openingTarget != null && !model.busy) {
            openingTarget = null
            if (model.error == null) dismiss()
        }
    }
    ModalBottomSheet(onDismissRequest = { if (!model.busy) dismiss() }, modifier = Modifier.testTag("wallet-accounts-sheet"),
        sheetState = sheet, containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().testTag("wallet-account-sheet").padding(start = PageGutter, end = PageGutter, bottom = SectionGap),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (editingWatch) {
                WatchAccountEditor(model, watchEdit, onSave = { label, chain, address ->
                    focus.clearFocus()
                    saving = true
                    val previous = watchEdit
                    if (previous == null) model.addWatchedAccount(label, chain, address) else model.renameWatchedAccount(previous.key, label)
                }, onRemove = { removeWatch = watchEdit }, back = ::closeEditor)
            } else if (editing) {
                val currentName = editIndex?.let { model.accounts.entries[it].displayName() }
                Heading(if (editIndex == null) stringResource(R.string.add_account) else stringResource(R.string.rename_account))
                Field(stringResource(R.string.account_name), name, { name = it })
                Alert(model.error)
                Primary(stringResource(R.string.save_account), !model.busy && name.isNotBlank() && name.trim().length <= WalletAccounts.MAX_NAME_LENGTH) {
                    focus.clearFocus()
                    val index = editIndex
                    if (name.trim() == currentName) {
                        closeEditor()
                    } else {
                        saving = true
                        if (index == null) model.addAccount(name) else model.renameAccount(index, name)
                    }
                }
                Secondary(stringResource(R.string.back_accounts), !model.busy, ::closeEditor)
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { Heading(stringResource(R.string.choose_account), compact = true) }
                    WalletIconButton(onClick = dismiss, enabled = !model.busy,
                        modifier = Modifier.testTag("wallet-account-sheet-close")) {
                        WalletGlyph(R.drawable.stemkey_ic_x, description = stringResource(R.string.wallet_close_picker))
                    }
                }
                PreferenceRow(stringResource(R.string.wallets), model.walletLibrary.current?.displayName(), !model.busy,
                    "wallet-picker-library", R.drawable.stemkey_ic_wallet, action = wallets)
                val accountCount = model.accounts.entries.size
                var addressLoading by remember(model.profile, accountCount, model.accounts.selectedIndex) {
                    mutableStateOf(model.profile != null && accountCount > 1)
                }
                LaunchedEffect(model, model.profile, accountCount, model.accounts.selectedIndex) {
                    try {
                        model.loadRecipientAccounts(allowWhileWatching = true)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // The account names remain usable when address derivation fails.
                    } finally {
                        addressLoading = false
                    }
                }
                if (accountCount > 1 || model.watchedAccounts.isNotEmpty()) {
                    val searchLimit = maxOf(120, model.watchedAccounts.maxOfOrNull { it.address.length } ?: 0)
                    Field(stringResource(R.string.search_accounts), query, { query = it.take(searchLimit) },
                        autoCorrect = false, leadingIcon = R.drawable.stemkey_ic_magnifying_glass, clearSearch = { query = "" })
                }
                val searched = query.trim()
                val signerLabels = model.accounts.entries.map { it to it.displayName() }
                val addresses = model.accounts.entries.associate { entry ->
                    entry.index to RecipientChain.entries.mapNotNull { chain ->
                        model.signingAccountAddress(entry.index, chain)?.let { chain to it }
                    }
                }
                val signers = signerLabels.filter { (entry, label) ->
                    label.contains(searched, true) || addresses[entry.index].orEmpty().any { (_, address) -> address.contains(searched, true) }
                }
                val watched = model.watchedAccounts.filter { it.name.contains(searched, true) || it.address.contains(searched, true) }
                LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().heightIn(max = 350.dp)) {
                    if (watched.isNotEmpty() && signers.isNotEmpty()) item { AccountPickerSection(R.string.signing_accounts) }
                    if (signers.isEmpty() && watched.isEmpty()) item {
                        Text(stringResource(if (addressLoading) R.string.loading_account_addresses else R.string.no_matching_accounts),
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    items(signers, key = { it.first.index }) { (entry, label) ->
                        val selected = entry.index == model.accounts.selectedIndex && model.watchSession == null
                        val tag = "wallet-account-${entry.index}"
                        val switching = openingTarget == tag
                        val state = stringResource(when {
                            switching -> R.string.switching_account
                            selected -> R.string.current_account
                            else -> R.string.available_account
                        })
                        val renameDescription = stringResource(R.string.rename_named, label)
                        Row(Modifier.fillMaxWidth().then(if (selected) Modifier.background(MaterialTheme.colorScheme.surfaceVariant, ControlShape) else Modifier),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).testTag(tag)
                                .clickable(enabled = !model.busy, role = Role.Button) {
                                    focus.clearFocus()
                                    if (selected) dismiss()
                                    else {
                                        openingTarget = tag
                                        model.selectAccount(entry.index)
                                    }
                                }
                                .semantics { stateDescription = state }
                                .heightIn(min = 56.dp).padding(horizontal = CardPadding, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)) {
                                Text(label, style = MaterialTheme.typography.titleMedium)
                                val knownAddresses = addresses[entry.index].orEmpty()
                                if (knownAddresses.isEmpty() && signerLabels.count { (_, name) -> name.equals(label, true) } > 1) {
                                    Text(stringResource(R.string.account_number, (entry.index + 1).toString()),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                                }
                                for ((chain, address) in knownAddresses) {
                                    val shortened = if (address.length > 22) "${address.take(12)}…${address.takeLast(6)}" else address
                                    Text("${chain.label} · $shortened", color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                                }
                                if (selected || switching) Text(state, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                            }
                            WalletIconButton(onClick = {
                                editIndex = entry.index
                                name = label
                                editing = true
                            }, enabled = !model.busy) {
                                WalletGlyph(R.drawable.stemkey_ic_pencil_simple, description = renameDescription)
                            }
                        }
                        if (!selected) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                    if (watched.isNotEmpty()) item { AccountPickerSection(R.string.read_only_accounts) }
                    items(watched, key = WatchAccount::key) { entry ->
                        val selected = model.watchSession?.entry?.key == entry.key
                        val activeNetwork = entry.belongsTo(model.profile)
                        val tag = "wallet-watch-${entry.key}"
                        val switching = openingTarget == tag
                        val state = stringResource(when {
                            switching -> R.string.switching_account
                            selected -> R.string.current_read_only
                            else -> R.string.read_only_account
                        })
                        val editDescription = stringResource(R.string.edit_named, entry.name)
                        Row(Modifier.fillMaxWidth().then(if (selected) Modifier.background(MaterialTheme.colorScheme.surfaceVariant, ControlShape) else Modifier),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).testTag(tag)
                                .clickable(enabled = activeNetwork && !model.busy, role = Role.Button) {
                                    focus.clearFocus()
                                    if (selected) dismiss()
                                    else {
                                        openingTarget = tag
                                        model.openWatchedAccount(entry.key, keepActivity = fromActivity)
                                    }
                                }.semantics { stateDescription = state }
                                .heightIn(min = 56.dp).padding(horizontal = CardPadding, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(entry.name, style = MaterialTheme.typography.titleMedium)
                                Text(if (activeNetwork) "${entry.chain.label} · ${entry.address.take(12)}…${entry.address.takeLast(6)}"
                                    else stringResource(R.string.other_network), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (selected || switching) Text(state, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                            }
                            WalletIconButton(enabled = !model.busy, onClick = {
                                model.dismissError()
                                watchEdit = entry
                                editingWatch = true
                            }) { WalletGlyph(R.drawable.stemkey_ic_pencil_simple, description = editDescription) }
                        }
                        if (!selected) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
                Alert(model.error)
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (model.accounts.canAdd) WalletTextButton(onClick = {
                        editIndex = null
                        name = suggestedName
                        editing = true
                    }, enabled = !model.busy, icon = R.drawable.stemkey_ic_user_plus) { Text(stringResource(R.string.add_account)) }
                    if (model.watchedAccounts.size < WatchAccount.LIMIT) WalletTextButton(onClick = {
                        model.dismissError()
                        watchEdit = null
                        editingWatch = true
                    }, enabled = !model.busy && model.profile != null, icon = R.drawable.stemkey_ic_eye) {
                        Text(stringResource(R.string.add_read_only))
                    }
                }
            }
        }
    }
    removeWatch?.let { entry ->
        AlertDialog(onDismissRequest = { removeWatch = null }, title = { Text(stringResource(R.string.remove_named, entry.name)) },
            text = { Text(stringResource(R.string.remove_saved_address_hint)) }, confirmButton = {
                WalletDestructiveButton(modifier = Modifier.testTag("watch-remove-confirm"), enabled = !model.busy, onClick = {
                    removeWatch = null
                    saving = true
                    model.removeWatchedAccount(entry.key)
                }) { Text(stringResource(R.string.remove_read_only)) }
            }, dismissButton = { WalletTextButton(onClick = { removeWatch = null }) { Text(stringResource(R.string.cancel)) } })
    }
}

@Composable
private fun AccountPickerSection(label: Int) {
    Text(stringResource(label), Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelMedium)
}

@Composable
private fun AssetBalanceRow(chain: RecipientChain, balance: Balance?, status: String?, enabled: Boolean,
    sharedBalanceError: Boolean, details: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val key = chain.profileKey
    val indexedAt = balance?.height?.let { stringResource(R.string.block_number, it.toString()) }
    val issue = when {
        status == null || sharedBalanceError -> null
        status == NODE_CATCHING_UP -> stringResource(R.string.activity_node_catching_up)
        balance != null -> stringResource(R.string.balance_overview_stale)
        else -> stringResource(R.string.balance_overview_unavailable)
    }
    val freshness = indexedAt?.takeIf { status != null } ?: if (status == null && balance == null) {
        stringResource(if (enabled) R.string.connecting_progress else R.string.network_profile_required)
    } else null
    val notes: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (issue != null) Text(issue, Modifier.testTag("wallet-balance-status-$key"),
                color = if (status == NODE_CATCHING_UP) colors.onSurfaceVariant else colors.error,
                style = MaterialTheme.typography.bodySmall)
            if (freshness != null) Text(freshness, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
    val description = stringResource(R.string.balance_details)
    val locale = walletLocale()
    val formatter = remember(locale) { capacityNumberFormat(locale) }
    val value = balance?.shannons?.toBigDecimalOrNull()?.let { formatter.format(it.movePointLeft(8)) } ?: "—"
    Box(Modifier.fillMaxWidth().testTag("wallet-balance-$key")) {
        Column(Modifier.fillMaxWidth().heightIn(min = 68.dp).testTag("wallet-balance-details-$key")
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = description, onClick = details)
            .padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                ChainMark(chain, size = 18.dp)
                Text(chain.label, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                if (enabled) WalletGlyph(R.drawable.stemkey_ic_caret_right, 14.dp, color = colors.onSurfaceVariant)
            }
            CapacityHeadline(value, Modifier.fillMaxWidth().heightIn(min = 36.dp).testTag("animated-balance-value"),
                autoSize = HomeBalanceAutoSize, unit = if (balance == null) "" else "CKB")
            notes()
        }
    }
}

@Composable
private fun animatedUnits(value: String?): String? {
    val target = value?.toBigDecimalOrNull()
    val motion = LocalWalletMotionEnabled.current
    var displayed by remember { mutableStateOf(target) }
    LaunchedEffect(target, motion) {
        val start = displayed
        if (!motion || target == null || start == null || start == target) {
            displayed = target
        } else {
            val change = target.subtract(start)
            animate(0f, 1f, animationSpec = tween(300)) { progress, _ ->
                displayed = if (progress >= 1f) target else start.add(change.multiply(progress.toString().toBigDecimal()))
            }
        }
    }
    return (if (motion) displayed else target)?.setScale(0, RoundingMode.DOWN)?.toPlainString()
}

@Composable
internal fun AnimatedBalance(value: String?, compact: Boolean = false, modifier: Modifier = Modifier,
    textAlign: TextAlign = TextAlign.Start) {
    val display = animatedUnits(value)
    val locale = walletLocale()
    val formatter = remember(locale) { capacityNumberFormat(locale) }
    Box(modifier.fillMaxWidth().heightIn(min = if (compact) 36.dp else 48.dp), contentAlignment = Alignment.CenterStart) {
        CapacityHeadline(display?.let { formatter.format(it.toBigDecimal().movePointLeft(8)) } ?: "—",
            Modifier.fillMaxWidth().testTag("animated-balance-value"), compact, textAlign)
    }
}

@Composable
internal fun CapacityHeadline(number: String, modifier: Modifier = Modifier, compact: Boolean = false,
    textAlign: TextAlign = TextAlign.Start, unit: String = "CKB",
    autoSize: TextAutoSize = if (compact) CompactAmountAutoSize else AmountAutoSize) {
    val unitStyle = MaterialTheme.typography.titleSmall.toSpanStyle().copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
    val amount = buildAnnotatedString {
        append(number)
        if (unit.isNotEmpty()) {
            append(' ')
            withStyle(unitStyle) { append(unit) }
        }
    }
    Text(amount, modifier, color = MaterialTheme.colorScheme.onSurface, textAlign = textAlign, maxLines = 2,
        autoSize = autoSize,
        style = if (compact) WalletTypography.headlineLarge.copy(fontSize = 30.sp, lineHeight = 36.sp) else WalletTypography.headlineLarge)
}

internal fun capacity(value: String) = decimalUnits(value, 8)
internal fun capacityNumberFormat(locale: Locale) = DecimalFormat("#,##0.########", DecimalFormatSymbols.getInstance(locale))
internal fun decimalUnits(value: String, decimals: Int) = value.toBigDecimal().movePointLeft(decimals)
    .stripTrailingZeros().toPlainString()

@Composable
private fun BridgeAssetBalance(model: WalletModel, asset: BridgeToken, ckbSide: Boolean, modifier: Modifier) {
    val chain = if (ckbSide) "CKB" else "Stem"
    val scope = if (ckbSide) RecipientChain.CKB else RecipientChain.STEM
    val balance = rememberTokenBalance(model, asset, scope, updateIntervalMillis = 200)
    val display = key(asset.id, model.profile, ckbSide, model.accounts.selectedIndex) { animatedUnits(balance.units) }
    Column(modifier.testTag("wallet-bridge-asset-${chain.lowercase()}"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(chain, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(display?.let { "${decimalUnits(it, asset.decimals)} ${asset.symbol}" } ?: "—",
            style = TextStyle(fontFeatureSettings = "tnum"), color = MaterialTheme.colorScheme.onSurface, maxLines = 1,
            overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Bridge(model: WalletModel, modifier: Modifier, asset: BridgeToken?, selectAsset: (String?) -> Unit,
    send: (Action) -> Unit, setup: () -> Unit, intercell: () -> Unit, spores: () -> Unit, back: () -> Unit) {
    Page(modifier) {
        PageHeading(stringResource(R.string.bridge), stringResource(R.string.bridge_summary), stringResource(R.string.back_assets), !model.busy, back)
        val connected = model.profile?.optJSONObject("bridge") != null
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                for (chain in listOf(RecipientChain.CKB, RecipientChain.STEM)) {
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp,
                        if (chain == RecipientChain.CKB) Alignment.Start else Alignment.End),
                        verticalAlignment = Alignment.CenterVertically) {
                        ChainMark(chain)
                        Text(chain.label, style = MaterialTheme.typography.titleMedium)
                    }
                    if (chain == RecipientChain.CKB) WalletGlyph(R.drawable.stemkey_ic_arrows_left_right)
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            if (model.tokens.isNotEmpty()) {
                var expanded by remember { mutableStateOf(false) }
                val capacityLabel = stringResource(R.string.bridge_ckb_capacity)
                val selectedAsset = when {
                    asset == null -> capacityLabel
                    model.tokens.count { it.symbol == asset.symbol } > 1 -> "${asset.symbol} · ${shortAssetId(asset.id)}"
                    else -> asset.symbol
                }
                Box {
                    WalletDropdownButton(selectedAsset, stringResource(R.string.bridge_choose_asset)) { expanded = true }
                    DropdownMenu(expanded, { expanded = false }) {
                        DropdownMenuItem({ Text(capacityLabel) }, { selectAsset(null); expanded = false })
                        model.tokens.forEach { token ->
                            DropdownMenuItem(
                                { Text("${token.symbol} · ${shortAssetId(token.id)}") },
                                { selectAsset(token.id); expanded = false },
                            )
                        }
                    }
                }
                if (asset != null) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        BridgeAssetBalance(model, asset, true, Modifier.weight(1f))
                        BridgeAssetBalance(model, asset, false, Modifier.weight(1f))
                    }
                }
            }
            val deposit = stringResource(R.string.deposit_to_stem)
            val withdraw = stringResource(R.string.withdraw_to_ckb)
            val enabled = connected && !model.busy
            WalletActionPair(deposit, withdraw,
                first = { size -> WalletPrimaryButton(deposit, { send(Action.DEPOSIT) }, size, enabled) },
                second = { size -> WalletSecondaryButton({ send(Action.WITHDRAW) }, size, enabled) { Text(withdraw, textAlign = TextAlign.Center) } })
        }
        if (!connected) {
            Text(stringResource(R.string.bridge_profile_required), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Secondary(stringResource(R.string.network_settings), action = setup)
        }
        Column {
            if (model.spores.isNotEmpty()) PreferenceRow(stringResource(R.string.bridge_spores), enabled = connected,
                icon = R.drawable.stemkey_ic_stack, action = spores)
            PreferenceRow(stringResource(R.string.bridge_intercell), enabled = connected,
                icon = R.drawable.stemkey_ic_envelope_simple, action = intercell)
        }
        BridgeActivity(model)
    }
}

@Composable
private fun BridgeActivity(model: WalletModel) {
    val entries by remember(model, model.profile) {
        derivedStateOf(structuralEqualityPolicy()) {
            model.activeReceipts().asSequence().filter { it.action.hasSettlement }.take(6).toList()
        }
    }
    if (entries.isNotEmpty()) {
        Text(stringResource(R.string.bridge_activity), style = MaterialTheme.typography.titleMedium)
        for (entry in entries) key(entry.id) { ReceiptRow(entry.row()) { model.showReceipt(entry.id) } }
    }
}

@Composable
private fun Spores(model: WalletModel, modifier: Modifier, route: SporeRoute?, cache: AssetBrowseCache, select: (String) -> Unit,
    action: (Action) -> Unit, send: (RecipientChain, String) -> Unit, activity: () -> Unit, inPane: Boolean,
    backLabel: String, back: () -> Unit) {
    var expanded by remember(route?.id) { mutableStateOf(false) }
    val account = model.account
    var viewing by rememberSaveable(route?.id, model.accounts.selectedIndex, model.walletLibrary.active) { mutableStateOf(false) }
    val result = route?.let { cache.spores[it.id] }
    val holding = result?.holding
    val metadata = result?.metadata
    var retrying by remember(route?.id, cache) { mutableStateOf(false) }
    var custodyAttempt by remember(route?.id, model.profile, account) { mutableIntStateOf(0) }
    val revision = cache.refreshRevision
    val status = when {
        retrying || result == null -> R.string.spore_custody_checking
        result.failed -> R.string.spore_custody_check_failed
        holding == null -> R.string.spore_custody_unavailable
        else -> null
    }
    if (route != null && model.foreground && !cache.refreshing) LaunchedEffect(route.id, cache, custodyAttempt, revision) {
        snapshotFlow { model.ckbIndex to model.stemHead }.conflate().collect {
            cache.checkSpore(model, route, revision)
            retrying = false
        }
    }
    if (route != null && viewing) SporeArtworkViewer(model, route, holding) { viewing = false }
    val scroll = key(route?.id) { rememberScrollState() }
    Page(modifier, compact = inPane, scrollState = scroll) {
        AssetDetailHeading(route?.label ?: stringResource(R.string.spore_gallery_title), if (route == null) null else "Spore V2",
            backLabel, inPane, back, model, cache, route?.let { AssetBrowseSelection(ShowcaseKind.SPORE, it.id) }, route = route)
        if (route != null) {
            if (!inPane && model.spores.size > 1) {
                Box {
                    val label = stringResource(R.string.bridge_choose_collectible)
                    WalletDropdownButton(label, label) { expanded = true }
                    DropdownMenu(expanded, { expanded = false }) {
                        model.spores.forEach { item ->
                            DropdownMenuItem({ Text("${item.label} · ${shortAssetId(item.id)}") },
                                { model.dismissError(); select(item.id); expanded = false })
                        }
                    }
                }
            }
            val owned = holding.takeIf { status == null }
            val asset = PaymentAsset(PaymentAssetKind.SPORE, route.id)
            val chain = when {
                owned?.stemOwned == true -> RecipientChain.STEM
                owned?.ckbOwned == true -> RecipientChain.CKB
                else -> null
            }
            val availability = chain?.let { rememberAssetSendAvailability(model, it, asset, held = true, refreshRevision = revision) }
            val custody = status ?: when {
                chain == RecipientChain.STEM -> R.string.spore_held_on_stem
                chain == RecipientChain.CKB -> R.string.spore_held_on_ckb
                owned?.escrowed == true -> R.string.spore_in_ckb_escrow
                else -> R.string.spore_held_elsewhere
            }
            Column(Modifier.fillMaxWidth().testTag("wallet-spore-transfer"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(custody), Modifier.weight(1f).testTag("wallet-spore-custody"),
                        style = MaterialTheme.typography.titleSmall)
                    if (custody == R.string.spore_custody_check_failed) {
                        WalletTextButton(onClick = {
                            retrying = true
                            custodyAttempt++
                        }, enabled = !model.busy, icon = R.drawable.stemkey_ic_arrows_clockwise) {
                            Text(stringResource(R.string.refresh))
                        }
                    }
                }
                if (availability != null) AssetSendAvailabilityLine(availability, enabled = !model.busy)
                val canTransfer = availability?.canSend == true && !model.busy
                when {
                    chain != null -> {
                        val onCkb = chain == RecipientChain.CKB
                        val destination = if (onCkb) RecipientChain.STEM else RecipientChain.CKB
                        Primary(stringResource(R.string.spore_send_on, chain.label), canTransfer, R.drawable.stemkey_ic_arrow_up_right) {
                            send(chain, route.id)
                        }
                        PreferenceRow(stringResource(R.string.spore_move_to_chain, destination.label),
                            stringResource(R.string.spore_chain_route, chain.label, destination.label), canTransfer,
                            tag = "wallet-spore-cross-chain", icon = R.drawable.stemkey_ic_arrows_left_right, stackValue = true) {
                            action(if (onCkb) Action.SPORE_DEPOSIT else Action.SPORE_RETURN)
                        }
                    }
                    owned?.escrowed == true && model.profile?.optJSONObject("bridge")?.optJSONObject("reference_authority") != null ->
                        Primary(stringResource(R.string.spore_import_on_stem), !model.busy) { action(Action.SPORE_IMPORT) }
                }
            }
            SporeDetailArtwork(model, route, holding) { viewing = true }
            key(route.id) { SporeArtworkControls(model, route, owned) }
            PreferenceRow(stringResource(R.string.collectible_activity), icon = R.drawable.stemkey_ic_list_bullets, action = activity)
            SporeAssetIdentity(route, metadata, owned, model.explorers())
        }
    }
}

@Composable
private fun MarketsScreen(model: WalletModel, market: MarketRoute?, modifier: Modifier, select: (String) -> Unit,
    open: (Action, String) -> Unit, back: () -> Unit) {
    val marketUnavailable = stringResource(R.string.market_proof_unavailable)
    var snapshot by remember(market?.id, model.profile) { mutableStateOf(market?.let(model::cachedMarket)) }
    var issue by remember(market?.id, model.profile) { mutableStateOf<String?>(null) }
    var feeBalance by remember(model.profile) { mutableStateOf(model.cachedMarketFeeBalance) }
    var expanded by remember { mutableStateOf(false) }
    if (market != null && model.foreground) LaunchedEffect(market.id, model.profile) {
        refreshStemState(snapshotFlow { model.stemHead }.filterNotNull(), snapshot?.height, 1250,
            minimumUpdateIntervalMillis = 200,
            load = { model.marketSnapshot(market) },
            heightOf = MarketSnapshot::height,
            update = {
                model.cacheMarket(market, it)
                snapshot = it
                issue = null
            },
            reportFailure = { issue = it.message ?: marketUnavailable })
    }
    if (market != null && model.foreground) LaunchedEffect(model.profile) {
        refreshStemState(snapshotFlow { model.stemHead }.filterNotNull(), feeBalance?.height, 1250,
            minimumUpdateIntervalMillis = 1000,
            load = model::marketFeeBalance,
            heightOf = Balance::height,
            update = {
                model.cacheMarketFees(it)
                feeBalance = it
            },
            reportFailure = {})
    }
    Page(modifier) {
        PageHeading(stringResource(R.string.stem_markets), backLabel = stringResource(R.string.back_assets), back = back)
        if (market != null) {
            Box {
                WalletDropdownButton(market.name, stringResource(R.string.market_choose)) { expanded = true }
                DropdownMenu(expanded, { expanded = false }) {
                    model.markets.forEach { item ->
                        DropdownMenuItem({ Text(item.name) }, { select(item.id); expanded = false })
                    }
                }
            }
            val current = snapshot
            val colors = MaterialTheme.colorScheme
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${market.base} / ${market.quote} · ${if (market.amm) "AMM" else "CLOB"}",
                    style = MaterialTheme.typography.titleMedium)
                if (current != null) Text(stringResource(R.string.market_verified, current.height.toString()),
                    color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    MarketAmount(market.base, current?.inventory?.getOrNull(0), Modifier.weight(1f))
                    MarketAmount(market.quote, current?.inventory?.getOrNull(1), Modifier.weight(1f))
                }
                val status = when {
                    issue != null -> issue
                    current == null -> stringResource(R.string.market_waiting)
                    !current.canTrade && market.amm -> stringResource(R.string.market_fund_position)
                    !current.canTrade -> stringResource(R.string.market_participant_required)
                    else -> stringResource(R.string.market_trade_available)
                }
                Text(status.orEmpty(), color = if (issue == null) colors.onSurfaceVariant else colors.error,
                    style = MaterialTheme.typography.bodySmall)
            }
            HorizontalDivider(color = colors.outlineVariant)
            if (market.amm) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.market_pool_reserves), style = MaterialTheme.typography.titleMedium)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        MarketAmount(market.base, current?.pool?.getOrNull(0), Modifier.weight(1f))
                        MarketAmount(market.quote, current?.pool?.getOrNull(1), Modifier.weight(1f))
                    }
                }
                Primary(stringResource(R.string.market_review_swap), current?.canTrade == true && !model.busy,
                    icon = R.drawable.stemkey_ic_arrows_down_up) { open(Action.MARKET_SWAP, "") }
            } else {
                val orders = current?.orders.orEmpty()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OrderBookSide(bids = true, orders.filter { !it.ask }, Modifier.weight(1f), MaterialTheme.colorScheme.tertiary)
                    OrderBookSide(bids = false, orders.filter { it.ask }, Modifier.weight(1f), MaterialTheme.colorScheme.primary)
                }
                Primary(stringResource(R.string.market_place_order), current?.canTrade == true && !model.busy) { open(Action.MARKET_PLACE, "") }
                key(market.id, model.profile) {
                    CancelOrderMenu(orders, !model.busy) { open(Action.MARKET_CANCEL, it) }
                }
            }
            HorizontalDivider(color = colors.outlineVariant)
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.market_fee_capacity), style = MaterialTheme.typography.titleMedium)
                AnimatedBalance(feeBalance?.shannons, compact = true)
                val fund = stringResource(R.string.market_fund_fees)
                val returnFees = stringResource(R.string.market_return_fees)
                val canReturn = !model.busy && feeBalance?.shannons?.let { it != "0" } == true
                WalletActionPair(fund, returnFees,
                    first = { size -> WalletSecondaryButton({ open(Action.MARKET_FUND, "") }, size, !model.busy) {
                        Text(fund, textAlign = TextAlign.Center)
                    } },
                    second = { size -> WalletSecondaryButton({ open(Action.MARKET_SWEEP, "") }, size, canReturn) {
                        Text(returnFees, textAlign = TextAlign.Center)
                    } })
                MarketFeeCopy(model.marketFeeLockHash)
            }
        }
    }
}

@Composable
private fun MarketFeeCopy(hash: String?) {
    val context = LocalContext.current
    val label = stringResource(R.string.market_fee_lock)
    val copiedLabel = stringResource(R.string.wallet_copied)
    var copied by remember(hash) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            kotlinx.coroutines.delay(1400)
            copied = false
        }
    }
    WalletTextButton(enabled = hash != null, icon = if (copied) R.drawable.stemkey_ic_check else R.drawable.stemkey_ic_copy,
        modifier = Modifier.semantics {
            if (copied) {
                stateDescription = copiedLabel
                liveRegion = LiveRegionMode.Polite
            }
        }, onClick = {
            hash?.let { value ->
                val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText(label, value))
                copied = true
            }
        }) {
        Text(stringResource(R.string.market_copy_fee_lock), textAlign = TextAlign.Center)
    }
}

@Composable
internal fun CancelOrderMenu(orders: List<MarketOrder>, enabled: Boolean, select: (String) -> Unit) {
    val mine = remember(orders) { orders.filter(MarketOrder::mine).associateBy(MarketOrder::id) }
    var menuIds by remember { mutableStateOf(emptyList<String>()) }
    var expanded by remember { mutableStateOf(false) }
    Box {
        Secondary(stringResource(R.string.market_cancel_order), enabled && mine.isNotEmpty()) {
            menuIds = mine.keys.toList()
            expanded = true
        }
        DropdownMenu(expanded, { expanded = false }, modifier = Modifier.width(244.dp)) {
            for (id in menuIds) key(id) {
                val order = mine[id]
                val label = if (order == null) stringResource(R.string.market_closed_order, id) else "#$id · ${order.size} @ ${order.price}"
                DropdownMenuItem(
                    text = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    onClick = {
                        expanded = false
                        select(id)
                    },
                    modifier = Modifier.testTag("market-cancel-$id"),
                    enabled = enabled && order != null,
                )
            }
        }
    }
}

@Composable
private fun MarketAmount(symbol: String, amount: String?, modifier: Modifier) {
    val display = animatedUnits(amount)
    Column(modifier.heightIn(min = 44.dp), verticalArrangement = Arrangement.Center) {
        Text(symbol, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        Text(display ?: "—", color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun OrderBookSide(bids: Boolean, orders: List<MarketOrder>, modifier: Modifier, color: Color) {
    Column(modifier.background(MaterialTheme.colorScheme.surface, Tile).padding(10.dp)) {
        Text(stringResource(if (bids) R.string.market_bids else R.string.market_asks),
            color = color, style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.market_price), Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            Text(stringResource(R.string.market_size), Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
        LazyColumn(Modifier.fillMaxWidth().height(156.dp).testTag(if (bids) "market-depth-bids" else "market-depth-asks")) {
            items(orders, key = MarketOrder::id) { order -> OrderBookRow(order, color) }
            items((6 - orders.size).coerceAtLeast(0)) { OrderBookRow(null, color) }
        }
    }
}

@Composable
private fun OrderBookRow(order: MarketOrder?, color: Color) {
    val style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")
    Row(Modifier.fillMaxWidth().height(26.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(order?.price ?: "—", Modifier.weight(1f), color = if (order?.mine == true) color else MaterialTheme.colorScheme.onSurface,
            maxLines = 1, overflow = TextOverflow.Ellipsis, style = style)
        Text(order?.size ?: "—", Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = style)
    }
}

@Composable
private fun MarketForm(model: WalletModel, market: MarketRoute, action: Action, order: String, modifier: Modifier,
    initial: FreshMarketSwap?, back: () -> Unit) {
    var amount by rememberSaveable { mutableStateOf(initial?.amount.orEmpty()) }
    var fee by rememberSaveable { mutableStateOf(initial?.fee ?: "0.001") }
    var price by rememberSaveable { mutableStateOf("") }
    var slippage by rememberSaveable { mutableStateOf(initial?.slippage ?: "100") }
    var cellCount by rememberSaveable { mutableStateOf("1") }
    var reverse by rememberSaveable { mutableStateOf(initial?.reverse ?: false) }
    val slippageBps = slippage.toIntOrNull()?.takeIf { it in 0..5000 }
    val feeCells = cellCount.toIntOrNull()?.takeIf { it in 1..16 }
    val enabled = !model.busy && fee.isNotBlank() && when (action) {
        Action.MARKET_CANCEL -> order.isNotBlank()
        Action.MARKET_SWAP -> amount.isNotBlank() && slippageBps != null
        Action.MARKET_PLACE -> amount.isNotBlank() && price.isNotBlank()
        Action.MARKET_FUND -> amount.isNotBlank() && feeCells != null
        Action.MARKET_SWEEP -> amount.isNotBlank()
        else -> false
    }
    Page(modifier, footer = {
        Primary(stringResource(if (model.busy) R.string.preparing else R.string.review_transaction), enabled) {
            if (action.marketFunding) {
                val destination = if (action == Action.MARKET_FUND) model.marketFeeLockHash.orEmpty() else model.account?.optString("stem").orEmpty()
                model.review(action, destination, amount, fee, feeCellCount = if (action == Action.MARKET_FUND) feeCells ?: 1 else 1)
            } else {
                val terms = org.json.JSONObject()
                when (action) {
                    Action.MARKET_SWAP -> terms.put("operation", "swap").put("sell_base", !reverse)
                        .put("amount", amount).put("slippage_bps", slippageBps)
                    Action.MARKET_PLACE -> terms.put("operation", "place").put("ask", reverse).put("size", amount).put("price", price)
                    Action.MARKET_CANCEL -> terms.put("operation", "cancel").put("order", order)
                    else -> error("Unknown market action")
                }
                model.reviewMarket(action, market, terms, fee)
            }
        }
    }) {
        PageHeading(localizedPayment(action, null), market.name,
            stringResource(if (initial == null) R.string.market_back else R.string.market_back_receipt), !model.busy, back)
        if (action == Action.MARKET_SWAP || action == Action.MARKET_PLACE) {
            val first = stringResource(if (action == Action.MARKET_SWAP) R.string.market_sell_symbol else R.string.market_buy_symbol, market.base)
            val second = stringResource(R.string.market_sell_symbol, if (action == Action.MARKET_SWAP) market.quote else market.base)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WalletFilterChip(selected = !reverse, onClick = { reverse = false }, label = { Text(first) }, modifier = Modifier.weight(1f))
                WalletFilterChip(selected = reverse, onClick = { reverse = true }, label = { Text(second) }, modifier = Modifier.weight(1f))
            }
        }
        when (action) {
            Action.MARKET_SWAP -> {
                Field(stringResource(R.string.market_sell_atoms, if (reverse) market.quote else market.base), amount, { amount = it }, type = KeyboardType.Number)
                Field(stringResource(R.string.market_slippage_bps), slippage, { slippage = it }, type = KeyboardType.Number)
            }
            Action.MARKET_PLACE -> {
                Field(stringResource(R.string.market_size_atoms, market.base), amount, { amount = it }, type = KeyboardType.Number)
                Field(stringResource(R.string.market_limit_atoms, market.quote, market.base), price, { price = it }, type = KeyboardType.Number)
            }
            Action.MARKET_CANCEL -> ReviewRow(stringResource(R.string.market_resting_order), "#$order")
            Action.MARKET_FUND -> {
                Field(stringResource(R.string.market_capacity_per_fee_cell), amount, { amount = it }, type = KeyboardType.Decimal)
                Field(stringResource(R.string.market_fee_cell_count), cellCount, { cellCount = it }, type = KeyboardType.Number)
            }
            Action.MARKET_SWEEP -> Field(stringResource(R.string.market_return_capacity), amount, { amount = it }, type = KeyboardType.Decimal)
            else -> Unit
        }
        Field(stringResource(R.string.market_fee_in_ckb), fee, { fee = it }, type = KeyboardType.Decimal)
        Alert(model.error)
    }
}

@Composable
private fun StakeRewards(model: WalletModel, modifier: Modifier, back: () -> Unit) {
    val balance = model.cachedStakeRewardBalance
    val updateFailed = stringResource(R.string.stake_rewards_update_failed)
    var status by remember(model.profile) { mutableStateOf<String?>(null) }
    val importRewards = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.importRewardProof(uri)
    }
    if (model.foreground) LaunchedEffect(model.profile) {
        refreshStemState(snapshotFlow { model.stemHead }.filterNotNull(), balance?.height, 1250,
            minimumUpdateIntervalMillis = 1000,
            load = model::stakeRewardBalance,
            heightOf = Balance::height,
            update = {
                model.cacheStakeRewardBalance(it)
                status = null
            },
            reportFailure = { status = updateFailed })
    }
    Page(modifier) {
        PageHeading(stringResource(R.string.stake_rewards), backLabel = stringResource(R.string.stake_back), enabled = !model.busy, back = back)
        Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface, Tile).padding(CardPadding)) {
            Text(stringResource(R.string.stake_rewards_withdrawable), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            AnimatedBalance(balance?.shannons)
            Text(status ?: balance?.height?.let { stringResource(R.string.stake_rewards_updated_at, it.toString()) }
                ?: stringResource(R.string.stake_rewards_balance_checking),
                color = if (status == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Secondary(stringResource(R.string.stake_rewards_find_recent), !model.busy, icon = R.drawable.stemkey_ic_magnifying_glass) { model.findRewards() }
        model.rewardDiscovery?.let { discovery ->
            if (discovery.bundle == null) Text(stringResource(R.string.stake_rewards_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
            discovery.before?.let { before ->
                Secondary(stringResource(R.string.stake_rewards_check_older), !model.busy, icon = R.drawable.stemkey_ic_magnifying_glass) { model.findRewards(before) }
            }
        }
        model.rewardBundle?.let { bundle ->
            ReviewRow(stringResource(R.string.stake_rewards_found),
                stringResource(R.string.stake_rewards_bundle_counts,
                    pluralStringResource(R.plurals.stake_rewards_epoch_count, bundle.epochs, bundle.epochs),
                    pluralStringResource(R.plurals.stake_rewards_position_count, bundle.positions, bundle.positions)))
            Primary(stringResource(R.string.stake_rewards_review_claim), !model.busy) { model.reviewRewards(Action.STAKE_REDEEM, "") }
            Secondary(stringResource(R.string.stake_rewards_review_accrual), !model.busy) { model.reviewRewards(Action.STAKE_ACCRUE, "") }
        }
        if (balance?.shannons?.let { it != "0" } == true) {
            Secondary(stringResource(R.string.stake_rewards_review_payout), !model.busy) {
                model.reviewRewards(Action.STAKE_REDEEM, "", includeProof = false)
            }
        }
        DetailsDisclosure(stringResource(R.string.stake_rewards_options)) {
            Secondary(stringResource(R.string.stake_rewards_import), !model.busy, icon = R.drawable.stemkey_ic_file_arrow_up) {
                importRewards.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
            }
        }
        Alert(model.error)
    }
}

@Composable
private fun StakeTransaction(model: WalletModel, action: Action, initialValidator: String, initialIdentity: String,
    draft: TransactionDraft, modifier: Modifier, back: () -> Unit) {
    val context = LocalContext.current
    var validator by rememberSaveable(action, initialValidator) { mutableStateOf(initialValidator) }
    var amount by rememberSaveable(action) { mutableStateOf("") }
    var fee by rememberSaveable(action) { mutableStateOf("0.001") }
    var epoch by rememberSaveable(action) { mutableStateOf("") }
    var commission by rememberSaveable(action) { mutableStateOf("0") }
    val signature = draft.signature
    var identity by rememberSaveable(action, initialIdentity) { mutableStateOf(initialIdentity) }
    val proof = draft.proof
    val register = action == Action.STAKE_REGISTER
    val needsEpoch = register || action == Action.STAKE_EXIT
    val needsAmount = register || action == Action.STAKE_INCREASE || action == Action.DELEGATE || action == Action.DELEGATE_REDUCE
    val needsProof = register || action == Action.STAKE_WITHDRAW || action == Action.DELEGATE ||
        action == Action.DELEGATE_REDUCE || action == Action.DELEGATE_WITHDRAW_RETIRED
    val localPositions = if (action.usesDelegation) model.activeReceipts()
        .filter { it.action == Action.DELEGATE && it.ckbConfirmed && it.recipient.equals(validator.trim(), true) }
        .mapNotNull { entry -> entry.stake?.let { org.json.JSONObject(it).optString("identity") }?.takeIf { it.isNotBlank() } }
        .distinct() else emptyList()
    val epochNumber = epoch.toLongOrNull()?.takeIf { it >= 0 }
    val commissionNumber = commission.toIntOrNull()?.takeIf { it in 0..10_000 }
    Page(modifier, footer = {
        val label = stringResource(when {
            model.busy -> R.string.preparing
            register && signature.isBlank() -> R.string.stake_prepare_digest
            else -> R.string.review_transaction
        })
        Primary(label,
            !model.busy && validator.isNotBlank() && fee.isNotBlank() && (!needsEpoch || epochNumber != null) &&
                (!register || commissionNumber != null) && (!needsAmount || amount.isNotBlank()) &&
                (!action.usesDelegation || identity.isNotBlank())) {
            model.review(action, validator.trim(), if (needsAmount) amount else "0", fee,
                stakeForm = StakeForm(epochNumber.takeIf { needsEpoch }, commissionNumber.takeIf { register },
                    signature.trim().takeIf { register && it.isNotBlank() },
                    identity.trim().takeIf { action.usesDelegation && it.isNotBlank() },
                    proof.trim().takeIf { needsProof && it.isNotBlank() }))
        }
    }) {
        PageHeading(localizedPayment(action, null), backLabel = stringResource(R.string.stake_back), enabled = !model.busy, back = back)
        val validatorLabel = stringResource(R.string.stake_ed25519_key)
        if (register) Field(validatorLabel, validator, { validator = it; model.clearStakeChallenge() })
        else ReviewRow(validatorLabel, validator, identifier = true)
        if (needsAmount) Field(stringResource(R.string.amount_in_ckb), amount, { amount = it; model.clearStakeChallenge() }, type = KeyboardType.Decimal)
        if (needsEpoch) Field(stringResource(if (register) R.string.stake_activation_epoch else R.string.stake_exit_epoch), epoch,
            { epoch = it; model.clearStakeChallenge() }, type = KeyboardType.Number)
        if (register) {
            Field(stringResource(R.string.stake_commission_bps), commission, { commission = it; model.clearStakeChallenge() }, type = KeyboardType.Number)
            Field(stringResource(R.string.stake_validator_signature), signature, { draft.signature = it }, lines = 2)
        }
        if (action.usesDelegation) {
            Field(stringResource(R.string.watch_stake_delegation_id), identity, { identity = it }, lines = 2)
            for (position in localPositions) Secondary(stringResource(R.string.stake_use_delegation, shortAssetId(position))) {
                identity = position
            }
        }
        if (needsProof) DetailsDisclosure(stringResource(R.string.stake_advanced)) {
            Field(stringResource(R.string.stake_registry_data), proof, { draft.proof = it }, lines = 2, identifier = true)
        }
        Field(stringResource(R.string.fee_in_ckb), fee, { fee = it }, type = KeyboardType.Decimal)
        model.stakeChallenge?.let { challenge ->
            ReviewRow(stringResource(challenge.title), challenge.value, identifier = true)
            Text(stringResource(R.string.stake_challenge_sequence, challenge.registrySequence.toString()),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            challenge.request?.let { request ->
                val label = stringResource(R.string.stake_copy_registration)
                Secondary(label, icon = R.drawable.stemkey_ic_copy) {
                    val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText(label, request))
                }
            }
        }
        Alert(model.error)
    }
}

@Composable
private fun SporeMetadata(value: SporeIdentity) {
    ReviewRow(stringResource(R.string.proposal_spore_id), value.id, identifier = true)
    ReviewRow(stringResource(R.string.asset_library_original_type), value.typeHash, identifier = true)
    SporeContentFacts(value)
}

@Composable
internal fun SporeContentFacts(value: SporeIdentity) {
    ReviewRow(stringResource(R.string.spore_content), stringResource(R.string.spore_content_format, value.contentType, value.contentSize))
    ReviewRow(stringResource(R.string.spore_content_hash), value.contentHash, identifier = true)
    value.clusterId?.let { ReviewRow(stringResource(R.string.spore_cluster_id), it, identifier = true) }
}

@Composable
private fun Send(model: WalletModel, action: Action, asset: BridgeToken?, spore: SporeRoute?, draft: TransactionDraft,
    modifier: Modifier, back: () -> Unit, savedScope: PaymentDraftScope? = null) {
    val focus = LocalFocusManager.current
    val address = when (action) {
        Action.DEPOSIT, Action.SPORE_DEPOSIT, Action.SPORE_IMPORT -> model.account?.optString("stem").orEmpty()
        Action.WITHDRAW, Action.SPORE_RETURN -> model.account?.optString("ckb").orEmpty()
        else -> ""
    }
    var showRecipients by remember { mutableStateOf(false) }
    var showPaymentAssets by rememberSaveable { mutableStateOf(false) }
    var showScanner by remember { mutableStateOf(false) }
    var incomingRequest by remember(action, asset?.id, savedScope, model.profile, model.account) { mutableStateOf<PaymentRequest?>(null) }
    var checkingRequest by remember(action, asset?.id, savedScope, model.profile, model.account) { mutableStateOf<String?>(null) }
    var recipientLink by remember { mutableStateOf<PaymentLinkInput?>(null) }
    var inputError by remember { mutableStateOf<String?>(null) }
    val recipientChain = when (action) {
        Action.CKB -> RecipientChain.CKB
        Action.STEM -> RecipientChain.STEM
        else -> null
    }
    val scope = savedScope ?: recipientChain?.let { model.paymentDraftScope(it, asset?.id, draft.fundingRecipient) }
    val recipientField = remember(action, scope) { PaymentFieldFocus() }
    val amountField = remember(action, scope) { PaymentFieldFocus() }
    val feeField = remember(action, scope) { PaymentFieldFocus() }
    var optionsOpen by rememberSaveable(scope) { mutableStateOf(scope?.slot?.origin == PaymentDraftOrigin.SEND) }
    var submittedRecipient by remember(action, scope) { mutableStateOf<String?>(null) }
    val saved = scope?.let(model::paymentDraft)
    val blank = scope?.emptyDraft() ?: PaymentDraft(recipient = address)
    var localForm by rememberSaveable(action, asset?.id, stateSaver = PaymentDraft.StateSaver) { mutableStateOf(blank) }
    val form = if (scope == null) localForm else saved?.form ?: blank
    fun edit(change: PaymentDraft.() -> PaymentDraft) {
        if (scope == null) localForm = localForm.change()
        else {
            val next = (model.paymentDraft(scope)?.form ?: blank).change()
            model.savePaymentDraft(scope, next.takeUnless { it == blank })
        }
    }
    fun updateFunding(mode: CellSelectionMode, cells: List<String>) {
        edit { copy(cellMode = mode, selectedCells = cells) }
    }
    val draftActions: @Composable () -> Unit = {
        if (scope != null) PaymentDraftActions(saved != null, model.paymentDraftStorageIssue, !model.busy) {
            focus.clearFocus()
            checkingRequest = null
            inputError = null
            recipientLink = null
            submittedRecipient = null
            model.dismissError()
            model.savePaymentDraft(scope, null)
        }
    }
    val (recipient, amount, tokens, fee) = form
    val maximum = form.maximum
    val selectedCells = form.selectedCells
    val cellMode = form.cellMode
    val payload = draft.payload
    val message = action == Action.INTERCELL
    val importing = action == Action.SPORE_IMPORT
    val directToken = asset != null && recipientChain != null
    val nativeCapacity = recipientChain != null && asset == null
    var showFundingCells by rememberSaveable(action) { mutableStateOf(false) }
    val rows = form.recipients
    if (recipientChain != null && rows != null) {
        BatchSend(model, recipientChain, rows, { updated -> edit { copy(recipients = updated) } }, fee,
            { value -> edit { copy(fee = value) } }, selectedCells, cellMode, ::updateFunding, modifier, back,
            maximum = maximum, chooseMaximum = { value -> edit { copy(maximum = value) } },
            paymentDraftId = saved?.id, draftActions = draftActions,
            applyRequest = { index, request -> edit { withRequest(request, index) } },
            fromReceipt = scope?.slot?.origin == PaymentDraftOrigin.RECEIPT)
        return
    }
    fun expandPayment(additionalAsset: PaymentDraftAsset? = null, sendMaximum: Boolean = false) {
        focus.clearFocus()
        model.dismissError()
        val token = asset?.let { PaymentDraftAsset(PaymentAssetKind.TOKEN, it.id, tokens) }
        val addsRecipient = additionalAsset == null && !sendMaximum
        val capacity = if (directToken || (maximum && addsRecipient)) DecimalInput() else amount
        val first = PaymentDraftRecipient(recipient, capacity, listOfNotNull(token, additionalAsset))
        edit {
            copy(recipients = if (addsRecipient) listOf(first, PaymentDraftRecipient()) else listOf(first),
                maximum = sendMaximum || maximum && additionalAsset != null)
        }
    }
    val locale = walletLocale()
    val amountValue = amount.capacity()
    val feeValue = fee.capacity()
    val tokenValue = asset?.let { tokens.token(it.decimals) }
    val tokenAvailability = if (asset != null && recipientChain != null) {
        rememberAssetSendAvailability(model, recipientChain, PaymentAsset(PaymentAssetKind.TOKEN, asset.id),
            held = true)
    } else null
    val tokenExceedsLimit = tokenValue?.exceeds(tokenAvailability?.amount) == true
    val usesMaximum = nativeCapacity && maximum
    val fundingCells = rememberFundingCells(model, recipientChain, nativeCapacity && (!usesMaximum || showFundingCells))
    val canonicalRecipient = remember(model, model.profile, recipientChain, recipient) {
        recipientChain?.let { normalizedPaymentAddress(model, it, recipient) }
    }
    val otherChain = remember(model, model.profile, recipientChain, recipient, canonicalRecipient) {
        if (canonicalRecipient == null) recipientChain?.let { matchingOtherPaymentChain(model, it, recipient) } else null
    }
    val maximumRecipient = canonicalRecipient.takeIf { usesMaximum }
    val maximumRequest = if (recipientChain != null && maximumRecipient != null && feeValue.canonical != null) {
        MaximumPaymentRequest(recipientChain, maximumRecipient, feeValue.canonical, selectedCells, cellMode)
    } else null
    val maximumState = rememberMaximumPayment(model, maximumRequest)
    val maxQuote = maximumState.quote
    val needsPayload = message || importing
    val needsAmount = importing || (!message && !action.spore && !directToken)
    val recipientLabel = when (action) {
        Action.CKB, Action.WITHDRAW, Action.SPORE_RETURN -> stringResource(R.string.ckb_recipient)
        Action.INTERCELL -> "CKB mailbox Type hash or Script"
        else -> stringResource(R.string.stem_recipient)
    }
    val title = when (action) {
        Action.CKB -> stringResource(R.string.send_ckb)
        Action.STEM -> stringResource(R.string.send_stem)
        Action.DEPOSIT -> stringResource(R.string.deposit_to_stem)
        Action.WITHDRAW -> stringResource(R.string.withdraw_to_ckb)
        else -> action.caption
    }
    fun updateRecipient(value: String) {
        checkingRequest = null
        edit { copy(recipient = value) }
        recipientLink = null
        inputError = null
        model.dismissError()
    }
    fun typeRecipient(value: String) {
        checkingRequest = null
        if (recipientChain != null && PaymentRequest.looksLike(value)) {
            recipientLink = PaymentLinkInput(value.take(PaymentRequest.MAX_INPUT + 1))
            inputError = null
            model.dismissError()
        } else updateRecipient(value)
    }
    fun acceptRecipientInput(value: String) {
        if (recipientChain == null) {
            updateRecipient(value)
            return
        }
        if (PaymentRequest.looksLike(value)) {
            val link = value.take(PaymentRequest.MAX_INPUT + 1)
            recipientLink = PaymentLinkInput(link)
            inputError = null
            model.dismissError()
            focus.clearFocus()
            checkingRequest = link
        } else {
            val address = normalizedPaymentAddress(model, recipientChain, value) ?: value.trim()
            updateRecipient(address)
            submittedRecipient = address
        }
    }
    LaunchedEffect(checkingRequest, model.profile, model.account) {
        val link = checkingRequest ?: return@LaunchedEffect
        try {
            val request = model.readPaymentLink(link, recipientChain)
            if (checkingRequest != link) return@LaunchedEffect
            if (directToken) {
                require(request.token != null) { "Enter a public recipient address for this token transfer" }
                require(request.token.matches(PaymentAssetKind.TOKEN, checkNotNull(asset).id)) { "This request is for a different token" }
            }
            incomingRequest = request
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (checkingRequest != link) return@LaunchedEffect
            recipientLink = PaymentLinkInput(link, failure.message ?: "Invalid payment request link")
        }
        checkingRequest = null
    }
    val displayedRecipient = recipientLink?.value ?: recipient
    val linkProblem = recipientLink?.problem
    val isRequestText = recipientChain != null && PaymentRequest.looksLike(displayedRecipient)
    val invalidRecipient = if (recipientChain != null && canonicalRecipient == null && recipientLink == null && !isRequestText)
        paymentAddressError(recipientChain, recipient, otherChain) else null
    val addressError = linkProblem?.let { localizedWalletError(it) } ?: invalidRecipient?.takeIf {
        otherChain != null || recipientField.requested || recipient.isNotBlank() && submittedRecipient == recipient
    }
    val enteredAmount = if (directToken) tokenValue else amountValue.takeIf { needsAmount && !usesMaximum }
    val requiredAmount = stringResource(R.string.payment_amount_required)
    val amountLabel = if (directToken) stringResource(R.string.amount_named, checkNotNull(asset).symbol)
        else stringResource(R.string.amount_in_ckb)
    val readyRecipient = if (recipientChain == null) recipient.takeIf { it.isNotBlank() } else canonicalRecipient
    val ready = recipientLink == null && readyRecipient != null && (!needsPayload || payload.isNotBlank()) &&
        (!needsAmount || if (usesMaximum) maxQuote != null else amountValue.canonical != null) &&
        (asset == null || tokenValue?.canonical != null && !tokenExceedsLimit) && feeValue.canonical != null && !model.busy
    Page(modifier, footer = {
        if (isRequestText && linkProblem == null) Primary(
            stringResource(if (checkingRequest == null) R.string.review_request else R.string.checking_payment_request),
            !model.busy && checkingRequest == null) {
            focus.clearFocus()
            acceptRecipientInput(displayedRecipient)
        } else Column(Modifier.fillMaxWidth()) {
            if (recipientChain != null && recipientLink == null) when {
                invalidRecipient != null -> PaymentCorrection(
                    stringResource(R.string.payment_named_issue, stringResource(R.string.recipient),
                        if (otherChain == null) invalidRecipient else stringResource(R.string.payment_recipient_required, recipientChain.label)),
                    recipientField, !model.busy)
                enteredAmount != null && enteredAmount.canonical == null -> PaymentCorrection(
                    stringResource(R.string.payment_named_issue, amountLabel,
                        enteredAmount.errorMessage(asset?.decimals ?: 8) ?: requiredAmount), amountField, !model.busy)
                tokenExceedsLimit -> PaymentCorrection(
                    stringResource(R.string.payment_named_issue, amountLabel, stringResource(R.string.payment_asset_amount_exceeds_limit)),
                    amountField, !model.busy)
                feeValue.canonical == null -> PaymentCorrection(feeCorrectionMessage(feeValue), feeField, !model.busy) { optionsOpen = true }
            }
            Primary(stringResource(if (model.busy) R.string.preparing else maximumState.reviewLabel), ready) {
                focus.clearFocus()
                if (maximumRequest != null && maxQuote != null) {
                    model.reviewMaximumPayment(maximumRequest, maxQuote, saved?.id, maximumState::updateAfterReview)
                } else {
                    val funding = if (nativeCapacity && selectedCells.isNotEmpty()) FundingChoice(false, selectedCells, cellMode) else null
                    model.review(action, checkNotNull(readyRecipient).trim(), if (needsAmount) checkNotNull(amountValue.canonical) else "0",
                        checkNotNull(feeValue.canonical), payload.takeIf { needsPayload },
                        assetId = asset?.id, tokenAmount = tokenValue?.canonical, sporeId = spore?.id, funding = funding,
                        paymentDraftId = saved?.id)
                }
            }
        }
    }) {
        PageHeading(title, spore?.label ?: asset?.symbol, stringResource(R.string.back_link), !model.busy, back)
        if (scope?.slot?.origin == PaymentDraftOrigin.RECEIPT && scope.asset == null) {
            Text(stringResource(R.string.payment_recipient_prefilled), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            var recipientFocused by remember { mutableStateOf(false) }
            Field(recipientLabel, displayedRecipient, ::typeRecipient, lines = 2, identifier = true,
                modifier = recipientField.modifier().onFocusChanged {
                    if (recipientFocused && !it.isFocused && recipientLink == null) submittedRecipient = recipient
                    recipientFocused = it.isFocused
                }, isError = addressError != null, supportingText = addressError)
            if (recipientLink != null) KeepPaymentDraft {
                focus.clearFocus()
                checkingRequest = null
                recipientLink = null
                model.dismissError()
            }
            if (recipientChain != null && recipientLink == null && canonicalRecipient != null) {
                RecipientIdentityHint(model, recipientChain, canonicalRecipient, manageContact = true)
            }
            if (address.isEmpty() || recipient != address) {
                RecipientActions(!model.busy, paste = { pasted ->
                    if (pasted.isNullOrEmpty()) inputError = "Copy an address or request first"
                    else acceptRecipientInput(pasted)
                }, scan = if (recipientChain == null) null else ({ focus.clearFocus(); showScanner = true }),
                    saved = if (recipientChain == null) null else ({
                        focus.clearFocus()
                        model.dismissError()
                        showRecipients = true
                    }))
            }
        }
        if (message) Field(stringResource(R.string.message), payload, { draft.payload = it }, lines = 3)
        else if (importing) {
            DecimalField(stringResource(R.string.mapped_amount_ckb), amount, amountValue, { value -> edit { copy(amount = value) } })
            TransferData(payload, { draft.payload = it }, stringResource(R.string.use_transfer_file), !model.busy)
        } else if (!action.spore) {
            if (recipientChain != null) PaymentSource(model, recipientChain)
            if (asset != null) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (recipientChain != null) PaymentAssetIdentity(asset.paymentOption(recipientChain).typeHash)
                DecimalField(stringResource(R.string.amount_named, asset.symbol), tokens, checkNotNull(tokenValue),
                    { value -> edit { copy(tokens = value) } }, decimals = asset.decimals,
                    modifier = if (directToken) amountField.modifier() else Modifier,
                    amountError = when {
                        tokenExceedsLimit -> stringResource(R.string.payment_asset_amount_exceeds_limit)
                        amountField.requested && tokenValue.canonical == null -> requiredAmount
                        else -> null
                    })
                if (tokenAvailability != null) PaymentAvailableAmount(tokenAvailability.amount, asset.symbol, !model.busy,
                    refresh = tokenAvailability.refresh) {
                    focus.clearFocus()
                    edit { copy(tokens = DecimalInput(it)) }
                    model.dismissError()
                }
            }
            if (nativeCapacity) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (usesMaximum) {
                        MaximumPaymentPreview(maximumState, includesAssets = false, missingInput = when {
                            maximumRecipient == null -> R.string.payment_maximum_recipient
                            feeValue.canonical == null -> R.string.payment_maximum_fee_required
                            else -> null
                        }, enabled = !model.busy)
                    } else {
                        DecimalField(stringResource(R.string.amount_in_ckb), amount, amountValue, { value -> edit { copy(amount = value) } },
                            modifier = amountField.modifier(),
                            amountError = requiredAmount.takeIf { amountField.requested && amountValue.canonical == null })
                        val available = fundingCells.snapshot?.availableCapacity(selectedCells, cellMode)
                        if (!fundingCells.loading && available != null) {
                            Text(stringResource(R.string.payment_capacity_available, localizedDecimal(capacity(available.toString()), locale)),
                                Modifier.padding(horizontal = 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        WalletTextButton(onClick = { focus.clearFocus(); edit { copy(maximum = !maximum) }; model.dismissError() }, enabled = !model.busy,
                            modifier = Modifier.testTag("capacity-maximum")) { Text(if (maximum) stringResource(R.string.enter_amount) else stringResource(R.string.max)) }
                    }
                }
            } else if (!directToken) DecimalField(
                stringResource(if (asset == null) R.string.amount_in_ckb else R.string.carried_capacity_ckb), amount, amountValue,
                { value -> edit { copy(amount = value) } })
        }
        if (recipientChain != null) {
            val selectionSummary = if (selectedCells.isNotEmpty()) fundingSelectionLabel(selectedCells.size, cellMode) else null
            DetailsDisclosure(stringResource(R.string.quick_send_options), selectionSummary, expanded = optionsOpen,
                onExpandedChange = { optionsOpen = it }) {
                if (nativeCapacity) {
                    val selectionLabel = fundingSelectionLabel(selectedCells.size, cellMode)
                    WalletTextButton(onClick = { focus.clearFocus(); showFundingCells = true }, enabled = !model.busy,
                        modifier = Modifier.testTag("choose-funding-cells"), icon = R.drawable.stemkey_ic_cube) { Text(selectionLabel) }
                }
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val canExpand = !model.busy && recipientLink == null
                    if (directToken) WalletTextButton(onClick = { expandPayment(sendMaximum = true) }, enabled = canExpand) {
                        Text(stringResource(R.string.payment_maximum_with_token))
                    }
                    WalletTextButton(onClick = { expandPayment() }, modifier = Modifier.testTag("send-add-recipient"),
                        enabled = canExpand, icon = R.drawable.stemkey_ic_plus) { Text(stringResource(R.string.add_recipient)) }
                    if (model.hasPaymentAssets(recipientChain)) {
                        WalletTextButton(onClick = { focus.clearFocus(); showPaymentAssets = true }, enabled = canExpand,
                            icon = R.drawable.stemkey_ic_plus) {
                            Text(stringResource(R.string.add_asset))
                        }
                    }
                }
                NetworkFee(fee, feeValue, { value -> edit { copy(fee = value) } }, !model.busy, feeField)
            }
        } else NetworkFee(fee, feeValue, { value -> edit { copy(fee = value) } }, !model.busy, feeField)
        draftActions()
        Alert(inputError ?: model.error)
    }
    if (showRecipients && recipientChain != null) {
        RecipientPicker(model, recipientChain, recipient, ::updateRecipient) { showRecipients = false }
    }
    if (showPaymentAssets && recipientChain != null) {
        val omitted = asset?.let { setOf(PaymentAssetKind.TOKEN to it.id) }.orEmpty()
        PaymentAssetPicker(model, recipientChain, omitted, pick = {
            showPaymentAssets = false
            expandPayment(PaymentDraftAsset(it.kind, it.id))
        }) { showPaymentAssets = false }
    }
    if (showFundingCells && nativeCapacity) {
        FundingCellPicker(recipientChain, fundingCells, cellMode, selectedCells, apply = { mode, cells ->
            updateFunding(mode, cells)
            showFundingCells = false
            model.dismissError()
        }) { showFundingCells = false }
    }
    if (showScanner && recipientChain != null) ScanQrSheet(onDismiss = { showScanner = false }, onRead = { scanned ->
        showScanner = false
        acceptRecipientInput(scanned)
    })
    incomingRequest?.let { request ->
        ReviewPaymentRequest(model, Result.success(request), onDismiss = { incomingRequest = null; recipientLink = null }, onUse = {
            edit { withRequest(it, directTokenId = asset?.id) }
            recipientLink = null
            inputError = null
            model.dismissError()
            incomingRequest = null
        }, replacement = PaymentRequestReplacement(recipient.takeUnless(PaymentRequest::looksLike).orEmpty(), amount, maximum,
                resetCells = !directToken && request.token != null && selectedCells.isNotEmpty(),
                tokenAmount = tokens.takeIf { directToken }))
    }
}

@Composable
internal fun RecipientActions(enabled: Boolean, paste: (String?) -> Unit, scan: (() -> Unit)?, saved: (() -> Unit)?) {
    val context = LocalContext.current
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        WalletTextButton(onClick = {
            val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
            paste(clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.trim())
        }, enabled = enabled, icon = R.drawable.stemkey_ic_clipboard) { Text(stringResource(R.string.paste)) }
        if (scan != null) WalletTextButton(onClick = scan, enabled = enabled, icon = R.drawable.stemkey_ic_scan) { Text(stringResource(R.string.scan_qr)) }
        if (saved != null) WalletTextButton(onClick = saved, enabled = enabled, icon = R.drawable.stemkey_ic_address_book) { Text(stringResource(R.string.recipients)) }
    }
}

@Composable
internal fun recipientIdentity(model: WalletModel, chain: RecipientChain, address: String): String? {
    val destination = address.trim()
    if (destination.isEmpty()) return null
    val saved = model.savedRecipients(chain).firstOrNull { it.address == destination }
    if (saved != null) return stringResource(R.string.saved_recipient_identity, saved.name)
    LaunchedEffect(model, model.profile, model.accounts) {
        try {
            model.loadRecipientAccounts()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Address entry and review can continue without local account labels.
        }
    }
    val own = model.ownRecipients(chain).firstOrNull { it.address == destination }
    return own?.let { stringResource(R.string.own_recipient_identity, it.account.displayName()) }
}

@Composable
internal fun RecipientIdentityHint(model: WalletModel, chain: RecipientChain, address: String, manageContact: Boolean = false) {
    val canonical = remember(model, model.profile, chain, address, manageContact) {
        if (manageContact) normalizedPaymentAddress(model, chain, address) else address
    } ?: return
    val identity = recipientIdentity(model, chain, canonical)
    if (manageContact) {
        val focus = LocalFocusManager.current
        var details by remember(model, model.profile, chain, canonical) { mutableStateOf(false) }
        WalletTextButton(onClick = { focus.clearFocus(); details = true }, enabled = !model.busy,
            icon = R.drawable.stemkey_ic_address_book) {
            Text(identity ?: stringResource(R.string.recipient_details))
        }
        if (details) {
            val name = model.savedRecipients(chain).firstOrNull { it.address == canonical }?.name
            RecipientAddressSheet(canonical, name ?: stringResource(R.string.recipient_details), { details = false }) {
                RecipientContactActions(model, chain, canonical)
            }
        }
    } else if (identity != null) {
        Text(identity, Modifier.padding(horizontal = 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RecipientPicker(model: WalletModel, chain: RecipientChain?, draftAddress: String, choose: (String) -> Unit,
    dismiss: () -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var search by rememberSaveable(chain) { mutableStateOf("") }
    val term = search.trim()
    val chains = chain?.let(::listOf) ?: RecipientChain.entries
    val saved = chains.flatMap(model::savedRecipients)
    val savedAddresses = saved.mapTo(mutableSetOf()) { it.chain to it.address }
    val own = chains.flatMap { network -> model.ownRecipients(network).map { network to it } }
        .filterNot { (network, entry) -> (network to entry.address) in savedAddresses }
    val knownAddresses = own.mapTo(savedAddresses) { (network, entry) -> network to entry.address }
    val recent = chains.flatMap { network -> model.recentRecipients(network).map { network to it } }.filterNot { it in knownAddresses }
    val matchingSaved = saved.filter { it.name.contains(term, ignoreCase = true) || it.address.contains(term, ignoreCase = true) }
    val matchingOwn = own.filter { (_, entry) ->
        entry.account.displayName().contains(term, ignoreCase = true) || entry.address.contains(term, ignoreCase = true)
    }
    val matchingRecent = recent.filter { (_, address) -> address.contains(term, ignoreCase = true) }
    var accountLookup by remember(model.profile, model.accounts) { mutableIntStateOf(0) }
    var loadingAccounts by remember(model.profile, model.accounts, accountLookup) { mutableStateOf(true) }
    var accountError by remember(model.profile, model.accounts, accountLookup) { mutableStateOf(false) }
    LaunchedEffect(model, model.profile, model.accounts, accountLookup) {
        try {
            model.loadRecipientAccounts()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            accountError = true
        } finally {
            loadingAccounts = false
        }
    }
    var editing by remember { mutableStateOf(false) }
    var contact by remember { mutableStateOf<SavedRecipient?>(null) }
    ModalBottomSheet(onDismissRequest = { if (!model.busy) dismiss() }, sheetState = sheet, containerColor = MaterialTheme.colorScheme.surface) {
        val focus = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        val searchField = remember { FocusRequester() }
        fun clearSearch() {
            search = ""
            searchField.requestFocus()
            keyboard?.show()
        }
        fun edit(entry: SavedRecipient?) {
            focus.clearFocus()
            model.dismissError()
            contact = entry
            editing = true
        }
        fun pick(value: String) {
            focus.clearFocus()
            choose(value)
            dismiss()
        }
        Column(Modifier.fillMaxWidth().padding(start = PageGutter, end = PageGutter, bottom = SectionGap),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val editingChain = contact?.chain ?: chain
            if (editing && editingChain != null) {
                Heading(if (contact == null) stringResource(R.string.save_recipient) else stringResource(R.string.edit_recipient),
                    editingChain.label, compact = true)
                RecipientContactForm(model, editingChain, contact, draftAddress, addressEditable = true,
                    backLabel = stringResource(R.string.back_recipients)) { editing = false }
            } else {
                fun label(name: String, network: RecipientChain) = if (chain == null) "$name · ${network.label}" else name
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { Heading(stringResource(R.string.choose_recipient), chain?.label, compact = true) }
                    WalletTextButton(onClick = dismiss, enabled = !model.busy, icon = R.drawable.stemkey_ic_x) { Text(stringResource(R.string.wallet_close_picker)) }
                }
                Field(stringResource(R.string.search_recipients), search, { search = it },
                    autoCorrect = false, onSearch = { focus.clearFocus() }, leadingIcon = R.drawable.stemkey_ic_magnifying_glass,
                    modifier = Modifier.focusRequester(searchField), clearSearch = ::clearSearch)
                val list = rememberLazyListState()
                LaunchedEffect(term) { list.scrollToItem(0) }
                val showSaved = term.isEmpty() || matchingSaved.isNotEmpty()
                val showAccounts = matchingOwn.isNotEmpty() || loadingAccounts || accountError
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 380.dp).testTag("wallet-recipient-results"),
                    state = list) {
                    if (showSaved) item(key = "saved") {
                        RecipientGroup(R.string.saved_recipients)
                    }
                    if (term.isEmpty() && saved.isEmpty()) item(key = "empty-saved") {
                        Text(stringResource(R.string.no_saved_recipients), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    items(matchingSaved, key = { "saved:${it.chain}:${it.address}" }) { entry ->
                        RecipientRow(label(entry.name, entry.chain), entry.address, open = { pick(entry.address) }, edit = { edit(entry) })
                    }
                    if (showAccounts) item(key = "accounts") {
                        RecipientGroup(R.string.my_recipient_accounts, spaced = showSaved)
                    }
                    items(matchingOwn, key = { "account:${it.first}:${it.second.account.index}" }) { (network, entry) ->
                        RecipientRow(label(entry.account.displayName(), network), entry.address, open = { pick(entry.address) })
                    }
                    if (loadingAccounts) item(key = "loading-accounts") {
                        Text(stringResource(R.string.loading_recipient_accounts), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (accountError) item(key = "account-error") {
                        Text(stringResource(R.string.error_loading_recipient_accounts), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        WalletTextButton(onClick = { accountLookup++ }, icon = R.drawable.stemkey_ic_arrows_clockwise) { Text(stringResource(R.string.reload_recipient_accounts)) }
                    }
                    if (matchingRecent.isNotEmpty()) item(key = "recent") {
                        RecipientGroup(R.string.recent_recipients, spaced = showSaved || showAccounts)
                    }
                    items(matchingRecent, key = { "recent:${it.first}:${it.second}" }) { (network, value) ->
                        RecipientRow(label(stringResource(R.string.recent_address), network), value, open = { pick(value) })
                    }
                    if (term.isNotEmpty() && !loadingAccounts && !accountError &&
                        matchingSaved.isEmpty() && matchingOwn.isEmpty() && matchingRecent.isEmpty()) item(key = "no-results") {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(stringResource(R.string.no_matching_recipients),
                                Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            WalletTextButton(onClick = ::clearSearch, enabled = !model.busy) { Text(stringResource(R.string.clear_search)) }
                        }
                    }
                }
                if (chain != null) WalletTextButton(onClick = { edit(null) }, enabled = !model.busy, modifier = Modifier.align(Alignment.End), icon = R.drawable.stemkey_ic_user_plus) {
                    Text(stringResource(R.string.add_recipient))
                }
            }
        }
    }
}

@Composable
private fun RecipientGroup(label: Int, spaced: Boolean = false) {
    Text(stringResource(label), Modifier.padding(top = if (spaced) 16.dp else 4.dp, bottom = 2.dp).semantics { heading() },
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
}

@Composable
private fun RecipientRow(name: String, address: String, open: () -> Unit, edit: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clickable(role = Role.Button, onClick = open)
            .heightIn(min = 52.dp).padding(vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (address.length > 34) "${address.take(18)}…${address.takeLast(10)}" else address,
                Modifier.semantics { contentDescription = address }, color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (edit != null) {
            val description = stringResource(R.string.edit_named, name)
            WalletIconButton(onClick = edit) { WalletGlyph(R.drawable.stemkey_ic_pencil_simple, description = description) }
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
internal fun NetworkFee(fee: String, onChange: (String) -> Unit, enabled: Boolean) {
    NetworkFeeEditor(fee, enabled) { modifier ->
        Field(stringResource(R.string.fee_in_ckb), fee, onChange, type = KeyboardType.Decimal, modifier = modifier)
    }
}

@Composable
internal fun NetworkFee(fee: DecimalInput, value: DecimalValue, onChange: (DecimalInput) -> Unit, enabled: Boolean,
    correctionField: PaymentFieldFocus? = null) {
    NetworkFeeEditor(fee.display(walletLocale()), enabled, forceEditing = value.problem != null,
        correctionField = correctionField) { modifier ->
        val missing = correctionField?.requested == true && value.canonical == null
        DecimalField(stringResource(R.string.fee_in_ckb), fee, value, onChange, modifier = modifier,
            amountError = if (missing) stringResource(R.string.payment_fee_required) else null)
    }
}

@Composable
internal fun feeCorrectionMessage(value: DecimalValue): String {
    val error = value.errorMessage() ?: stringResource(R.string.payment_fee_required)
    return stringResource(R.string.payment_named_issue, stringResource(R.string.fee_in_ckb), error)
}

@Composable
private fun NetworkFeeEditor(display: String, enabled: Boolean, forceEditing: Boolean = false,
    correctionField: PaymentFieldFocus? = null, field: @Composable (Modifier) -> Unit) {
    var editing by rememberSaveable { mutableStateOf(false) }
    val feeField = correctionField ?: remember { PaymentFieldFocus() }
    if (editing || forceEditing || feeField.pending) {
        field(feeField.modifier(onReveal = { editing = true }))
    } else {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.network_fee_amount, display), Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            WalletTextButton(onClick = feeField::request, enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.change_fee))
            }
        }
    }
}

@Composable
internal fun DetailsDisclosure(label: String, subtitle: String? = null, pinned: Boolean = false,
    content: @Composable ColumnScope.() -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    DetailsDisclosure(label, subtitle, pinned, expanded, { expanded = it }, content)
}

@Composable
internal fun DetailsDisclosure(label: String, subtitle: String? = null, pinned: Boolean = false,
    expanded: Boolean, onExpandedChange: (Boolean) -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val state = stringResource(if (expanded) R.string.details_expanded else R.string.details_collapsed)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(ControlShape)
            .clickable(role = Role.Button) { onExpandedChange(!expanded) }
            .semantics { stateDescription = state },
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                if (subtitle != null) Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall)
            }
            if (pinned) WalletGlyph(R.drawable.stemkey_ic_push_pin, 16.dp,
                description = stringResource(R.string.asset_library_pinned), color = MaterialTheme.colorScheme.primary)
            WalletGlyph(if (expanded) R.drawable.stemkey_ic_caret_up else R.drawable.stemkey_ic_caret_down,
                16.dp, modifier = Modifier.padding(horizontal = 8.dp), color = MaterialTheme.colorScheme.primary)
        }
        if (expanded) content()
    }
}

@Composable
private fun TransferData(value: String, onChange: (String) -> Unit, label: String, enabled: Boolean) {
    var error by remember { mutableStateOf<String?>(null) }
    val pickFile = rememberWalletFile(768 * 1024, onChange, { error = it })
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Secondary(if (value.isBlank()) label else "Replace transfer file", enabled, pickFile)
        if (value.isNotBlank()) Text("Transfer data ready", color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall)
        DetailsDisclosure("Paste transfer data") {
            Field("Transfer data", value, onChange, lines = 3, identifier = true)
        }
        Alert(error)
    }
}

@Composable
private fun Review(model: WalletModel, plan: Plan, modifier: Modifier, appOrigin: String? = null, appTitle: String? = null,
    appDevice: String? = null, networkSettings: (() -> Unit)? = null, networkStatus: NetworkStatus? = null,
    confirm: () -> Unit = model::confirm, cancel: () -> Unit = model::cancelReview) {
    val backMotion = rememberReviewBackMotion(plan, enabled = plan.payment != null && appOrigin == null && !model.busy, onBack = cancel)
    val editRequired = model.paymentReviewNeedsRefresh(plan)
    Page(modifier.then(backMotion), footer = {
        val submit = when {
            appOrigin != null -> if (model.busy) stringResource(R.string.signing_progress) else stringResource(R.string.sign_return)
            model.busy -> stringResource(R.string.submitting)
            plan.action.rewards -> stringResource(R.string.submit)
            plan.action.consolidation -> stringResource(R.string.funding_sign_consolidation)
            else -> stringResource(R.string.sign_submit)
        }
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (plan.payment != null) {
                Alert(if (editRequired) stringResource(R.string.payment_review_cells_changed) else model.error)
            }
            if (editRequired) {
                Primary(stringResource(R.string.payment_review_back_to_edit), !model.busy, cancel)
            } else if (plan.action in setOf(Action.STEM_COLLECTIBLE_BURN, Action.STEM_TOKEN_BURN)) {
                WalletDestructiveButton(confirm, Modifier.fillMaxWidth(), enabled = !model.busy) {
                    Text(submit, textAlign = TextAlign.Center)
                }
            } else Primary(submit, !model.busy, confirm)
        }
    }) {
        val locale = walletLocale()
        fun ckbAmount(shannons: String) = "${localizedDecimal(capacity(shannons), locale)} CKB"
        fun tokenAmount(transfer: TokenTransfer, units: String = transfer.amount) =
            "${localizedDecimal(decimalUnits(units, transfer.decimals), locale)} ${transfer.symbol}"
        val token = plan.review.optJSONObject("token")?.let(TokenTransfer::read) ?: plan.vaultSource?.token
        val funding = plan.request.optJSONObject("funding")
        val consolidation = plan.review.optJSONObject("consolidation")
        val supply = plan.review.optJSONObject("supply")?.let(CappedToken::read)
        val collectible = plan.review.optJSONObject("collectible")?.let(NativeCollectible::read)
        val batch = plan.review.optJSONObject("batch")
        val singleRecipient = batch?.optJSONArray("recipients")?.length() == 1
        val operationTitle = batch?.singleBatchSpore()?.let { batchSporeTransferTitle(it, plan.signer.chain) }
            ?: localizedPayment(plan.action, token, singleBatchRecipient = singleRecipient)
        val title = stringResource(R.string.review_transaction)
        val subtitle = appTitle ?: if (supply == null) operationTitle else "$operationTitle · ${supply.name}"
        val backLabel = stringResource(if (appOrigin == null) R.string.back_edit_transaction else R.string.back_request)
        val payment = plan.payment
        Column {
            if (payment != null && networkSettings != null) PaymentToolbar(backLabel, plan.signer.networkName, !model.busy, cancel,
                networkSettings, networkStatus?.label)
            else UpLink(backLabel, !model.busy, cancel)
            Heading(title, subtitle, compact = payment != null || consolidation != null)
        }
        if (appOrigin != null) {
            ReviewRow(stringResource(R.string.website), appOrigin)
            appDevice?.let { ReviewRow(stringResource(R.string.browser), it) }
        }
        ReviewSigningAccount(model, plan.signer)
        if (payment != null) {
            PaymentReviewOverview(model, plan, payment)
            if (appOrigin != null) Text(stringResource(R.string.uses_site_broadcast), color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Page
        }
        if (consolidation != null) {
            ReviewRow(stringResource(R.string.funding_capacity_after_fee), ckbAmount(plan.review.getString("amount")), emphasized = true)
            ReviewRow(stringResource(R.string.network_fee), ckbAmount(plan.review.getString("fee")))
            Text(stringResource(R.string.funding_outputs_stay), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall)
            ConsolidationSummary(consolidation, plan.review.getString("id"), plan.review.getJSONArray("inputs").objects())
            DetailsDisclosure(stringResource(R.string.transaction_details)) {
                ReviewRow(stringResource(R.string.wallet_address), plan.recipient, identifier = true)
            }
            Alert(model.error)
            return@Page
        }
        plan.review.optJSONObject("swap")?.let { swap ->
            SwapSummary(swap)
            ReviewRow(stringResource(R.string.network_fee), ckbAmount(plan.review.getString("fee")))
            Alert(model.error)
            return@Page
        }
        val spore = plan.review.optJSONObject("spore")
        val stake = plan.review.optJSONObject("stake")
        val message = plan.review.optJSONObject("intercell")
        if (collectible != null) {
            val summary = plan.review.getJSONObject("collectible")
            val editing = plan.action == Action.STEM_COLLECTIBLE_EDIT
            ReviewRow(stringResource(if (editing) R.string.collectible_update_content
                else R.string.activity_asset_collectible), collectible.name, emphasized = true)
            val artwork = plan.review.optString("artwork").takeIf { it.startsWith("0x") && it.length > 2 }
            if (!editing && artwork != null) ArtworkBytes(artwork, collectible.name, Modifier.fillMaxWidth().height(124.dp))
            CollectibleRuleRevision(collectible)
            if (plan.action == Action.STEM_COLLECTIBLE_CREATE) CollectibleCreationRule(collectible.editable)
            if (editing) CollectibleRevisionChanges(summary, collectible,
                previousArtwork = plan.review.optString("previous_artwork").takeIf { it.startsWith("0x") && it.length > 2 }, artwork = artwork)
            if (plan.action == Action.STEM_COLLECTIBLE_SEND) Text(stringResource(R.string.collectible_creator_keeps_editing),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (plan.action == Action.STEM_COLLECTIBLE_BURN) Text(stringResource(R.string.collectible_burn_notice),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (plan.review.getString("amount") != "0") {
                ReviewRow(stringResource(if (plan.action == Action.STEM_COLLECTIBLE_SEND) R.string.carried_capacity else R.string.collectible_locked_capacity),
                    ckbAmount(plan.review.getString("amount")))
            }
            val released = summary.getString("released")
            if (released != "0") ReviewRow(stringResource(R.string.collectible_released_capacity), ckbAmount(released))
        } else if (supply != null) {
            val label = stringResource(when (plan.action) {
                Action.STEM_TOKEN_CREATE -> R.string.capped_initial_issuance
                Action.STEM_TOKEN_MINT -> R.string.capped_mint_amount
                Action.STEM_TOKEN_BURN -> R.string.capped_burn_amount
                else -> R.string.capped_send_amount
            })
            ReviewRow(label, tokenAmount(checkNotNull(token)), emphasized = true)
            if (plan.action != Action.STEM_TOKEN_SEND) CappedSupplyFacts(supply)
            if (plan.review.getString("amount") != "0") {
                val capacityLabel = stringResource(if (plan.action == Action.STEM_TOKEN_CREATE) R.string.capped_locked_capacity else R.string.carried_capacity)
                ReviewRow(capacityLabel, ckbAmount(plan.review.getString("amount")))
            }
        } else if (message != null) {
            ReviewRow(stringResource(R.string.message), message.getString("payload"))
            if (plan.action == Action.INTERCELL_CKB_RECEIVE) {
                ReviewRow("Stem sender Lock hash", message.getString("sender"))
                ReviewRow("CKB mailbox Type hash", message.getString("receiver"))
                ReviewRow("Verified Stem state", "Block ${plan.review.getLong("source_proof_height")}")
                ReviewRow("Confirmed CKB checkpoint", "Covers Stem block ${plan.review.getLong("source_checkpoint")}")
            } else {
                ReviewRow("Source mailbox Type hash", message.getString("sender"))
                ReviewRow("Stem recipient Lock hash", message.getString("receiver"))
            }
            val topUp = message.getString("top_up")
            if (topUp != "0") ReviewRow("Capacity added to the mailbox", capacity(topUp) + " CKB")
        } else if (plan.action.marketTrade) {
            MarketTerms(plan.review.getJSONObject("market"), plan.review.getJSONObject("terms"))
            ReviewRow("Quote verified at Stem block", plan.review.getLong("height").toString())
            ReviewRow("Expires before Stem block", plan.review.getLong("expires").toString())
        } else if (plan.action.rewards) {
            ReviewRow("Previously accrued", capacity(plan.review.getString("balance")) + " CKB")
            ReviewRow("New earnings", capacity(plan.review.getString("earnings")) + " CKB")
            if (plan.action == Action.STAKE_REDEEM) ReviewRow("CKB payout", capacity(plan.review.getString("amount")) + " CKB")
        } else if (stake != null) {
            StakeDetails(stake)
            if (plan.review.getString("amount") != "0") {
                ReviewRow("Principal", capacity(plan.review.getString("amount")) + " CKB")
            }
        } else if (spore != null) {
            SporeMetadata(SporeIdentity.read(spore))
            if (plan.action == Action.SPORE_IMPORT) ReviewRow("Mapped Cell capacity", capacity(plan.review.getString("amount")) + " CKB")
        } else if (plan.action == Action.INTERCELL) ReviewRow(stringResource(R.string.message), plan.request.getString("payload"))
        else {
            if (token != null) {
                ReviewRow(stringResource(R.string.token_amount), tokenAmount(token), emphasized = true)
                if (plan.action != Action.VAULT_PAYOUT) {
                    ReviewRow(stringResource(R.string.token_change), tokenAmount(token, token.change))
                }
            }
            val amountLabel = when {
                funding?.optBoolean("maximum") == true -> stringResource(R.string.max_amount)
                token != null -> stringResource(R.string.carried_capacity)
                else -> stringResource(R.string.amount)
            }
            ReviewRow(amountLabel, ckbAmount(plan.review.getString("amount")), emphasized = token == null)
        }
        if (stake == null && !plan.action.marketTrade && plan.action != Action.INTERCELL_CKB_RECEIVE) {
            val recipientLabel = when {
                plan.action.cappedToken && plan.action != Action.STEM_TOKEN_SEND -> stringResource(R.string.capped_issuing_account)
                plan.action.nativeCollectible && plan.action != Action.STEM_COLLECTIBLE_SEND -> stringResource(R.string.collectible_creator_account)
                plan.action == Action.INTERCELL -> "CKB mailbox Type hash"
                else -> stringResource(R.string.recipient)
            }
            ReviewRow(recipientLabel, plan.recipient, identifier = true)
        }
        if (funding != null) {
            val inputs = plan.review.getJSONArray("inputs").length()
            ReviewRow(stringResource(R.string.funding_cells), inputs.toString())
        }
        ReviewRow(stringResource(R.string.network_fee), ckbAmount(plan.review.getString("fee")))
        if (supply != null) CappedTokenIdentity(supply)
        if (collectible != null) DetailsDisclosure(stringResource(R.string.collectible_metadata)) { CollectibleMetadata(collectible) }
        if (appOrigin != null) Text(stringResource(R.string.uses_site_broadcast), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!plan.action.rewards) {
            DetailsDisclosure(stringResource(R.string.transaction_details)) {
                ReviewRow(if (plan.action.marketTrade) "Fee Cell refund" else stringResource(R.string.change_returned),
                    ckbAmount(plan.review.getString("change")))
                ReviewRow(stringResource(R.string.inputs), plan.review.getJSONArray("inputs").length().toString())
                if (funding != null || appOrigin != null) {
                    for (point in plan.review.getJSONArray("inputs").objects()) {
                        ReviewRow(stringResource(R.string.input_outpoint), "${point.getString("tx_hash")}:${hexLong(point.getString("index"))}", identifier = true)
                    }
                }
                if (supply != null) {
                    ReviewRow("Token decimals", supply.decimals.toString())
                    if (supply.uri.isNotBlank()) ReviewRow("Metadata link", supply.uri)
                    ReviewRow("Stem token Type hash", supply.id, identifier = true)
                } else if (token != null) {
                    ReviewRow(stringResource(R.string.review_original_type_hash, token.symbol), token.id, identifier = true)
                }
            }
        }
        if (plan.action == Action.DEPOSIT) Text("Your balance on Stem updates after the deposit is confirmed.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (plan.action == Action.WITHDRAW) Text("You can collect your CKB once the withdrawal is ready.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        plan.vaultSource?.let { source ->
            ReviewRow("Stem withdrawal", source.id)
            ReviewRow("Confirmed CKB checkpoint", "Covers Stem block ${plan.height}")
            Text("The network fee comes from your CKB balance. The beneficiary receives the full withdrawal.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (plan.action == Action.INTERCELL) Text("The message is public after Stem certifies it.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (plan.action == Action.SPORE_DEPOSIT) Text("Import on Stem with guardian votes for this deposit’s CKB mailbox.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (plan.action == Action.SPORE_RETURN) Text("A relayer restores the original CKB Spore after the checkpoint confirms.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Alert(model.error)
    }
}

@Composable
private fun MarketTerms(market: JSONObject, terms: JSONObject, showVenue: Boolean = true) {
    val base = market.getString("base")
    val quote = market.getString("quote")
    if (showVenue) ReviewRow(stringResource(R.string.market_venue), market.getString("name"))
    val locale = walletLocale()
    when (terms.getString("operation")) {
        "swap" -> {
            val amount = localizedDecimal(terms.getString("amount"), locale)
            val sold = terms.getString("sold")
            val expected = localizedDecimal(terms.getString("expected"), locale)
            val bought = terms.getString("bought")
            val minimum = localizedDecimal(terms.getString("minimum"), locale)
            ReviewRow(stringResource(R.string.market_sell), stringResource(R.string.market_units, amount, sold))
            ReviewRow(stringResource(R.string.market_quoted_output), stringResource(R.string.market_units, expected, bought))
            ReviewRow(stringResource(R.string.market_minimum_output), stringResource(R.string.market_units, minimum, bought))
        }
        "place" -> {
            val ask = terms.getBoolean("ask")
            val size = localizedDecimal(terms.getString("size"), locale)
            val price = localizedDecimal(terms.getString("price"), locale)
            val collateral = localizedDecimal(terms.getString("collateral"), locale)
            val filled = localizedDecimal(terms.getString("filled"), locale)
            ReviewRow(stringResource(if (ask) R.string.market_sell_size else R.string.market_buy_size), stringResource(R.string.market_units, size, base))
            ReviewRow(stringResource(R.string.market_limit_price), stringResource(R.string.market_price_units, price, quote, base))
            ReviewRow(stringResource(R.string.market_max_collateral), stringResource(R.string.market_units, collateral, if (ask) base else quote))
            ReviewRow(stringResource(R.string.market_estimated_fill), stringResource(R.string.market_fill_units, filled, size, base))
        }
        "cancel" -> {
            val size = localizedDecimal(terms.getString("size"), locale)
            val price = localizedDecimal(terms.getString("price"), locale)
            ReviewRow(stringResource(R.string.market_cancel_resting_order), "#${terms.getString("order")}")
            ReviewRow(stringResource(R.string.market_remaining_quote), stringResource(R.string.market_remaining_units, size, base, price, quote))
        }
    }
}

@Composable
private fun StakeDetails(value: org.json.JSONObject) {
    ReviewRow(stringResource(R.string.watch_stake_validator_key), value.getString("validator"), identifier = true)
    value.optString("owner_address").takeIf { it.isNotBlank() }?.let {
        ReviewRow(stringResource(R.string.stake_beneficiary), it, identifier = true)
    }
    ReviewRow(stringResource(R.string.stake_registry_sequence), value.getLong("registry_sequence").toString())
    if (!value.isNull("epoch")) ReviewRow(stringResource(R.string.stake_target_epoch), value.getLong("epoch").toString())
    if (!value.isNull("commission_bps")) ReviewRow(stringResource(R.string.stake_commission_bps), value.getInt("commission_bps").toString())
    if (!value.isNull("identity")) ReviewRow(stringResource(R.string.watch_stake_delegation_id), value.getString("identity"), identifier = true)
    if (value.getString("locked_capacity") != "0")
        ReviewRow(stringResource(R.string.stake_capacity_locked), stakeAmount(value.getString("locked_capacity")))
    if (value.getString("returned") != "0")
        ReviewRow(stringResource(R.string.stake_capacity_returned), stakeAmount(value.getString("returned")))
    if (value.getString("registry_top_up") != "0")
        ReviewRow(stringResource(R.string.stake_registry_top_up), stakeAmount(value.getString("registry_top_up")))
}

@Composable
internal fun ReviewRow(label: String, value: String, valueLines: Int? = null,
    identifier: Boolean = false, canCopy: Boolean = identifier, emphasized: Boolean = false,
    details: List<String> = emptyList(), modifier: Modifier = Modifier, copySubject: String = label) {
    val context = LocalContext.current
    val copyDescription = stringResource(R.string.copy_named, copySubject)
    Row(modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            SelectionContainer {
                Text(value, color = MaterialTheme.colorScheme.onSurface,
                    style = when {
                        identifier -> MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
                        emphasized -> MaterialTheme.typography.headlineLarge
                        else -> MaterialTheme.typography.bodyLarge
                    },
                    minLines = valueLines ?: 1, maxLines = valueLines ?: Int.MAX_VALUE, overflow = TextOverflow.Ellipsis)
            }
            details.forEach { Text(it, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium) }
        }
        if (identifier) {
            var copied by remember(value) { mutableStateOf(false) }
            val copiedLabel = stringResource(R.string.wallet_copied)
            LaunchedEffect(copied) {
                if (copied) {
                    kotlinx.coroutines.delay(1400)
                    copied = false
                }
            }
            WalletIconButton(enabled = canCopy, modifier = Modifier.semantics {
                if (copied) {
                    stateDescription = copiedLabel
                    liveRegion = LiveRegionMode.Polite
                }
            }, onClick = {
                val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText(copySubject, value))
                copied = true
            }) {
                WalletGlyph(if (copied) R.drawable.stemkey_ic_check else R.drawable.stemkey_ic_copy, description = copyDescription)
            }
        }
    }
}

@Immutable
private data class ActivityReceipt(val id: String, val title: String, val detail: String, val phase: ReceiptPhase,
    val tradeStatus: String?)

@Composable
private fun Receipt.row(asset: ActivityAsset? = null): ActivityReceipt {
    val tradeStatus = when {
        !action.marketTrade -> null
        marketOutcome == "rejected" -> stringResource(R.string.market_trade_rejected)
        else -> ""
    }
    val detail = if (asset == null) amountLabel() else {
        val quantity = asset.recordedQuantity(this)
        val precision = quantity?.decimals
        val display = if (precision == null) asset else asset.copy(decimals = precision, rawUnits = false)
        activityAmount(quantity?.units, display, signed = quantity?.net == true)
    }
    return ActivityReceipt(id, actionLabel(), detail, phase, tradeStatus)
}

@Composable
internal fun AssetReceiptRow(receipt: Receipt, open: () -> Unit) = ReceiptRow(receipt.row(), open = open)

@Composable
internal fun ActivityFeed(entries: List<Receipt>, modifier: Modifier, scroll: LazyListState, open: (String) -> Unit) {
    ActivityTimeline(entries.map { ActivityListItem.Local(it) }, modifier, scroll, stringResource(R.string.no_transactions),
        openReceipt = { open(it.id) })
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ActivityTimeline(
    entries: List<ActivityListItem>,
    modifier: Modifier,
    scroll: LazyListState,
    empty: String?,
    openReceipt: (Receipt) -> Unit,
    openIndexed: (IndexedActivity) -> Unit = {},
    asset: ActivityAsset? = null,
    back: (() -> Unit)? = null,
    accountNames: Map<Int, String> = emptyMap(),
    selectedKey: String? = null,
    groupingKey: Any? = null,
    pendingPage: Boolean = false,
    backLabel: String? = null,
    assetSubtitle: String? = null,
    extraItems: LazyListScope.() -> Unit = {},
    headerAction: (@Composable () -> Unit)? = null,
    pinnedControls: (@Composable () -> Unit)? = null,
    controls: (@Composable () -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
) {
    val zone = ZoneId.systemDefault()
    var previousPlacements by remember(groupingKey, zone) { mutableStateOf<Map<String, ActivityPlacement>>(emptyMap()) }
    val placements = remember(entries, zone, previousPlacements) { activityPlacements(entries, zone, previousPlacements) }
    SideEffect { previousPlacements = placements }
    val sections = remember(entries, placements) { activitySections(entries, placements) }
    val today = LocalDate.now(zone)
    val locale = walletLocale()
    val dates = remember(locale) { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale) }
    val header: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).testTag("activity-list-header")) {
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    if (pendingPage && back != null) PageHeading(stringResource(R.string.activity_pending),
                        backLabel = stringResource(R.string.back_assets), back = back)
                    else if (asset?.ckbCellCount == true) {
                        val title = stringResource(R.string.ckb_holding_activity)
                        if (back == null) Heading(title)
                        else PageHeading(title, asset.label, backLabel ?: stringResource(R.string.back_assets), back = back)
                    }
                    else if (asset == null || back == null) Heading(stringResource(R.string.activity), compact = pinnedControls != null)
                    else PageHeading(stringResource(R.string.asset_activity, asset.label), assetSubtitle,
                        backLabel = backLabel ?: stringResource(R.string.back_asset), back = back)
                }
                headerAction?.invoke()
            }
            if (pinnedControls != null) {
                pinnedControls()
                HorizontalDivider(Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
    LazyColumn(modifier.testTag("wallet-activity"), state = scroll, contentPadding = PaddingValues(PageGutter, 12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (pinnedControls != null) stickyHeader(key = "activity-header") { header() }
        else item(key = "activity-header") { header() }
        if (controls != null) item(key = "activity-controls") { controls() }
        extraItems()
        if (entries.isEmpty() && empty != null) item(key = "activity-empty") { Text(empty, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        for ((section, rows) in sections) {
            if (!pendingPage || !section.pending) item(key = "activity-section-${section.pending}-${section.day}") {
                val title = when {
                    section.pending -> {
                        val stillPending = rows.count { it is ActivityListItem.Local && it.receipt.pending }
                        stringResource(when (stillPending) {
                            rows.size -> R.string.activity_pending
                            0 -> R.string.activity_recently_updated
                            else -> R.string.activity_pending_and_updated
                        })
                    }
                    section.day == null -> stringResource(R.string.activity_no_date)
                    section.day == today -> stringResource(R.string.activity_today)
                    section.day == today.minusDays(1) -> stringResource(R.string.activity_yesterday)
                    else -> dates.format(section.day)
                }
                Text(title, Modifier.padding(top = 12.dp, bottom = 2.dp).semantics { heading() }, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            items(rows, key = ActivityListItem::key) { entry ->
                when (entry) {
                    is ActivityListItem.Local -> {
                        val row = entry.receipt.row(asset)
                        ActivityReceiptRow(row, entry.direction, accountNames[entry.receipt.accountIndex], entry.key == selectedKey) {
                            openReceipt(entry.receipt)
                        }
                    }
                    is ActivityListItem.Chain -> IndexedActivityRow(entry.indexed, asset, entry.key == selectedKey,
                        showAccount = accountNames.isNotEmpty(), receipt = entry.walletReceipt) { openIndexed(entry.indexed) }
                }
            }
        }
        if (footer != null) item(key = "activity-footer") { footer() }
    }
}

@Composable
private fun ReceiptPhase.color(): Color = when (this) {
    ReceiptPhase.EXPIRED, ReceiptPhase.REJECTED -> MaterialTheme.colorScheme.error
    ReceiptPhase.SETTLED -> MaterialTheme.colorScheme.tertiary
    ReceiptPhase.CKB_CONFIRMED, ReceiptPhase.CERTIFIED, ReceiptPhase.CHECKPOINTED -> MaterialTheme.colorScheme.primary
    ReceiptPhase.READY, ReceiptPhase.SUBMITTED, ReceiptPhase.ACCEPTED -> MaterialTheme.colorScheme.onSurfaceVariant
}

private val ReceiptPhase.attentionGlyph: Int?
    get() = when (this) {
        ReceiptPhase.READY -> R.drawable.stemkey_ic_warning
        ReceiptPhase.EXPIRED -> R.drawable.stemkey_ic_timer
        ReceiptPhase.REJECTED -> R.drawable.stemkey_ic_x_circle
        else -> null
    }

private val ReceiptPhase.statusGlyph: Int
    get() = attentionGlyph ?: when (this) {
        ReceiptPhase.ACCEPTED -> R.drawable.stemkey_ic_clock
        ReceiptPhase.SUBMITTED -> R.drawable.stemkey_ic_paper_plane_tilt
        else -> R.drawable.stemkey_ic_check_circle
    }

@Composable
private fun Receipt.amountLabel(): String {
    val locale = walletLocale()
    fun ckb(units: String) = "${localizedDecimal(capacity(units), locale)} CKB"
    return councilTreasuryMotion()?.getString("title") ?: when {
        governance != null -> JSONObject(governance).let { entry ->
            entry.optString("title").ifBlank { entry.getJSONObject("community").getString("name") }
        }
        action.marketTrade -> recipient
        action == Action.INTERCELL || action == Action.INTERCELL_CKB_RECEIVE -> "Stem → CKB"
        action == Action.INTERCELL_CKB || action == Action.INTERCELL_RECEIVE -> "CKB → Stem"
        token != null -> "${localizedDecimal(decimalUnits(token.amount, token.decimals), locale)} ${token.symbol}"
        spaceAsset != null -> checkNotNull(paymentAssetLabel(org.json.JSONObject(spaceAsset), locale))
        collectible != null -> org.json.JSONObject(collectible).getString("name")
        spore != null -> org.json.JSONObject(spore).getString("label")
        stake != null && amount == "0" -> org.json.JSONObject(stake).getString("returned").let {
            if (it == "0") shortAssetId(recipient) else ckb(it)
        }
        else -> ckb(amount)
    }
}

private fun Receipt.councilTreasuryMotion() = spaceMotion?.let { org.json.JSONObject(it) }?.takeIf {
    it.optString("kind") in setOf("resolution", "policy")
}

@Composable
internal fun Receipt.actionLabel(): String = governance?.let {
    stringResource(GovernanceOperation.read(JSONObject(it).getString("operation")).title)
} ?: when (spaceMotion?.let { org.json.JSONObject(it).optString("kind") }) {
    "resolution" -> stringResource(R.string.council_resolution)
    "policy" -> stringResource(R.string.council_rule_change)
    "payment" -> stringResource(R.string.council_payment)
    else -> localizedPayment(action, token, singleBatchRecipient = remember(batch) { singleBatchRecipient() != null })
}

internal fun shortAssetId(id: String) = "${id.take(10)}…${id.takeLast(6)}"

@Composable
private fun ActivityReceiptRow(receipt: ActivityReceipt, direction: ActivityDirection?, accountName: String?,
    isSelected: Boolean, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    ActivityLedgerRow("receipt-${receipt.id}", isSelected, open) {
        val attention = receipt.phase.attentionGlyph
        ActivityLeadingGlyph(attention ?: direction?.glyph, if (attention != null) receipt.phase.color() else colors.onSurfaceVariant)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(accountName ?: receipt.title, style = MaterialTheme.typography.titleMedium)
            if (accountName != null) Text(receipt.title, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        Column(Modifier.weight(.95f), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(receipt.detail, textAlign = TextAlign.End, style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"))
            Text(localizedPhase(receipt.phase), Modifier.fillMaxWidth().testTag("receipt-stage-${receipt.id}"),
                color = receipt.phase.color(), style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.End)
            receipt.tradeStatus?.let {
                Text(it, color = colors.error, minLines = 1, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun ReceiptRow(receipt: ActivityReceipt, open: () -> Unit) {
    val tag = "receipt-${receipt.id}"
    Row(Modifier.fillMaxWidth().heightIn(min = 76.dp).testTag(tag).clip(Tile)
        .background(MaterialTheme.colorScheme.surface).walletDetailLink(tag, open, role = null).padding(CardPadding),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        WalletGlyph(receipt.phase.statusGlyph, 18.dp, color = receipt.phase.color())
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(receipt.title, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleMedium)
            Text(receipt.detail, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall)
        }
        Column(Modifier.weight(.75f), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(localizedPhase(receipt.phase), Modifier.fillMaxWidth().testTag("receipt-stage-${receipt.id}"),
                color = receipt.phase.color(), textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelMedium)
            receipt.tradeStatus?.let {
                Text(it, color = MaterialTheme.colorScheme.error, minLines = 1, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun ReceiptView(model: WalletModel, item: Receipt, modifier: Modifier, networkSettings: () -> Unit,
    networkStatus: NetworkStatus, repeat: (Receipt) -> Unit, openFreshSwap: (String) -> Unit,
    embedded: Boolean = false, backLabel: String? = null, returnToSupply: Boolean = false, open: (String?) -> Unit) {
    val allAccounts = model.displayingAllAccountReceipt
    var assetActivity by remember(item.id, item.network, allAccounts, model.accounts.selectedIndex) { mutableStateOf<ActivityAsset?>(null) }
    val presentation = rememberSaveableStateHolder()
    val chosenAsset = assetActivity
    if (chosenAsset != null) {
        LinkedAssetActivity(model, chosenAsset, item.activityChain, allAccounts, modifier, embedded,
            stringResource(R.string.back_receipt), fixedChain = item.activityChain, sourceReceiptId = item.id) {
            assetActivity = null
        }
        return
    }
    val historyAssets = remember(item, model.profile) { model.receiptActivityAssets(item) }
    val actionsEnabled = model.receipt(item.id) != null
    val accountName = if (item.accountIndex != model.accounts.selectedIndex) {
        model.accounts.entries.getOrNull(item.accountIndex)?.displayName()
    } else null
    val pendingPayout = if (actionsEnabled && item.action.paysVault && !item.settled) {
        remember(model, item.id, item.network) {
            derivedStateOf(structuralEqualityPolicy()) {
                model.activeReceipts().firstOrNull {
                    it.action == Action.VAULT_PAYOUT && it.sourceReceipt == item.id && it.pending
                }?.id
            }
        }.value
    } else null
    val repeatPayment: (() -> Unit)? = if (actionsEnabled && model.canRepeatPayment(item)) ({ repeat(item) }) else null
    val freshSwap = if (actionsEnabled && item.freshMarketSwap(model.markets) != null) ({ openFreshSwap(item.id) }) else null
    val chain = if (item.action.ckbSource) RecipientChain.CKB else RecipientChain.STEM
    presentation.SaveableStateProvider(item.id) {
        ReceiptDetails(item, modifier, model.busy, model.error.takeIf { actionsEnabled }, pendingPayout,
            open, model::retry, model::verifyDelivery, model::reviewVaultPayout, repeatPayment, model.explorers(),
            actionsEnabled = actionsEnabled, accountName = accountName,
            onRecheck = if (actionsEnabled && item.canRecheck) ({ model.recheckReceipt(item.id) }) else null,
            recheckStatus = model.receiptRecheck?.takeIf { it.id == item.id && actionsEnabled }?.status,
            networkName = model.profile?.optString("name")?.takeUnless { embedded }.orEmpty(),
            networkSettings = networkSettings.takeUnless { embedded }, networkStatus = networkStatus.label,
            embedded = embedded, freshSwap = freshSwap, backLabel = backLabel, returnToSupply = returnToSupply,
            paymentIdentity = { address -> recipientIdentity(model, chain, address) },
            paymentContact = { address ->
                if (actionsEnabled && item.spaceProposal == null && (item.action.directRecipientPayment || item.action.batchPayment)) {
                    RecipientContactActions(model, chain, address)
                }
            }, assetHistory = { ReceiptAssetLinks(historyAssets, item.activityChain, !model.busy) { assetActivity = it } })
    }
}

@Composable
private fun ReceiptAssetLinks(assets: List<ActivityAsset>, chain: ActivityChain, enabled: Boolean, open: (ActivityAsset) -> Unit) {
    if (assets.isEmpty()) return
    val entries: @Composable () -> Unit = {
        for (asset in assets) {
            val label = if (assets.count { it.label == asset.label } > 1) {
                "${asset.label} · ${shortAssetId(asset.typeHash(chain) ?: asset.id)}"
            } else asset.label
            WalletTextButton(onClick = { open(asset) }, enabled = enabled, icon = R.drawable.stemkey_ic_list_bullets,
                modifier = Modifier.testTag("receipt-asset-activity-${asset.id}")) {
                Text(stringResource(R.string.asset_activity, label))
            }
        }
    }
    if (assets.size == 1) entries() else DetailsDisclosure(stringResource(R.string.watch_view_asset_activity)) { entries() }
}

@Composable
private fun MarketReceiptSummary(item: Receipt, accountName: String?, embedded: Boolean, enabled: Boolean,
    freshSwap: (() -> Unit)?, backLabel: String?, close: () -> Unit) {
    val certified = item.certified != null
    val failed = item.marketOutcome == "rejected" || item.rejected != null
    val title = when {
        item.marketOutcome == "applied" -> stringResource(when (item.action) {
            Action.MARKET_SWAP -> R.string.market_swap_executed
            Action.MARKET_PLACE -> R.string.market_order_accepted
            else -> R.string.market_order_canceled
        })
        item.marketOutcome == "rejected" -> stringResource(R.string.market_trade_rejected)
        item.phase == ReceiptPhase.EXPIRED -> stringResource(R.string.market_quote_expired)
        else -> localizedPhase(item.phase)
    }
    val description = when {
        item.marketOutcome == "rejected" -> R.string.market_rejected_detail
        item.phase == ReceiptPhase.EXPIRED -> R.string.market_expired_detail
        !certified && !failed -> R.string.market_wait_execution
        else -> null
    }
    val subtitle = listOfNotNull(item.recipient, accountName).joinToString(" · ")
    if (embedded) ActivityDetailHeading(title, subtitle, enabled, backLabel, close)
    else PageHeading(title, subtitle, backLabel ?: stringResource(R.string.back_link), enabled, close)
    description?.let {
        Text(stringResource(it), color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (failed && description == null) Alert(item.rejected)
    ReviewRow(stringResource(if (certified) R.string.market_charged_fee else R.string.market_quoted_fee),
        "${localizedDecimal(capacity(item.fee), walletLocale())} CKB")
    if (freshSwap != null) Secondary(stringResource(R.string.market_start_fresh_quote), enabled,
        icon = R.drawable.stemkey_ic_arrows_clockwise, action = freshSwap)
}

@Composable
internal fun ReceiptDetails(
    item: Receipt,
    modifier: Modifier,
    busy: Boolean,
    error: String?,
    pendingPayout: String?,
    open: (String?) -> Unit,
    retry: (String) -> Unit,
    verifyDelivery: (String, String) -> Unit,
    reviewPayout: (String, String, String) -> Unit,
    repeatPayment: (() -> Unit)? = null,
    explorers: WalletExplorers? = null,
    actionsEnabled: Boolean = true,
    accountName: String? = null,
    onRecheck: (() -> Unit)? = null,
    recheckStatus: ReceiptRecheckStatus? = null,
    networkName: String = "",
    networkSettings: (() -> Unit)? = null,
    networkStatus: Int? = null,
    embedded: Boolean = false,
    paymentIdentity: @Composable (String) -> String? = { null },
    paymentContact: @Composable (String) -> Unit = {},
    assetHistory: @Composable () -> Unit = {},
    freshSwap: (() -> Unit)? = null,
    backLabel: String? = null,
    returnToSupply: Boolean = false,
) {
    var deliveryHash by rememberSaveable(item.network, item.id) { mutableStateOf("") }
    var payoutFee by rememberSaveable(item.network, item.id) { mutableStateOf("0.001") }
    var payoutFile by remember(item.network, item.id) { mutableStateOf("") }
    var fileError by remember(item.network, item.id) { mutableStateOf<String?>(null) }
    val canRetry = actionsEnabled && item.pending && item.canRetry
    val checking = recheckStatus == ReceiptRecheckStatus.CHECKING
    val payoutReady = item.checkpoint != null && item.withdrawalTicket != null && !item.settled && item.rejected == null
    val batch = remember(item.batch) { item.batch?.let(::JSONObject) }
    val cappedSupply = remember(item.supply) { item.supply?.let { CappedToken.read(JSONObject(it)) } }
    val singleSpore = batch?.singleBatchSpore()
    val template = remember(item) { item.repeatPaymentTemplate() }
    val startFreshPayment = template?.includesUniqueAsset == true
    val repeatLabel = when {
        !startFreshPayment -> R.string.pay_again
        template.recipients.size > 1 -> R.string.payment_to_these_addresses
        else -> R.string.payment_to_this_address
    }
    val receiptTitle = singleSpore?.let { batchSporeTransferTitle(it, if (item.action.ckbSource) RecipientChain.CKB else RecipientChain.STEM) }
        ?: item.actionLabel()
    val receiptFooter: (@Composable () -> Unit)? = if (actionsEnabled && item.action.paysVault) {
        {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val payoutError = error?.takeIf { !it.contains("proof", true) && !it.contains("witness", true) }
                    ?: error?.let { "Couldn't prepare this payout. Try again or use a payout file in Payout options." }
                Alert(item.rejected ?: fileError ?: payoutError)
                VaultPayoutAction(item, pendingPayout, busy, payoutReady, payoutFee.isNotBlank(), open) {
                    reviewPayout(item.id, payoutFee, payoutFile)
                }
            }
        }
    } else if (repeatPayment != null && !embedded && !startFreshPayment) {
        { Primary(stringResource(repeatLabel), !busy, repeatPayment) }
    } else null
    Page(modifier, footer = receiptFooter, compact = embedded) {
        val accounting = item.paymentAccounting
        val paymentReceipt = item.hasPaymentDetails
        val consolidation = remember(item.consolidation) { item.consolidation?.let(::JSONObject) }
        val locale = walletLocale()
        val back = backLabel ?: stringResource(R.string.back_link)
        val compact = paymentReceipt || consolidation != null
        val legacyCapacityPayment = !compact && item.token == null && item.action in setOf(Action.CKB, Action.STEM)
        val steps = item.receiptSteps()
        val newest = steps.lastOrNull { it.done } ?: steps.first()
        if (item.action.marketTrade) {
            MarketReceiptSummary(item, accountName, embedded, !busy, freshSwap, backLabel) { open(null) }
        } else {
            if (embedded) ActivityDetailHeading(receiptTitle, accountName, enabled = !busy, closeLabel = backLabel) { open(null) }
            else if (compact) PaymentToolbar(back, networkName, !busy, { open(null) }, networkSettings, networkStatus)
            else UpLink(back, enabled = backLabel == null || !busy) { open(null) }
            if (!compact) {
                if (legacyCapacityPayment || !embedded) Text(
                    if (legacyCapacityPayment) stringResource(R.string.receipt_payment_amount) else item.actionLabel(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.titleMedium)
                Text(item.amountLabel(), style = if (embedded) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.headlineLarge,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (legacyCapacityPayment) ReviewRow(stringResource(R.string.network_fee),
                    "${localizedDecimal(capacity(item.fee), locale)} CKB")
            }
            val next = steps.drop(steps.indexOf(newest) + 1).firstOrNull { !it.done }
            CompactReceiptStatus(item, newest, next, accountName.takeUnless { embedded },
                actionLabel = receiptTitle.takeIf { compact && !embedded })
        }
        if (returnToSupply) {
            if (cappedSupply != null) CappedSupplyFacts(cappedSupply)
            WalletTextButton(onClick = { open(null) }, enabled = !busy, icon = R.drawable.stemkey_ic_arrow_left,
                modifier = Modifier.testTag("receipt-return-supply")) { Text(stringResource(R.string.capped_return_to_supply)) }
        }
        if (onRecheck != null || canRetry || recheckStatus != null) {
            Column {
                if (onRecheck != null) Secondary(
                    stringResource(if (checking) R.string.receipt_checking_status else R.string.receipt_recheck_status),
                    !busy && !checking, R.drawable.stemkey_ic_arrows_clockwise, onRecheck)
                val outcome = when (recheckStatus) {
                    ReceiptRecheckStatus.CHECKED -> R.string.receipt_status_checked.takeIf { item.pending }
                    ReceiptRecheckStatus.PARTIAL -> R.string.receipt_status_partially_checked
                    ReceiptRecheckStatus.UNAVAILABLE -> R.string.receipt_status_check_unavailable
                    else -> null
                }
                if (outcome != null) Text(stringResource(outcome), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("wallet-receipt-recheck-outcome")
                        .semantics { liveRegion = LiveRegionMode.Polite })
                if (canRetry) WalletTextButton(onClick = { retry(item.id) }, enabled = !busy && !checking,
                    icon = R.drawable.stemkey_ic_paper_plane_tilt) {
                    Text(stringResource(R.string.retry_same_transaction))
                }
            }
        }
        if (compact) {
            val confirmed = item.rejected == null && if (item.action.ckbSource) item.ckbConfirmed else item.certified != null
            accounting?.let { PaymentDebitSummary(it, Modifier.testTag("receipt-net-debit"), reviewedOnly = !confirmed) }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        if (!paymentReceipt) ReceiptStatusHistory(item, steps, newest)
        if (!compact) {
            ReviewRow(stringResource(R.string.transaction_id), item.id, identifier = true)
            ExplorerAction(explorers?.receipt(item))
        }
        item.governance?.let { GovernanceReceiptFacts(JSONObject(it)) }
        item.spaceMotion?.let { stored ->
            val motion = org.json.JSONObject(stored)
            motion.optString("details").takeIf { it.isNotEmpty() }?.let { ReviewRow("Decision", it) }
            if (motion.getString("kind") in setOf("resolution", "policy")) {
                ReviewRow(if (motion.getString("kind") == "policy") "Capacity moved to the new vault" else "Capacity returned to the council",
                    capacity(item.amount) + " CKB")
                for (asset in motion.getJSONArray("assets").objects()) {
                    ReviewRow("Asset moved", checkNotNull(paymentAssetLabel(asset)))
                }
            }
        }
        item.spaceAsset?.let { stored ->
            val asset = org.json.JSONObject(stored)
            val kind = asset.getString("kind")
            val identityLabel = when (kind) {
                "capped" -> "Stem token Type hash"
                "token" -> "Original CKB Type hash"
                "spore" -> "Spore ID"
                else -> "Collectible Type hash"
            }
            ReviewRow(identityLabel, asset.getString("id"), identifier = true)
            if (kind == "spore") ReviewRow("Content hash", asset.getString("content_hash"), identifier = true)
            ReviewRow("Carried capacity", "${capacity(item.amount)} CKB")
            if (kind in setOf("token", "capped")) {
                val change = TokenTransfer.read(asset)
                ReviewRow("Token change to the space", "${decimalUnits(change.change, change.decimals)} ${change.symbol}")
            }
        }
        if (actionsEnabled) item.sourceReceipt?.let { source ->
            WalletReceiptLink(stringResource(R.string.receipt_open_stem_withdrawal), enabled = !busy) { open(source) }
        }
        item.market?.let { runCatching { JSONObject(it) }.getOrNull() }?.let { market ->
            val venue = market.optJSONObject("venue")
            val terms = market.optJSONObject("terms")
            if (venue != null && terms != null) DetailsDisclosure(stringResource(R.string.market_quoted_terms)) {
                MarketTerms(venue, terms, showVenue = false)
            }
        }
        item.swap?.let { SwapSummary(JSONObject(it)) }
        if (item.action == Action.SPORE_DEPOSIT || item.action == Action.INTERCELL_CKB || item.action == Action.INTERCELL_CKB_RECEIVE) {
            ReviewRow("CKB mailbox OutPoint", "${item.id}:0")
        }
        item.messageId?.let { ReviewRow("Intercell message ID", it) }
        item.spore?.let { SporeMetadata(SporeIdentity.read(org.json.JSONObject(it))) }
        if (item.spaceProposal != null && item.spore != null) ReviewRow("Carried capacity", capacity(item.amount) + " CKB")
        item.token?.takeIf { accounting == null }?.let {
            if (item.supply == null) {
                ReviewRow(stringResource(if (item.action.cappedToken) R.string.capped_type_hash else R.string.asset_library_original_type),
                    it.id, identifier = true)
            }
            if (!item.action.cappedToken || item.amount != "0") ReviewRow(stringResource(R.string.carried_capacity),
                "${localizedDecimal(capacity(item.amount), locale)} CKB")
            if (item.spaceProposal != null) ReviewRow("Token change to the space", "${decimalUnits(it.change, it.decimals)} ${it.symbol}")
        }
        cappedSupply?.let { supply ->
            if (item.action != Action.STEM_TOKEN_SEND && !returnToSupply) CappedSupplyFacts(supply)
            CappedTokenIdentity(supply, explorers, browseMetadata = true)
        }
        item.collectible?.let {
            val summary = org.json.JSONObject(it)
            val asset = NativeCollectible.read(summary)
            CollectibleRuleRevision(asset)
            if (item.action == Action.STEM_COLLECTIBLE_EDIT && summary.has("previous")) {
                DetailsDisclosure(stringResource(R.string.collectible_content_changes)) {
                    CollectibleRevisionChanges(summary, asset, showHeading = false)
                }
            }
            DetailsDisclosure(stringResource(R.string.collectible_metadata), shortAssetId(asset.id)) {
                CollectibleMetadata(asset, explorers = explorers, browseMetadata = true)
            }
        }
        if (paymentReceipt) {
            if (batch != null) {
                BatchPaymentSummary(batch, accounting, "receipt", showCarriedCapacity = false,
                    contactActions = paymentContact, identity = paymentIdentity)
            } else {
                val payment = checkNotNull(accounting)
                val token = item.token?.encode()?.put("kind", "token")
                val amounts = paymentRecipientAmounts(item.amount, listOfNotNull(token), payment.assets)
                val columns = rememberAmountColumns(amounts.values(showCarriedCapacity = true), MaterialTheme.typography.bodySmall)
                PaymentRecipientSummary(item.recipient, stringResource(R.string.recipient), paymentIdentity(item.recipient),
                    amounts, columns, item.recipient in payment.returnsToSigner, "receipt-recipient-address-1",
                    Modifier.testTag("receipt-recipient-1"), addressActions = { paymentContact(item.recipient) })
            }
            ReceiptStatusHistory(item, steps, newest)
            val funding = accounting?.funding
            if (funding != null) PaymentFundingSection(funding)
            DetailsDisclosure(stringResource(R.string.transaction_details)) {
                if (batch != null) BatchOutputDetails(item, batch)
                ReviewRow(stringResource(R.string.transaction_id), item.id, identifier = true)
                ExplorerAction(explorers?.receipt(item))
                if (funding != null) ReviewRow(stringResource(R.string.change_returned),
                    "${localizedDecimal(capacity(funding.change), locale)} CKB")
                if (batch != null) {
                    PaymentBatchChange(batch)
                    BatchAssetIdentifiers(batch, accounting?.assets.orEmpty())
                } else if (accounting != null) {
                    PaymentTokenDetails(item.token, accounting)
                }
            }
        } else if (consolidation != null) {
            ReviewRow(stringResource(R.string.funding_capacity_after_fee), item.amountLabel(), emphasized = true)
            ReviewRow(stringResource(R.string.network_fee), "${localizedDecimal(capacity(item.fee), locale)} CKB")
            Text(stringResource(R.string.funding_outputs_stay), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall)
            ConsolidationSummary(consolidation, item.id, JSONArray(item.inputs).objects())
            DetailsDisclosure(stringResource(R.string.transaction_details)) {
                ReviewRow(stringResource(R.string.wallet_address), item.recipient, identifier = true)
                ReviewRow(stringResource(R.string.transaction_id), item.id, identifier = true)
                ExplorerAction(explorers?.receipt(item))
            }
        } else if (item.stake != null) StakeDetails(org.json.JSONObject(item.stake))
        else if (item.action.directRecipientPayment && item.recipient.isNotBlank()) {
            val label = paymentIdentity(item.recipient) ?: stringResource(R.string.recipient)
            Text(label, style = MaterialTheme.typography.titleMedium)
            PaymentRecipientAddress(item.recipient, stringResource(R.string.recipient), "receipt-recipient-address-1") {
                paymentContact(item.recipient)
            }
        }
        else if (!item.action.marketTrade) ReviewRow(stringResource(if (item.action.consolidation) R.string.returned_account else R.string.recipient),
            item.recipient, identifier = true)
        if (!paymentReceipt && consolidation == null && !item.action.marketTrade && !legacyCapacityPayment) {
            ReviewRow(stringResource(R.string.fee), capacity(item.fee) + " CKB")
        }
        assetHistory()
        if (repeatPayment != null && (embedded || startFreshPayment)) WalletTextButton(onClick = repeatPayment, enabled = !busy,
            icon = if (startFreshPayment) R.drawable.stemkey_ic_pencil_simple else null) {
            Text(stringResource(repeatLabel))
        }
        if (item.action.paysVault) {
            ReviewRow("CKB payout transaction", item.releaseHash ?: if (item.settled) "Settlement verified" else "Awaiting payout",
                valueLines = 3, identifier = true, canCopy = item.releaseHash != null)
            if (actionsEnabled && payoutReady && pendingPayout == null) DetailsDisclosure("Payout options") {
                val attach = rememberWalletFile(128 * 1024, { payoutFile = it }, { fileError = it })
                Field("CKB payout fee", payoutFee, { payoutFee = it }, type = KeyboardType.Decimal)
                Secondary(if (payoutFile.isEmpty()) "Use a payout file" else "Replace payout file", !busy, attach)
                if (payoutFile.isNotEmpty()) WalletTextButton(onClick = { payoutFile = "" }, enabled = !busy) { Text("Remove file") }
            }
        } else if (item.action == Action.SPORE_RETURN) {
            ReviewRow("CKB release transaction", item.releaseHash ?: "Awaiting release", valueLines = 3,
                identifier = true, canCopy = item.releaseHash != null)
        } else if (item.action == Action.INTERCELL && actionsEnabled) {
            Field("CKB relay transaction ID", item.releaseHash ?: deliveryHash, { if (!item.settled) deliveryHash = it })
            Secondary(if (item.settled) "CKB delivery verified" else "Verify CKB delivery",
                item.checkpoint != null && !item.settled && deliveryHash.isNotBlank() && !busy) {
                verifyDelivery(item.id, deliveryHash)
            }
        }
        if (item.settled) item.releaseHash?.let {
            ExplorerAction(explorers?.transaction(RecipientChain.CKB, it), stringResource(R.string.view_ckb_delivery_explorer))
        }
        if (!item.action.paysVault && item.rejected == null) Alert(error)
    }
}

@Composable
private fun VaultPayoutAction(item: Receipt, pending: String?, busy: Boolean, ready: Boolean, hasFee: Boolean,
    open: (String?) -> Unit, review: () -> Unit) {
    val focus = LocalFocusManager.current
    val label = when {
        item.settled -> "CKB payout settled"
        item.rejected != null -> "CKB payout unavailable"
        ready && pending != null -> "Track CKB payout"
        ready -> "Pay out on CKB"
        item.checkpoint == null -> "Waiting for CKB"
        else -> "Preparing your CKB payout"
    }
    Box(Modifier.testTag("wallet-vault-payout-action")) {
        Primary(label, !busy && ready && (pending != null || hasFee)) {
            focus.clearFocus()
            if (pending != null) open(pending) else review()
        }
    }
}

@Composable
private fun CompactReceiptStatus(item: Receipt, newest: ReceiptStep, next: ReceiptStep?, accountName: String?,
    actionLabel: String?) {
    val rejected = item.rejected
    val title = stringResource(when {
        rejected != null -> R.string.receipt_rejected
        newest.label == "Accepted" -> R.string.receipt_node_accepted
        else -> newest.title
    })
    val state = stringResource(when {
        rejected != null -> R.string.receipt_rejected
        !newest.done -> R.string.receipt_submission_unknown
        item.pending && !item.settled -> R.string.receipt_in_progress
        else -> R.string.receipt_complete
    })
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (actionLabel != null) Text(actionLabel, color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
        Column(Modifier.fillMaxWidth().testTag("wallet-milestone:${if (rejected == null) newest.label else "Rejected"}")
            .semantics(mergeDescendants = true) { stateDescription = state },
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val ink = item.phase.color()
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WalletGlyph(item.phase.statusGlyph, 18.dp, color = ink)
                Text(title, color = ink, style = MaterialTheme.typography.titleMedium)
            }
            val detail = when {
                rejected != null -> localizedWalletError(rejected)
                !newest.done -> stringResource(R.string.receipt_submission_unknown_hint)
                newest.label == "Accepted" && next?.label == "CKB confirmed" -> stringResource(R.string.receipt_wait_ckb_confirmation)
                next != null && item.pending && newest.label in setOf("Submitted", "Accepted") -> next.detail
                else -> newest.detail
            }
            Text(detail, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        if (accountName != null) Text(accountName, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ReceiptSubmissionHistory(attempts: List<ReceiptSubmissionAttempt>) {
    val locale = walletLocale()
    val time = remember(locale) {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.MEDIUM)
            .withLocale(locale).withZone(ZoneId.systemDefault())
    }
    val count = NumberFormat.getIntegerInstance(locale)
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().testTag("wallet-submission-history"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.receipt_submission_attempts), style = MaterialTheme.typography.titleSmall)
        for (attempt in attempts.asReversed()) {
            val number = stringResource(R.string.receipt_attempt_number, count.format(attempt.number))
            val status = stringResource(if (attempt.acknowledged) R.string.receipt_attempt_acknowledged
                else R.string.receipt_attempt_no_acknowledgment)
            Column(Modifier.testTag("wallet-submission-attempt-${attempt.number}")) {
                Text("$number · $status", style = MaterialTheme.typography.bodyMedium)
                Text(time.format(Instant.ofEpochMilli(attempt.startedAtMs)), color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun BatchOutputDetails(item: Receipt, batch: JSONObject) {
    val locale = walletLocale()
    fun ckb(units: String) = "${localizedDecimal(capacity(units), locale)} CKB"
    ReviewRow(stringResource(R.string.review_output_capacity), ckb(item.amount))
    PaymentOutputIncludesSigningAccount(item.paymentAccounting)
    ReviewRow(stringResource(R.string.fee), ckb(item.fee))
    batch.getJSONArray("recipients").objects().forEachIndexed { index, row ->
        val cells = row.getJSONArray("outputs").objects()
        val includesAssets = cells.any { it.paymentAssetKey() != null }
        val outputs = cells.mapNotNull { output ->
            val label = if (includesAssets && output.optString("kind") == "capacity") stringResource(R.string.payment_recipient_ckb_transfer)
                else paymentAssetLabel(output, locale) ?: return@mapNotNull null
            val units = output.optString("capacity").takeIf { it.toBigIntegerOrNull()?.signum() == 1 } ?: return@mapNotNull null
            "$label · ${ckb(units)}"
        }
        if (outputs.isNotEmpty()) {
            val recipient = stringResource(R.string.numbered_recipient, index + 1)
            val mixed = includesAssets && cells.any { it.optString("kind") == "capacity" }
            ReviewRow(stringResource(if (mixed) R.string.receipt_recipient_capacity_total else R.string.receipt_recipient_capacity, recipient),
                ckb(row.getString("capacity")))
            for (output in outputs) Text(output, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ReceiptStatusHistory(item: Receipt, steps: List<ReceiptStep>, newest: ReceiptStep) {
    key(item.network, item.id) {
        val history = if (item.rejected == null && !item.action.marketTrade) steps.filterNot { it == newest } else steps
        if (history.isNotEmpty() || item.submissionAttempts.isNotEmpty()) DetailsDisclosure(stringResource(R.string.receipt_status_history)) {
            if (history.isNotEmpty()) ReceiptTimeline(item, history, steps.firstOrNull { !it.done }?.label)
            if (item.submissionAttempts.isNotEmpty()) ReceiptSubmissionHistory(item.submissionAttempts)
        }
    }
}

@Composable
private fun ReceiptTimeline(item: Receipt, steps: List<ReceiptStep>, activeLabel: String?) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        for ((index, step) in steps.withIndex()) {
            val unconfirmed = step.title == R.string.receipt_submission_unknown
            val current = item.rejected == null && !unconfirmed && step.label == activeLabel
            val ink = when { step.done -> colors.tertiary; current -> colors.primary; else -> colors.onSurfaceVariant }
            val state = stringResource(when {
                step.done -> R.string.receipt_complete
                unconfirmed -> R.string.receipt_submission_unknown
                current -> R.string.receipt_in_progress
                else -> R.string.receipt_pending
            })
            Row(Modifier.fillMaxWidth().testTag("wallet-milestone:${step.label}")
                .semantics(mergeDescendants = true) { stateDescription = state }
                .drawBehind {
                    val x = 9.dp.toPx()
                    val y = 17.dp.toPx()
                    if (index > 0) drawLine(colors.outlineVariant, Offset(x, 0f), Offset(x, y), 1.dp.toPx())
                    if (index < steps.lastIndex) drawLine(colors.outlineVariant, Offset(x, y), Offset(x, size.height), 1.dp.toPx())
                }.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                WalletGlyph(step.glyph, 18.dp, Modifier.background(colors.background, CircleShape), color = ink)
                Column(Modifier.weight(1f)) {
                    Text(stringResource(step.title), color = if (current) colors.primary else if (step.done) colors.onSurface else colors.onSurfaceVariant,
                        style = MaterialTheme.typography.titleMedium)
                    Text(step.detail, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

private data class ReceiptStep(val label: String, val title: Int, val detail: String, val done: Boolean) {
    val glyph get() = when {
        title == R.string.receipt_submission_unknown -> R.drawable.stemkey_ic_warning
        title == R.string.receipt_submitted -> R.drawable.stemkey_ic_paper_plane_tilt
        done -> R.drawable.stemkey_ic_check_circle
        else -> R.drawable.stemkey_ic_clock
    }
}

@Composable
private fun Receipt.receiptSteps() = buildList {
    add(ReceiptStep("Submitted", if (submitted) R.string.receipt_submitted else R.string.receipt_submission_unknown,
        stringResource(if (submitted) R.string.sent_to_network else R.string.saved_for_retry), submitted))
    add(ReceiptStep("Accepted", if (accepted) R.string.receipt_accepted else R.string.receipt_network_acceptance,
        stringResource(if (accepted) R.string.network_accepted else R.string.waiting_for_network), accepted))
    if (action.ckbSource) add(ReceiptStep("CKB confirmed",
        if (ckbConfirmed) R.string.receipt_ckb_confirmed else R.string.receipt_ckb_confirmation,
        stringResource(if (ckbConfirmed) R.string.included_ckb else R.string.waiting_for_confirmation), ckbConfirmed))
    if (action.staking || !action.ckbSource || action.hasSettlement) {
        val detail = when {
            action.staking -> certified?.let { stringResource(R.string.stake_update_block, it.toString()) } ?: stringResource(R.string.waiting_stake_update)
            action == Action.INTERCELL_CKB_RECEIVE -> certified?.let { stringResource(R.string.message_in_block, it.toString()) }
                ?: stringResource(R.string.waiting_stem_message)
            else -> certified?.let { stringResource(R.string.included_stem_block, it.toString()) } ?: stringResource(R.string.waiting_stem_confirm)
        }
        add(ReceiptStep("Certified", R.string.stem_confirmed, detail, certified != null))
    }
    if (action.hasSettlement || tracksCheckpoint) {
        add(ReceiptStep("Checkpointed", R.string.recorded_ckb,
            checkpoint?.let { stringResource(R.string.ckb_recorded_stem_block, it.toString()) }
                ?: stringResource(R.string.waiting_ckb_confirm), checkpoint != null))
    }
    if (action.returnsStakeCkb || action.hasSettlement) {
        val detail = stringResource(when {
            !settled && action.paysVault && checkpoint != null && withdrawalTicket != null -> R.string.ready_ckb_payout
            !settled -> R.string.awaiting_delivery
            action.returnsStakeCkb -> R.string.bond_returned
            action == Action.SPORE_RETURN -> R.string.spore_restored_ckb
            action == Action.STAKE_REDEEM -> R.string.stake_reward_paid
            action == Action.INTERCELL || action == Action.INTERCELL_CKB_RECEIVE -> R.string.message_delivered_ckb
            action.intercell -> R.string.message_delivered_stem
            action.creditsStem -> R.string.credited_stem
            else -> R.string.vault_paid_withdrawal
        })
        add(ReceiptStep("Settled", R.string.receipt_settled, detail, settled))
    }
}

@Composable
private fun Settings(model: WalletModel, modifier: Modifier, password: () -> Unit, backups: () -> Unit, devices: () -> Unit,
    biometric: () -> Unit, passkey: () -> Unit, messages: () -> Unit, wallets: () -> Unit, accounts: () -> Unit, network: () -> Unit,
    spaces: () -> Unit, apps: () -> Unit, pendingApprovals: Int, approvals: () -> Unit) {
    Page(modifier.testTag("settings-page")) {
        Heading(stringResource(R.string.wallet_more))
        Column(Modifier.fillMaxWidth()) {
            val count = NumberFormat.getIntegerInstance(walletLocale()).format(pendingApprovals)
            PreferenceRow(stringResource(R.string.approval_inbox), value = count.takeIf { pendingApprovals > 0 },
                enabled = !model.busy, tag = "wallet-approval-inbox", icon = R.drawable.stemkey_ic_tray, action = approvals)
            PreferenceRow(stringResource(R.string.spaces),
                enabled = !model.busy, tag = "wallet-open-spaces", icon = R.drawable.stemkey_ic_users_three, action = spaces)
            PreferenceRow(stringResource(R.string.apps), enabled = !model.busy,
                tag = "wallet-open-apps", icon = R.drawable.stemkey_ic_squares_four, action = apps)
        }
        PreferenceSection(stringResource(R.string.wallet_section)) {
            PreferenceRow(stringResource(R.string.wallets), model.walletLibrary.current?.displayName(), !model.busy, icon = R.drawable.stemkey_ic_wallet, action = wallets)
            PreferenceRow(stringResource(R.string.accounts), model.accounts.selected.displayName(), !model.busy,
                tag = "settings-accounts", icon = R.drawable.stemkey_ic_user_circle, action = accounts)
            PreferenceRow(stringResource(R.string.backups_recovery), icon = R.drawable.stemkey_ic_archive, enabled = !model.busy, action = backups)
        }
        DetailsDisclosure(stringResource(R.string.wallet_security)) {
            PreferenceRow(stringResource(R.string.paired_devices), icon = R.drawable.stemkey_ic_devices, enabled = !model.busy, action = devices)
            PreferenceRow(stringResource(R.string.biometric_unlock), icon = R.drawable.stemkey_ic_fingerprint, enabled = !model.busy, action = biometric)
            PreferenceRow(stringResource(R.string.passkey_unlock), icon = R.drawable.stemkey_ic_key, enabled = !model.busy, action = passkey)
            PreferenceRow(stringResource(R.string.change_password), icon = R.drawable.stemkey_ic_password, enabled = !model.busy, action = password)
        }
        PreferenceRow(stringResource(R.string.network), model.profile?.optString("name") ?: stringResource(R.string.no_network_connected),
            !model.busy, "settings-network", R.drawable.stemkey_ic_tree_structure, action = network)
        Alert(model.error)
        DetailsDisclosure(stringResource(R.string.preferences)) {
            LanguageEntry(!model.busy)
            AppearanceEntry(model)
        }
        DetailsDisclosure(stringResource(R.string.wallet_tools)) {
            PreferenceRow(stringResource(R.string.message_proofs), icon = R.drawable.stemkey_ic_seal_check, enabled = !model.busy, action = messages)
        }
        DetailsDisclosure(stringResource(R.string.about_wallet)) {
            Text("${stringResource(R.string.wallet_app_name)} ${BuildConfig.STEM_REVISION.take(12)}", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        WalletSecondaryButton(onClick = model::lock, enabled = !model.busy, icon = R.drawable.stemkey_ic_lock_simple) { Text(stringResource(R.string.lock_wallet)) }
    }
}

@Composable
private fun ChangePassword(model: WalletModel, modifier: Modifier, back: () -> Unit) {
    val current = rememberPasswordInput()
    val password = rememberPasswordInput()
    val confirmation = rememberPasswordInput()
    val focus = LocalFocusManager.current
    val autofill = LocalAutofillManager.current
    var changed by remember { mutableStateOf(model.passwordChanged) }
    var submitted by remember { mutableStateOf(false) }
    var committed by remember { mutableStateOf(false) }
    DisposableEffect(autofill) {
        onDispose { if (!committed) runCatching { autofill?.cancel() } }
    }
    LaunchedEffect(model.passwordChanged) {
        if (model.passwordChanged) {
            if (submitted) {
                committed = true
                runCatching { autofill?.commit() }
            }
            current.clearText()
            password.clearText()
            confirmation.clearText()
            changed = true
        }
    }
    val samePassword = password.text.isNotEmpty() && password.text.contentEquals(current.text)
    val canSave = !model.busy && !changed && current.text.isNotEmpty() && !samePassword && passwordsReady(password, confirmation)
    val save: () -> Unit = {
        if (canSave) {
            focus.clearFocus()
            submitted = true
            model.changePassword(current.text.toString(), password.text.toString(), confirmation.text.toString())
        }
    }
    val wrongPassword = model.error?.takeIf { it == WRONG_WALLET_PASSWORD }
    Page(modifier, footer = {
        if (changed) Primary(stringResource(R.string.done), action = back)
        else Primary(if (model.busy) stringResource(R.string.saving) else stringResource(R.string.save_new_password), canSave, save)
    }) {
        PageHeading(if (changed) stringResource(R.string.password_changed) else stringResource(R.string.change_password), backLabel = stringResource(R.string.back_settings), enabled = !model.busy, back = back)
        if (changed) Text(stringResource(R.string.password_unlock_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
        else {
            PasswordField(stringResource(R.string.current_password), current, enabled = !model.busy,
                error = wrongPassword, autofill = ContentType.Password, next = true, onEdit = model::dismissError)
            NewWalletPasswordFields(password, confirmation, stringResource(R.string.new_password_min), stringResource(R.string.confirm_new_password),
                enabled = !model.busy, onDone = save, additionalProblem = "Choose a different password".takeIf { samePassword },
                autofill = true, onEdit = model::dismissError)
            if (model.biometricEnabled || model.passkeyEnabled) Text(stringResource(R.string.password_removes_quick_unlock),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(R.string.password_prior_backups), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Alert(model.error.takeUnless { it == wrongPassword })
        }
    }
}

@Composable
private fun Intercell(model: WalletModel, modifier: Modifier, send: (Action) -> Unit, back: () -> Unit) {
    val context = LocalContext.current
    var id by rememberSaveable { mutableStateOf("") }
    var inbound by rememberSaveable { mutableStateOf(false) }
    Page(modifier) {
        PageHeading(stringResource(R.string.bridge_intercell), backLabel = stringResource(R.string.bridge), back = back)
        Primary(stringResource(R.string.intercell_send_mailbox), !model.busy, R.drawable.stemkey_ic_arrow_up_right) { send(Action.INTERCELL) }
        if (model.intercellMailboxes.isNotEmpty()) {
            Secondary(stringResource(R.string.intercell_send_ckb_stem), !model.busy, R.drawable.stemkey_ic_arrow_up_right) { send(Action.INTERCELL_CKB) }
            Secondary(stringResource(R.string.receive_on_chain, RecipientChain.CKB.label), !model.busy, R.drawable.stemkey_ic_arrow_down_left) { send(Action.INTERCELL_CKB_RECEIVE) }
        }
        if (model.canImportIntercell) {
            Secondary(stringResource(R.string.receive_on_chain, RecipientChain.STEM.label), !model.busy, R.drawable.stemkey_ic_arrow_down_left) { send(Action.INTERCELL_RECEIVE) }
        }
        model.intercellMailboxes.forEach { mailbox ->
            ReviewRow(stringResource(R.string.intercell_mailbox_hash, mailbox.label), mailbox.typeHash)
            WalletTextButton(icon = R.drawable.stemkey_ic_copy, onClick = {
                val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("CKB mailbox Script", mailbox.type.toString()))
            }) { Text(stringResource(R.string.intercell_copy_script, mailbox.label)) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WalletFilterChip(!inbound, { inbound = false }, { Text(stringResource(R.string.intercell_stem_outbox)) })
            WalletFilterChip(inbound, { inbound = true }, { Text(stringResource(R.string.intercell_stem_inbox)) })
        }
        Field(stringResource(R.string.intercell_message_id), id, { id = it })
        Secondary(stringResource(if (model.busy) R.string.intercell_verifying else R.string.intercell_verify),
            id.isNotBlank() && !model.busy, R.drawable.stemkey_ic_seal_check) {
            model.verifyMessage(id, inbound)
        }
        Alert(model.error)
        model.messageProof?.let {
            if (it.getBoolean("found")) {
                ReviewRow(stringResource(R.string.intercell_certified), it.getString("payload"))
                ReviewRow(stringResource(R.string.intercell_sender), it.getString("sender"))
                ReviewRow(stringResource(R.string.intercell_receiver), it.getString("receiver"))
            } else ReviewRow(stringResource(R.string.intercell_verified_absence), stringResource(R.string.intercell_missing_id))
        }
    }
}

@Composable
private fun CkbMessageForm(model: WalletModel, action: Action, draft: TransactionDraft, modifier: Modifier, back: () -> Unit) {
    val focus = LocalFocusManager.current
    val receiveOnStem = action == Action.INTERCELL_RECEIVE
    val receiveOnCkb = action == Action.INTERCELL_CKB_RECEIVE
    val address = model.account?.optString("stem").orEmpty()
    var recipient by rememberSaveable(action) { mutableStateOf(address) }
    var fee by rememberSaveable(action) { mutableStateOf("0.001") }
    val input = draft.payload
    var selected by rememberSaveable { mutableStateOf("") }
    var expanded by remember { mutableStateOf(false) }
    val mailbox = model.intercellMailboxes.firstOrNull { it.id == selected } ?: model.intercellMailboxes.firstOrNull()
    Page(modifier, footer = {
        val target = if (receiveOnCkb) mailbox?.typeHash.orEmpty() else recipient.trim()
        Primary(if (model.busy) "Preparing…" else "Review message",
            !model.busy && input.isNotBlank() && target.isNotBlank() && fee.isNotBlank() && (receiveOnStem || mailbox != null)) {
            focus.clearFocus()
            model.review(action, target, "0", fee, payload = if (receiveOnCkb) input.trim() else input,
                mailboxId = mailbox?.id.takeUnless { receiveOnStem })
        }
    }) {
        PageHeading(when {
            receiveOnStem -> "Receive on Stem"
            receiveOnCkb -> "Receive on CKB"
            else -> "Send from CKB to Stem"
        }, backLabel = "Intercell", enabled = !model.busy, back = back)
        if (receiveOnStem) {
            ReviewRow("Stem recipient", address, identifier = true)
            TransferData(input, { draft.payload = it }, "Use a transfer file", !model.busy)
        } else {
            if (mailbox != null) {
                Box {
                    WalletDropdownButton(mailbox.label, stringResource(R.string.bridge_choose_mailbox)) { expanded = true }
                    DropdownMenu(expanded, { expanded = false }) {
                        model.intercellMailboxes.forEach { entry ->
                            DropdownMenuItem({ Text(entry.label) }, { selected = entry.id; expanded = false })
                        }
                    }
                }
            }
            if (receiveOnCkb) {
                val hasFile = input.startsWith("{")
                Field("Stem message ID", input.takeUnless { hasFile }.orEmpty(), { draft.payload = it }, lines = 2, identifier = true)
                DetailsDisclosure("Delivery options") {
                    TransferData(input.takeIf { hasFile }.orEmpty(), { draft.payload = it }, "Use a delivery file", !model.busy)
                }
            } else {
                Field("Stem recipient", recipient, { recipient = it }, lines = 2, identifier = true)
                Field("Message", input, { draft.payload = it }, lines = 3)
            }
        }
        NetworkFee(fee, { fee = it }, !model.busy)
        Alert(model.error)
    }
}
