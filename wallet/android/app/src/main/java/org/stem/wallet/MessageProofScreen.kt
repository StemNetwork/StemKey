package org.stem.wallet

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal class MessageClaims private constructor(
    val document: String, val chain: RecipientChain, val address: String, val genesis: String,
    val origin: String?, val nonce: String, val issued: Long, val expires: Long, val message: String,
) {
    companion object {
        fun read(value: JSONObject): MessageClaims = with(value) {
            val origin = optString("origin").ifEmpty { null }?.also {
                require(AppSite.read(it).origin == it) { "Use a canonical HTTPS requester origin." }
            }
            val chain = RecipientChain.entries.single { it.profileKey == getString("chain") }
            MessageClaims(toString(), chain, getString("address"), getString("genesis"), origin, getString("nonce"),
                getLong("issued_at"), getLong("expires_at"), getString("message"))
        }
    }
}

internal data class CheckedMessage(val claims: MessageClaims, val status: String)

private enum class Mode(val label: Int) {
    WRITE(R.string.message_write), IMPORT(R.string.message_import_request), VERIFY(R.string.message_verify_proof)
}

@Composable
internal fun MessageProofScreen(model: WalletModel, modifier: Modifier, initial: MessageClaims? = null,
    finishLink: () -> Unit = {}, back: () -> Unit) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var mode by remember { mutableStateOf(Mode.WRITE) }
    var chain by remember { mutableStateOf(RecipientChain.STEM) }
    var message by remember { mutableStateOf("") }
    var request by remember { mutableStateOf("") }
    var proof by remember { mutableStateOf("") }
    var review by remember { mutableStateOf(initial) }
    var signed by remember { mutableStateOf<String?>(null) }
    var checked by remember { mutableStateOf<CheckedMessage?>(null) }
    var running by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val reviewed = review
    val output = signed
    val verified = checked
    val backLabel = stringResource(if (initial == null) R.string.message_proofs else R.string.wallet_section)
    val openFailed = stringResource(R.string.message_open_failed)

    fun leave() {
        focus.clearFocus()
        error = null
        if (initial != null) {
            if (signed != null) finishLink()
            back()
            return
        }
        when {
            signed != null -> {
                signed = null
                review = null
                request = ""
                message = ""
            }
            checked != null -> checked = null
            review != null -> review = null
            else -> back()
        }
    }
    fun runOperation(action: suspend () -> Unit) {
        if (running || model.busy) return
        focus.clearFocus()
        running = true
        error = null
        scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message?.take(240) ?: openFailed }
            finally { running = false }
        }
    }
    BackHandler { if (!running) leave() }

    when {
        reviewed != null && output != null -> Page(modifier.testTag("wallet-message-signed"), footer = {
            Primary(stringResource(R.string.done), action = ::leave)
        }) {
            PageHeading(stringResource(R.string.message_signed), reviewed.chain.label, backLabel, back = ::leave)
            JsonDocumentActions(stringResource(R.string.message_save_proof), stringResource(R.string.message_copy_proof),
                "stem-proof-${reviewed.nonce.takeLast(8)}.json", output)
            MessageFacts(reviewed)
        }
        verified != null -> Page(modifier.testTag("wallet-message-verified"), footer = {
            Primary(stringResource(R.string.done), action = ::leave)
        }) {
            PageHeading(stringResource(R.string.message_signature_verified), verified.claims.chain.label, backLabel, back = ::leave)
            when (verified.status) {
                "expired" -> Alert(stringResource(R.string.message_proof_expired))
                "future" -> Alert(stringResource(R.string.message_proof_future))
                else -> Text(stringResource(R.string.message_proof_exact), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            MessageFacts(verified.claims)
        }
        reviewed != null -> {
            var expired by remember(reviewed) { mutableStateOf(Instant.now().epochSecond >= reviewed.expires) }
            LaunchedEffect(reviewed) {
                // Recheck as the device wall clock can change while the review stays open.
                while (!expired) {
                    delay(1000)
                    expired = Instant.now().epochSecond >= reviewed.expires
                }
            }
            Page(modifier.testTag("wallet-message-review"), footer = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Alert(if (expired) stringResource(R.string.message_request_expired) else error)
                    Primary(stringResource(if (running) R.string.signing_progress else R.string.message_sign), !expired && !running && !model.busy) {
                        runOperation { signed = model.signMessage(reviewed) }
                    }
                }
            }) {
                PageHeading(stringResource(if (initial == null) R.string.message_review else R.string.message_review_request),
                    reviewed.chain.label, backLabel, !running, ::leave)
                if (initial != null) ReviewRow(stringResource(R.string.review_signing_account), model.accounts.selected.displayName())
                Text(stringResource(R.string.message_control_notice),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                MessageFacts(reviewed)
            }
        }
        else -> {
            val ready = !running && !model.busy && model.profile != null && (mode == Mode.VERIFY || model.account != null)
            fun openDocument(text: String) {
                if (mode == Mode.IMPORT) {
                    request = text
                    runOperation { review = model.reviewMessage(chain, "", text) }
                } else if (mode == Mode.VERIFY) {
                    proof = text
                    runOperation { checked = model.verifyMessage(text) }
                }
            }
            val picker = rememberWalletFile(MESSAGE_DOCUMENT_LIMIT, ::openDocument) { error = it }
            Page(modifier.testTag("wallet-message-home"), footer = {
                when (mode) {
                    Mode.WRITE -> Primary(stringResource(R.string.message_review), ready && message.isNotBlank()) {
                        runOperation { review = model.reviewMessage(chain, message, null) }
                    }
                    Mode.IMPORT -> Primary(stringResource(R.string.review_request), ready && request.isNotBlank()) {
                        runOperation { review = model.reviewMessage(chain, "", request) }
                    }
                    Mode.VERIFY -> Primary(stringResource(R.string.message_verify_signature), ready && proof.isNotBlank(), R.drawable.stemkey_ic_seal_check) {
                        runOperation { checked = model.verifyMessage(proof) }
                    }
                }
            }) {
                PageHeading(stringResource(R.string.message_proofs), model.accounts.selected.displayName(),
                    stringResource(R.string.settings), !running, ::leave)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (option in Mode.entries) WalletFilterChip(mode == option, {
                        focus.clearFocus()
                        error = null
                        mode = option
                    }, label = { Text(stringResource(option.label)) }, enabled = !running)
                }
                when (mode) {
                    Mode.WRITE -> {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (option in RecipientChain.entries) {
                                WalletFilterChip(chain == option, { chain = option }, label = { Text(option.label) }, enabled = !running)
                            }
                        }
                        Field(stringResource(R.string.message_body), message, { edited ->
                            if (!running && edited.toByteArray().size <= MESSAGE_MAX_BYTES) { message = edited; error = null }
                        }, lines = 4)
                    }
                    Mode.IMPORT -> {
                        Secondary(stringResource(R.string.message_open_request), ready, R.drawable.stemkey_ic_file_arrow_up, picker)
                        Field(stringResource(R.string.message_request_json), request, {
                            if (!running && it.length <= MESSAGE_DOCUMENT_LIMIT) { request = it; error = null }
                        }, lines = 3)
                    }
                    Mode.VERIFY -> {
                        Secondary(stringResource(R.string.message_open_proof), ready, R.drawable.stemkey_ic_file_arrow_up, picker)
                        Field(stringResource(R.string.message_proof_json), proof, {
                            if (!running && it.length <= MESSAGE_DOCUMENT_LIMIT) { proof = it; error = null }
                        }, lines = 3)
                    }
                }
                if (running) Text(stringResource(if (mode == Mode.VERIFY) R.string.message_verifying else R.string.message_checking_request))
                Alert(if (model.profile == null) stringResource(R.string.message_network_required) else error)
            }
        }
    }
}

