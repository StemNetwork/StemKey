package org.stem.wallet

import androidx.compose.ui.res.stringResource
import androidx.activity.compose.BackHandler
import android.graphics.Bitmap
import android.net.http.SslError
import android.view.View
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.json.JSONObject
import java.time.format.FormatStyle

@Composable
internal fun AppsHome(model: WalletModel, modifier: Modifier, open: (AppSite) -> Unit, requests: () -> Unit,
    connections: () -> Unit, contracts: () -> Unit, review: (AppRequest) -> Unit, setup: () -> Unit, back: () -> Unit) {
    var url by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val focus = LocalFocusManager.current
    val pending = model.appRequests.firstOrNull { request -> request.state() == "pending" && model.signingRecovery.none { it.id == request.id } }
    fun launchSite() {
        focus.clearFocus()
        try {
            open(if (AppSite.looksLikeLink(url.trim())) AppSite.fromLink(url.trim()) else AppSite.read(url))
        } catch (failure: Exception) {
            error = failure.message ?: "Enter a valid HTTPS app address"
        }
    }
    Page(modifier, footer = {
        when {
            pending != null -> Primary(stringResource(R.string.continue_review), !model.busy, R.drawable.stemkey_ic_clipboard_text) { review(pending) }
            model.profile != null -> Primary(stringResource(R.string.open_app), url.isNotBlank() && !model.busy && model.appStoreError == null,
                R.drawable.stemkey_ic_browser, ::launchSite)
            else -> Primary(stringResource(R.string.connect_networks), !model.busy, R.drawable.stemkey_ic_tree_structure, setup)
        }
    }) {
        PageHeading(stringResource(R.string.apps), if (model.governanceAvailable) stringResource(R.string.connect_community_app_hint)
            else stringResource(R.string.connect_personal_app_hint), backLabel = stringResource(R.string.wallet_more), back = back)
        if (pending != null) {
            val grant = model.appGrant(pending)
            AppCard(stringResource(R.string.needs_review), pending.title, grant?.origin.orEmpty()) { review(pending) }
        }
        Field(stringResource(R.string.app_address), url, { url = it.take(8192); error = null })
        if (pending != null) Secondary(stringResource(R.string.open_app), url.isNotBlank() && !model.busy, R.drawable.stemkey_ic_browser, ::launchSite)
        AppInboxStatus(model, error)
        val websiteRecovery = model.signingRecovery.filterIsInstance<AppSigningRecovery.Website>()
        if (model.appStoreError == null || websiteRecovery.isNotEmpty()) {
            val total = (model.appRequests.map(AppRequest::id) + websiteRecovery.map(AppSigningRecovery.Website::id)).distinct().size +
                model.browserConnections.size + model.savedWebsiteResults.size
            Secondary(stringResource(R.string.app_website_requests, total.toString()), !model.busy, R.drawable.stemkey_ic_tray, requests)
        }
        if (model.appStoreError == null || model.signingRecovery.any { it is AppSigningRecovery.External }) {
            Secondary(stringResource(R.string.contract_requests), !model.busy, R.drawable.stemkey_ic_file_code, contracts)
        }
        if (model.appStoreError == null) {
            Secondary(stringResource(R.string.apps_connected_count, model.appGrants.size.toString()), !model.busy, R.drawable.stemkey_ic_link_simple, connections)
        }
    }
}

@Composable
private fun AppInboxStatus(model: WalletModel, error: String? = model.error) {
    val unreadable = model.appStoreError
    if (unreadable == null) {
        Alert(error)
        return
    }
    var confirm by remember { mutableStateOf(false) }
    Alert(model.error?.takeIf { it == APP_INBOX_RESET_FAILED } ?: unreadable)
    WalletTextButton(onClick = { confirm = true }, enabled = !model.busy, icon = R.drawable.stemkey_ic_trash) {
        Text(stringResource(R.string.app_inbox_reset))
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.app_inbox_reset_title)) },
        text = { Text(stringResource(R.string.app_inbox_reset_detail)) },
        confirmButton = { WalletDestructiveButton(onClick = {
            confirm = false
            model.resetAppInbox()
        }) { Text(stringResource(R.string.app_inbox_reset_confirm)) } },
        dismissButton = { WalletTextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun AppConnections(model: WalletModel, modifier: Modifier, backLabel: String, back: () -> Unit, open: (AppSite) -> Unit) {
    var disconnect by remember { mutableStateOf<AppGrant?>(null) }
    Page(modifier) {
        PageHeading(stringResource(R.string.connected_apps), backLabel = backLabel, back = back)
        if (model.appGrants.isEmpty() && model.appStoreError == null) {
            Text(stringResource(R.string.connected_apps_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        for (grant in model.appGrants) key(grant.id) {
            val account = model.accounts.entries.firstOrNull { it.index == grant.account }?.displayName()
            val principal = if (grant.mode == AppMode.PERSONAL) account else model.appLabel(grant).ifBlank { null }
            val mode = stringResource(when (grant.mode) {
                AppMode.SPACE -> R.string.app_connection_vault
                AppMode.COMMUNITY -> R.string.app_connection_community
                else -> R.string.app_connection_personal
            })
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val summary = listOfNotNull(mode, principal, model.appDevice(grant)).joinToString(" · ")
                if (grant.peer == null) {
                    PreferenceRow(grant.origin, summary, enabled = !model.busy, icon = R.drawable.stemkey_ic_link_simple) { open(grant.site) }
                } else {
                    Text(grant.origin, style = MaterialTheme.typography.titleMedium)
                    Text(summary, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (grant.mode != AppMode.PERSONAL && account != null) {
                    ReviewRow(stringResource(R.string.review_signing_account), account)
                }
                if (grant.funding) {
                    Text(stringResource(R.string.app_connection_funding), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    WalletTextButton(onClick = { model.revokeAppFunding(grant.id) }, enabled = !model.busy) {
                        Text(stringResource(R.string.app_connection_revoke_funding))
                    }
                }
                WalletTextButton(onClick = { disconnect = grant }, enabled = !model.busy, icon = R.drawable.stemkey_ic_link_break) {
                    Text(stringResource(R.string.app_connection_disconnect_named, grant.origin))
                }
            }
        }
        AppInboxStatus(model)
    }
    disconnect?.let { grant ->
        AlertDialog(onDismissRequest = { disconnect = null }, title = { Text(stringResource(R.string.app_connection_disconnect_title)) },
            text = { Text(stringResource(R.string.app_connection_disconnect_detail, grant.origin)) },
            confirmButton = { WalletDestructiveButton(icon = R.drawable.stemkey_ic_link_break, onClick = {
                disconnect = null
                model.removeAppGrant(grant.id)
            }) { Text(stringResource(R.string.app_connection_disconnect)) } },
            dismissButton = { WalletTextButton(onClick = { disconnect = null }) { Text(stringResource(R.string.cancel)) } })
    }
}

@Composable
internal fun AppRequests(model: WalletModel, modifier: Modifier, site: AppSite?, back: () -> Unit, open: (AppRequest) -> Unit,
    openSaved: (SavedWebsiteResult) -> Unit) {
    var filter by rememberSaveable { mutableStateOf(RequestFilter.ALL) }
    var connection by remember { mutableStateOf<PeerWebsiteCall?>(null) }
    val time = rememberAppTime()
    fun matchesSite(grant: AppGrant?) = site == null || grant?.let { it.peer == null && it.origin == site.origin } == true
    val recovery = model.signingRecovery.filterIsInstance<AppSigningRecovery.Website>().filter { matchesSite(it.grant) }
    val requests = model.appRequests.filter { request ->
        matchesSite(model.appGrant(request)) && filter.matches(request.state(time)) && recovery.none { it.id == request.id }
    }
    val browser = model.browserConnections.takeIf { site == null && filter.matches("pending") }.orEmpty()
    val saved = model.savedWebsiteResults.takeIf { filter.matches("signed") }.orEmpty().filter { site == null || it.origin == site.origin }
    Page(modifier) {
        PageHeading(stringResource(R.string.app_website_requests_title), site?.origin,
            stringResource(if (site == null) R.string.contract_back_apps else R.string.app_back_website), back = back)
        recovery.forEach { work ->
            AppCard(stringResource(R.string.signing_recovery_status), work.title, work.grant.origin,
                Modifier.testTag("app-request-${work.id}")) { open(work.request) }
        }
        if (model.appStoreError == null) {
            RequestFilters(filter) { filter = it }
            if (requests.isEmpty() && browser.isEmpty() && saved.isEmpty() && recovery.isEmpty()) Text(stringResource(filter.empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        browser.forEach { pending ->
            AppCard("Connection requested", pending.site.origin, pending.item.peerName,
                Modifier.testTag("browser-connection-${pending.item.message.id}")) { connection = pending }
        }
        requests.forEach { request ->
            val operation = when (request.kind) {
                AppRequestKind.CONTRACT, AppRequestKind.MESSAGE -> request.kind.label
                else -> request.governanceOperation()?.label
            }
            val status = listOfNotNull(appState(request.state(time)), operation).joinToString(" · ")
            AppCard(status, request.title, model.appGrant(request)?.origin.orEmpty(), Modifier.testTag("app-request-${request.id}")) { open(request) }
        }
        if (saved.isNotEmpty()) {
            Text("Saved from backup", style = MaterialTheme.typography.titleMedium)
            saved.forEach { result ->
                AppCard("Signed · ${result.kind.label}", result.title, result.origin, Modifier.testTag("saved-app-result-${result.id}")) {
                    openSaved(result)
                }
            }
        }
        AppInboxStatus(model)
    }
    connection?.takeIf { it in model.browserConnections }?.let { pending ->
        fun decide(choice: AppChoice?) {
            connection = null
            model.answerBrowserConnection(pending, choice)
        }
        AppConsentDialog(model, pending.site.origin, pending.connection(), model.replacesBrowserConnection(pending),
            { decide(null) }, pending.item.peerName) { decide(it) }
    }
}

@Composable
internal fun AppSavedResult(model: WalletModel, item: SavedWebsiteResult, modifier: Modifier, back: () -> Unit) {
    var remove by remember(item.id) { mutableStateOf(false) }
    val account = model.accounts.entries.firstOrNull { it.index == item.account }?.name.orEmpty()
    val result = org.json.JSONObject(item.result)
    val message = item.kind == AppRequestKind.MESSAGE
    Page(modifier, footer = { Primary(stringResource(R.string.done), !model.busy, back) }) {
        PageHeading(stringResource(R.string.app_saved_result), item.title, stringResource(R.string.signing_recovery_back_requests),
            !model.busy, back)
        ReviewRow(stringResource(R.string.website), item.origin)
        ReviewRow(stringResource(R.string.contract_signing_account), account)
        if (message) {
            val claims = MessageClaims.read(result.getJSONObject("claims"))
            ReviewRow(stringResource(R.string.network), claims.chain.label)
            ReviewRow("Proof expires", appDate(claims.expires))
        } else {
            val chain = RecipientChain.entries.single { it.profileKey == result.getString("chain") }
            ReviewRow(stringResource(R.string.network), chain.label)
            ReviewRow(stringResource(R.string.transaction_id), result.getString("txId"), identifier = true)
            if (item.kind == AppRequestKind.GOVERNANCE) {
                WebsiteVotingCollectibles(result, R.string.app_signed_voting_collectibles)
            }
        }
        JsonDocumentActions(if (message) "Save proof file" else stringResource(R.string.app_save_signed_result),
            stringResource(R.string.contract_copy_signed),
            "stem-app-result-${item.id.take(8)}.json", item.result)
        if (item.kind == AppRequestKind.CONTRACT) ContractDataDisclosure(item.result, signed = true)
        Text("Reconnect the website to approve new requests.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        WalletTextButton(onClick = { remove = true }, enabled = !model.busy) { Text("Remove saved result") }
        Alert(model.error)
    }
    if (remove) AlertDialog(onDismissRequest = { remove = false }, title = { Text("Remove this saved result?") },
        confirmButton = { WalletDestructiveButton(onClick = { remove = false; model.removeSavedWebsiteResult(item.id) }) { Text("Remove") } },
        dismissButton = { WalletTextButton(onClick = { remove = false }) { Text("Cancel") } })
}

internal enum class RequestFilter(val label: Int, val empty: Int, private val status: String? = null) {
    ALL(R.string.contract_filter_all, R.string.requests_empty),
    REVIEW(R.string.needs_review, R.string.requests_review_empty, "pending"),
    SIGNED(R.string.contract_status_signed, R.string.requests_signed_empty, "signed");

    fun matches(state: String) = status == null || state == status
}

@Composable
internal fun RequestFilters(selected: RequestFilter, choose: (RequestFilter) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        RequestFilter.entries.forEach { filter ->
            WalletFilterChip(selected == filter, { choose(filter) }, label = { Text(stringResource(filter.label)) },
                modifier = Modifier.testTag("wallet-request-filter-${filter.name.lowercase()}"))
        }
    }
}

@Composable
internal fun AppCard(status: String, title: String, subtitle: String, modifier: Modifier = Modifier, open: (() -> Unit)?) {
    Column(Modifier.fillMaxWidth()) {
        Column(modifier.fillMaxWidth().heightIn(min = ControlHeight).clickable(enabled = open != null, role = Role.Button) { open?.invoke() }
            .padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(status, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (subtitle.isNotBlank()) Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
internal fun AppRequestDetail(model: WalletModel, request: AppRequest, grant: AppGrant, modifier: Modifier,
    back: () -> Unit, open: (AppSite) -> Unit, resumeWebsite: (() -> Unit)? = null) {
    val reviewed = model.appReview?.takeIf { it.requestId == request.id }
    val state = request.state(rememberAppTime())
    val message = request.kind == AppRequestKind.MESSAGE
    val correctAccount = grant.account == model.accounts.selectedIndex
    val stale = request.kind == AppRequestKind.GOVERNANCE && model.error == APP_GOVERNANCE_STALE
    val account = model.accounts.entries.firstOrNull { it.index == grant.account }?.name.orEmpty()
    var action by remember(request.id) { mutableStateOf<String?>(null) }
    Page(modifier, footer = {
        when {
            state == "signed" && grant.peer != null -> Primary(stringResource(R.string.done), !model.busy, back)
            state == "signed" && resumeWebsite != null -> Primary(stringResource(R.string.app_return_to_website),
                !model.busy, R.drawable.stemkey_ic_browser, resumeWebsite)
            state == "signed" -> Primary(stringResource(R.string.app_open_website), !model.busy, R.drawable.stemkey_ic_browser) { open(grant.site) }
            reviewed?.proposal != null -> Primary("Approve and return", state == "pending" && !model.busy) { model.signAppRequest(request.id) }
            state == "pending" && !correctAccount -> Primary("Switch signing account", !model.busy) { model.selectAccount(grant.account) }
            state == "pending" -> Primary(when {
                model.busy -> "Preparing…"
                message -> "Review message"
                else -> "Review transaction"
            }, !model.busy && !stale) {
                model.prepareAppRequest(request.id)
            }
        }
    }) {
        val messageSigned = message && state == "signed"
        PageHeading(when {
            messageSigned -> "Message signed"
            reviewed?.proposal != null -> "Review space approval"
            else -> request.title
        }, when {
            messageSigned -> request.title
            stale -> "State changed"
            else -> appState(state)
        }, stringResource(R.string.signing_recovery_back_requests), !model.busy, back)
        if (stale) Alert(model.error)
        ReviewRow(stringResource(R.string.website), grant.origin)
        model.appDevice(grant)?.let { ReviewRow(stringResource(R.string.browser), it) }
        if (messageSigned) {
            Text("The website can retrieve the signed message proof.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            JsonDocumentActions("Save proof file", "Copy proof JSON", "stem-message-${request.id.take(8)}.json", checkNotNull(request.signed))
        }
        ReviewRow(stringResource(R.string.contract_signing_account), account)
        model.appSpace(grant)?.let { ReviewRow("Shared space", it.name) }
        model.appCommunity(grant)?.let { ReviewRow("Weighted community", it.name) }
        request.governanceOperation()?.let { ReviewRow(stringResource(R.string.app_governance_action), stringResource(it.title)) }
        if (request.kind == AppRequestKind.GOVERNANCE && state == "pending") {
            WebsiteVotingCollectibles(JSONObject(request.content),
                R.string.app_requested_voting_collectibles)
        }
        if (request.kind == AppRequestKind.CONTRACT || message && !messageSigned) {
            val kind = if (message) request.kind.label else stringResource(R.string.app_contract_transaction)
            ReviewRow(stringResource(R.string.app_request_type), kind)
        }
        if (message) {
            val claims = MessageClaims.read(org.json.JSONObject(request.content))
            ReviewRow("Network", claims.chain.label)
        }
        if (reviewed?.proposal != null) {
            ProposalFacts(reviewed.proposal)
            Text("The website can collect this approval.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            if (request.kind == AppRequestKind.PAYMENT && state == "pending") {
                val details = org.json.JSONObject(request.content)
                val payment = PaymentRequest.read(details.getString("paymentLink"))
                ReviewRow("Network", payment.chain.label)
                ReviewRow("Amount", "${payment.amount} CKB", emphasized = true)
                ReviewRow("Recipient", payment.recipient, identifier = true)
            }
            ReviewRow(if (messageSigned) "Proof expires" else stringResource(R.string.peer_request_expires), appDate(request.expires))
            if (state == "signed" && !message) {
                val result = checkNotNull(request.signed)
                val signed = org.json.JSONObject(result)
                ReviewRow(stringResource(R.string.transaction_id), signed.getString("txId"), identifier = true)
                if (request.kind == AppRequestKind.GOVERNANCE) {
                    WebsiteVotingCollectibles(signed, R.string.app_signed_voting_collectibles)
                }
                JsonDocumentActions(stringResource(R.string.app_save_signed_result), stringResource(R.string.contract_copy_signed),
                    "stem-app-result-${request.id.take(8)}.json", result)
                if (request.kind == AppRequestKind.CONTRACT) ContractDataDisclosure(result, signed = true)
                Text(stringResource(R.string.app_signed_result_available), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        WalletTextButton(onClick = { action = if (state == "pending") "Decline" else "Remove" }, enabled = !model.busy) {
            Text(if (state == "pending") "Decline request" else "Remove request")
        }
        if (!stale) Alert(model.error)
    }
    action?.let { label ->
        AlertDialog(onDismissRequest = { action = null }, title = { Text("$label this request?") },
            confirmButton = { WalletTextButton(onClick = {
                action = null
                model.dismissAppRequest(request.id, remove = label == "Remove")
            }) { Text(label) } },
            dismissButton = { WalletTextButton(onClick = { action = null }) { Text("Cancel") } })
    }
}

@Composable
private fun WebsiteVotingCollectibles(payload: JSONObject, title: Int) {
    val types = remember(payload.toString()) { runCatching { payload.appVotingCollectibleTypes() }.getOrNull() } ?: return
    DetailsDisclosure(stringResource(title), stringResource(R.string.app_voting_collectible_count, types.length())) {
        repeat(types.length()) { index ->
            ReviewRow(stringResource(R.string.collectible_type_hash), types.getString(index), identifier = true)
        }
    }
}

@Composable
internal fun AppMessageReview(model: WalletModel, request: AppRequest, grant: AppGrant, claims: MessageClaims,
    modifier: Modifier, back: () -> Unit) {
    val state = request.state(rememberAppTime())
    val pending = state == "pending"
    val signer = model.accounts.entries.firstOrNull { it.index == grant.account }?.name.orEmpty()
    Page(modifier.testTag("wallet-app-message-review"), footer = {
        if (pending) Primary(if (model.busy) "Signing…" else "Sign and return", !model.busy) { model.signAppRequest(request.id) }
        else Primary("Back to requests", !model.busy, back)
    }) {
        PageHeading("Review message", request.title, "Requests", !model.busy, back)
        Alert(when (state) {
            "expired" -> "This message request has expired."
            "declined" -> "This message request was declined."
            else -> model.error
        })
        val requester = listOfNotNull(grant.origin, model.appDevice(grant)).joinToString(" · ")
        ReviewRow("Website", requester)
        Text("Signing with $signer on ${claims.chain.label}", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("The website can use this signature to verify control of the address.",
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        MessageFacts(claims, showOrigin = false)
    }
}

private data class AppConsent(val request: AppConnectionRequest, val replacing: Boolean, val response: CompletableDeferred<AppChoice>)
private data class WebsiteIssue(val message: Int, val status: Int? = null)

@Composable
internal fun AppBrowser(model: WalletModel, site: AppSite, modifier: Modifier, visible: Boolean, backLabel: String, back: () -> Unit,
    requests: () -> Unit) {
    var problem by remember(site) { mutableStateOf<WebsiteIssue?>(null) }
    var consent by remember(site) { mutableStateOf<AppConsent?>(null) }
    var host by remember(site) { mutableStateOf<WebView?>(null) }
    var lastPage by remember(site) { mutableStateOf(site.url) }
    var rendererGone by remember(site) { mutableStateOf(false) }
    var canGoBack by remember(site) { mutableStateOf(false) }
    var loading by remember(site) { mutableStateOf(true) }
    var progress by remember(site) { mutableIntStateOf(0) }
    val showing by rememberUpdatedState(visible)
    val scope = rememberCoroutineScope()
    val supported = remember { WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) }
    val grant = model.appGrants.firstOrNull { it.origin == site.origin && it.peer == null }
    val time = rememberAppTime()
    val count = model.appRequests.count { it.grant == grant?.id && it.state(time) == "pending" }

    fun matchesSite(url: String?) = url != null &&
        runCatching { AppSite.read(url).origin == site.origin }.getOrDefault(false)
    fun previousPage() {
        val view = host ?: return
        if (view.canGoBack()) view.goBack()
    }
    fun reload() {
        val wasBlocked = problem?.message == R.string.app_browser_other_site
        problem = null
        progress = 0
        loading = true
        if (rendererGone) rendererGone = false
        else host?.let { view ->
            if (!wasBlocked && matchesSite(view.url)) view.reload() else view.loadUrl(lastPage)
        }
    }

    BackHandler(enabled = visible && canGoBack && !rendererGone && !model.busy, onBack = ::previousPage)
    Column(if (visible) modifier.fillMaxHeight() else Modifier.size(0.dp).clearAndSetSemantics {}) {
        if (visible) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { UpLink(backLabel, enabled = !model.busy, action = back) }
                if (supported) {
                    if (canGoBack && !rendererGone) WalletIconButton(::previousPage, enabled = !model.busy,
                        modifier = Modifier.testTag("wallet-app-previous-page")) {
                        WalletGlyph(R.drawable.stemkey_ic_arrow_left, description = stringResource(R.string.app_browser_previous_page))
                    }
                    if (problem == null) WalletIconButton(::reload, enabled = !model.busy,
                        modifier = Modifier.testTag("wallet-app-reload")) {
                        WalletGlyph(R.drawable.stemkey_ic_arrows_clockwise, description = stringResource(R.string.app_browser_reload))
                    }
                }
                WalletTextButton(onClick = requests, enabled = !model.busy, icon = R.drawable.stemkey_ic_tray,
                    modifier = Modifier.testTag("wallet-app-requests")) {
                    Text(if (count == 0) stringResource(R.string.signing_recovery_back_requests)
                        else stringResource(R.string.app_browser_requests_count, count))
                }
            }
            Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(site.origin, Modifier.testTag("wallet-app-origin"), style = MaterialTheme.typography.titleSmall)
                val identity = grant?.let { connected ->
                    model.appSpace(connected)?.name ?: model.appCommunity(connected)?.name ?:
                        model.accounts.entries.firstOrNull { it.index == connected.account }?.displayName()
                }
                Text(identity ?: stringResource(R.string.app_browser_not_connected), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (supported && loading && problem == null) {
                LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth().height(2.dp)
                    .testTag("wallet-app-loading"))
            } else HorizontalDivider()
            if (!supported || problem != null) Column(Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val issue = problem
                val notice = when {
                    !supported -> stringResource(R.string.app_browser_webview_required)
                    issue?.status != null -> stringResource(issue.message, issue.status)
                    issue != null -> stringResource(issue.message)
                    else -> null
                }
                Alert(notice)
                if (supported) Secondary(stringResource(R.string.app_browser_retry), !model.busy,
                    R.drawable.stemkey_ic_arrows_clockwise, ::reload)
            }
        }
        if (supported && !rendererGone) AndroidView(
            factory = { context ->
                WebView(context).apply {
                    host = this
                    var document = 0L
                    var inflight = 0
                    fun leaveDocument() {
                        document++
                        consent?.response?.cancel()
                    }
                    fun fail(issue: WebsiteIssue) {
                        loading = false
                        problem = issue
                    }

                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    settings.javaScriptCanOpenWindowsAutomatically = false
                    settings.setSupportMultipleWindows(false)
                    settings.safeBrowsingEnabled = true
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                    webChromeClient = object : WebChromeClient() {
                        override fun onPermissionRequest(request: PermissionRequest) { request.deny() }
                        override fun onProgressChanged(view: WebView, newProgress: Int) {
                            if (host === view && loading) progress = newProgress.coerceIn(0, 100)
                        }
                    }
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            if (!request.isForMainFrame) return false
                            val approved = matchesSite(request.url.toString())
                            if (!approved) fail(WebsiteIssue(R.string.app_browser_other_site))
                            return !approved
                        }
                        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                            if (host !== view) return
                            leaveDocument()
                            if (matchesSite(url)) {
                                problem = null
                                loading = true
                                progress = 0
                            } else {
                                view.visibility = View.INVISIBLE
                                view.stopLoading()
                                fail(WebsiteIssue(R.string.app_browser_other_site))
                            }
                        }
                        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                            if (host === view) canGoBack = view.canGoBack()
                        }
                        override fun onPageFinished(view: WebView, url: String) {
                            if (host === view && matchesSite(url)) {
                                canGoBack = view.canGoBack()
                                if (problem == null) lastPage = url
                                loading = false
                            }
                        }
                        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                            handler.cancel()
                            if (host === view && matchesSite(error.url)) fail(WebsiteIssue(R.string.app_browser_bad_certificate))
                        }
                        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                            if (host === view && request.isForMainFrame && problem == null) fail(WebsiteIssue(R.string.app_browser_unavailable))
                        }
                        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                            if (host === view && request.isForMainFrame) fail(WebsiteIssue(R.string.app_browser_http, response.statusCode))
                        }
                        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                            if (host === view) {
                                leaveDocument()
                                host = null
                                canGoBack = false
                                rendererGone = true
                                fail(WebsiteIssue(R.string.app_browser_unavailable))
                            }
                            return true
                        }
                    }
                    WebViewCompat.addWebMessageListener(this, "StemWallet", setOf(site.origin)) { view, message, origin, main, reply ->
                        val sourceDocument = document
                        fun currentDocument() = host === view && sourceDocument == document && problem == null && matchesSite(view.url)
                        if (main && message.type == WebMessageCompat.TYPE_STRING && matchesSite(origin.toString()) && currentDocument()) {
                            if (inflight >= 8) reply.postMessage(appError(null, "Wait for earlier app requests").toString())
                            else {
                                inflight++
                                scope.launch(Dispatchers.Main.immediate) {
                                    var call: AppCall? = null
                                    try {
                                        call = AppCall.read(message.data ?: error("Send a JSON app request"))
                                        val result = model.receiveAppCall(site, call) { request, replacing ->
                                            check(showing && currentDocument()) { "Return to the website to connect this app" }
                                            check(consent == null) { "Review the connection already open" }
                                            val decision = CompletableDeferred<AppChoice>()
                                            consent = AppConsent(request, replacing, decision)
                                            try {
                                                decision.await().also { check(showing && currentDocument()) { "The website page changed" } }
                                            } finally { consent = null }
                                        }
                                        if (currentDocument()) reply.postMessage(call.success(result).toString())
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        val description = failure.message?.take(160) ?: "Wallet app request failed"
                                        if (currentDocument()) reply.postMessage((call?.failure(description) ?: appError(null, description)).toString())
                                    } finally { inflight-- }
                                }
                            }
                        }
                    }
                    loadUrl(lastPage)
                }
            },
            modifier = if (visible && problem == null) Modifier.fillMaxWidth().weight(1f).testTag("wallet-app-webview")
                else Modifier.size(0.dp).clearAndSetSemantics {},
            update = { view ->
                val show = visible && problem == null
                view.visibility = if (show) View.VISIBLE else View.INVISIBLE
                view.importantForAccessibility = if (show) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                    else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            },
            onRelease = { view ->
                if (host === view) host = null
                if (!rendererGone) {
                    WebViewCompat.removeWebMessageListener(view, "StemWallet")
                    view.stopLoading()
                }
                view.destroy()
            },
        )
    }
    consent?.takeIf { visible }?.let { pending ->
        fun decline() { pending.response.completeExceptionally(IllegalStateException("Connection declined")) }
        AppConsentDialog(model, site.origin, pending.request, pending.replacing, ::decline) { pending.response.complete(it) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppConsentDialog(model: WalletModel, origin: String, request: AppConnectionRequest, replacing: Boolean,
    reject: () -> Unit, browser: String? = null, approve: (AppChoice) -> Unit) {
    val mode = request.mode
    var selectedMode by remember(mode) { mutableStateOf(if (mode == AppMode.ANY) AppMode.PERSONAL else mode) }
    var spaceId by remember { mutableStateOf(model.appSpaces.firstOrNull()?.id) }
    var communityId by remember { mutableStateOf(model.governanceCommunities.firstOrNull()?.id) }
    var index by remember { mutableIntStateOf(model.accounts.selectedIndex) }
    var addresses by remember { mutableStateOf<Map<Int, String>>(emptyMap()) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(model) {
        try { addresses = model.appSignerAddresses() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "Unable to load signing accounts" }
    }
    val space = model.appSpaces.firstOrNull { it.id == spaceId }
    val community = model.governanceCommunities.firstOrNull { it.id == communityId }
    val choices = model.accounts.entries.filter { selectedMode != AppMode.SPACE || addresses[it.index] in space?.members.orEmpty() }
    val chosen = index.takeIf { wanted -> choices.any { it.index == wanted } } ?: choices.firstOrNull()?.index
    val enabled = chosen != null && addresses.containsKey(chosen) &&
        (selectedMode != AppMode.SPACE || space != null) && (selectedMode != AppMode.COMMUNITY || community != null) && error == null && !model.busy
    AlertDialog(onDismissRequest = reject, title = { Text("Connect an app") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(origin, style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("wallet-app-consent-origin"))
                if (browser != null) Text("From $browser", color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (mode == AppMode.ANY) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    WalletFilterChip(selectedMode == AppMode.PERSONAL, { selectedMode = AppMode.PERSONAL }, label = { Text("Personal") })
                    WalletFilterChip(selectedMode == AppMode.SPACE, { selectedMode = AppMode.SPACE }, label = { Text("Shared space") })
                    if (model.governanceAvailable) WalletFilterChip(selectedMode == AppMode.COMMUNITY, { selectedMode = AppMode.COMMUNITY }, label = { Text("Community") })
                }
                if (replacing) Text("Connecting another identity replaces the existing connection and its requests.")
                if (selectedMode == AppMode.SPACE) {
                    Text("Choose a shared space")
                    if (model.appSpaces.isEmpty()) Text("Create or import a CKB space in Spaces.")
                    model.appSpaces.forEach { item -> AppChoiceRow(item.name, item.id == spaceId) { spaceId = item.id } }
                }
                if (selectedMode == AppMode.COMMUNITY) {
                    Text("Choose a weighted community")
                    if (model.governanceCommunities.isEmpty()) Text("Create or join a community in Spaces.")
                    model.governanceCommunities.forEach { item ->
                        AppChoiceRow(item.name, item.id == communityId) { communityId = item.id }
                    }
                }
                if (choices.isNotEmpty()) {
                    Text("Signing account", style = MaterialTheme.typography.labelLarge)
                    choices.forEach { item -> AppChoiceRow(item.name, item.index == chosen) { index = item.index } }
                } else if (addresses.isNotEmpty() && space != null) Text("This wallet has no signer for this space.")
                Text(when (selectedMode) {
                    AppMode.SPACE -> "Shares the space address and lets the website request approvals."
                    AppMode.COMMUNITY -> "Shares the community address and lets the website request your signature for community actions."
                    else -> "Shares this account’s public addresses and lets the website request signatures."
                })
                if (request.funding) {
                    Text("Funding access", style = MaterialTheme.typography.labelLarge)
                    Text("This website can read available Cells, their CKB capacity and supported assets for the selected account.")
                }
                Alert(error)
            }
        },
        confirmButton = { WalletTextButton(onClick = { chosen?.let {
            approve(AppChoice(it, spaceId.takeIf { selectedMode == AppMode.SPACE },
                communityId.takeIf { selectedMode == AppMode.COMMUNITY }, funding = request.funding))
        } }, enabled = enabled) {
            Text(when (selectedMode) {
                AppMode.SPACE -> "Connect space"
                AppMode.COMMUNITY -> "Connect community"
                else -> if (request.funding) "Connect and share funding" else "Connect account"
            })
        } },
        dismissButton = { WalletTextButton(onClick = reject) { Text("Reject connection") } },
    )
}

@Composable
private fun AppChoiceRow(label: String, selected: Boolean, select: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, select)
        WalletTextButton(onClick = select) { Text(label) }
    }
}

@Composable
internal fun AppLinkReview(site: Result<AppSite>, dismiss: () -> Unit, open: (AppSite) -> Unit) {
    val target = site.getOrNull()
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.app_link_open_website)) }, text = {
        if (target != null) Text(target.origin) else Alert(stringResource(R.string.app_link_invalid))
    }, confirmButton = {
        if (target != null) WalletTextButton(onClick = { open(target) }, icon = R.drawable.stemkey_ic_browser) { Text(stringResource(R.string.open_app)) }
    }, dismissButton = { WalletTextButton(onClick = dismiss) { Text(stringResource(R.string.dismiss)) } })
}

@Composable
internal fun rememberAppTime(): Long {
    var now by remember { mutableLongStateOf(Instant.now().epochSecond) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            now = Instant.now().epochSecond
        }
    }
    return now
}

@Composable
private fun appDate(seconds: Long) = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
    .withLocale(walletLocale()).withZone(ZoneId.systemDefault()).format(Instant.ofEpochSecond(seconds))

@Composable
internal fun appState(state: String) = stringResource(when (state) {
    "pending" -> R.string.needs_review
    "signed" -> R.string.contract_status_signed
    "declined" -> R.string.contract_status_declined
    else -> R.string.contract_status_expired
})