@Composable
internal fun MessageLinkScreen(model: WalletModel, link: String, modifier: Modifier, close: () -> Unit,
    dismiss: () -> Unit, setup: () -> Unit) {
    val selected = model.accounts.selectedIndex
    val profile = model.profile
    val openFailed = stringResource(R.string.message_request_open_failed)
    var result by remember(link, profile, selected) { mutableStateOf<LinkedMessage?>(null) }
    var error by remember(link, profile, selected) { mutableStateOf<String?>(null) }
    LaunchedEffect(link, profile, selected) {
        if (profile == null) return@LaunchedEffect
        try {
            result = model.reviewMessageLink(link)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message?.take(240) ?: openFailed
        }
    }
    val checked = result
    if (checked?.signer?.index == selected) {
        MessageProofScreen(model, modifier, initial = checked.claims, finishLink = dismiss, back = close)
    } else {
        BackHandler(enabled = !model.busy, onBack = close)
        Page(modifier.testTag("wallet-message-link"), footer = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    profile == null -> Primary(stringResource(R.string.network_settings), action = setup)
                    checked != null -> Primary(stringResource(R.string.message_switch_account, checked.signer.displayName()), !model.busy) {
                        model.selectAccount(checked.signer.index)
                    }
                }
                Secondary(stringResource(R.string.message_dismiss_request), !model.busy, dismiss)
            }
        }) {
            PageHeading(stringResource(R.string.message_request), checked?.claims?.chain?.label, stringResource(R.string.wallet_section), !model.busy, close)
            when {
                profile == null -> Alert(stringResource(R.string.message_request_network_required))
                error != null -> Alert(error)
                checked != null -> {
                    ReviewRow(stringResource(R.string.review_signing_account), checked.signer.displayName())
                    ReviewRow(stringResource(R.string.message_signing_address), checked.claims.address, identifier = true)
                    Alert(model.error)
                }
                else -> Text(stringResource(R.string.message_checking_request), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun MessageFacts(claims: MessageClaims, showOrigin: Boolean = true) {
    if (showOrigin && claims.origin != null) {
        Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.padding(CardInsets), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.message_requested_by), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(claims.origin, style = MaterialTheme.typography.bodyLarge)
                Text(stringResource(R.string.message_unverified_origin),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(CardInsets), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.message_body), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SelectionContainer {
                Text(claims.message, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
    ReviewRow(stringResource(R.string.message_signing_address), claims.address, identifier = true)
    val locale = walletLocale()
    val format = remember(locale) { DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withLocale(locale).withZone(ZoneId.systemDefault()) }
    ReviewRow(stringResource(R.string.message_expires), format.format(Instant.ofEpochSecond(claims.expires)))
    DetailsDisclosure(stringResource(R.string.message_proof_details)) {
        ReviewRow(stringResource(R.string.message_issued), format.format(Instant.ofEpochSecond(claims.issued)))
        ReviewRow(stringResource(R.string.message_genesis), claims.genesis, identifier = true)
        ReviewRow(stringResource(R.string.message_challenge), claims.nonce, identifier = true)
    }
}
