package org.stem.wallet

import androidx.compose.ui.res.stringResource
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale

@Composable
internal fun Receive(chain: RecipientChain, address: String, profile: JSONObject?, accountName: String, modifier: Modifier,
    explorers: WalletExplorers, ckbTokens: List<CkbPaymentToken>, ckbTokenId: String?,
    selectCkbToken: (String?) -> Unit, readOnly: Boolean = false, selectNetwork: ((RecipientChain) -> Unit)? = null,
    back: () -> Unit) {
    val tokens = if (chain == RecipientChain.CKB) ckbTokens else emptyList()
    val token = tokens.firstOrNull { it.id == ckbTokenId }
    var picking by rememberSaveable { mutableStateOf(false) }
    ReceiveAddress(chain, address, profile, accountName, modifier, assetSymbol = token?.symbol,
        backLabel = stringResource(R.string.back_assets), explorers = explorers, readOnly = readOnly,
        assetTypeHash = token?.id, requestToken = token?.paymentOption(),
        chooseAsset = if (tokens.isNotEmpty()) ({ picking = true }) else null, selectNetwork = selectNetwork, back = back)
    if (picking && tokens.isNotEmpty()) ReceiveAssetPicker(tokens, token?.id, dismiss = { picking = false }) { id ->
        selectCkbToken(id)
        picking = false
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReceiveAssetPicker(tokens: List<CkbPaymentToken>, selectedId: String?, dismiss: () -> Unit, select: (String?) -> Unit) {
    val title = stringResource(R.string.receive_choose_asset)
    ModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().padding(start = PageGutter, end = PageGutter, bottom = 20.dp)) {
            Heading(title, compact = true)
            Column(Modifier.fillMaxWidth().selectableGroup().verticalScroll(rememberScrollState())) {
                for (token in listOf(null) + tokens) {
                    val id = token?.id
                    val selected = selectedId == id
                    val choice = id ?: RecipientChain.CKB.profileKey
                    Row(Modifier.fillMaxWidth().heightIn(min = ControlHeight).testTag("wallet-receive-asset-$choice")
                        .selectable(selected, role = Role.RadioButton) { select(id) }
                        .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (token == null) ChainMark(RecipientChain.CKB)
                        else WalletGlyph(R.drawable.stemkey_ic_coins)
                        Column(Modifier.weight(1f)) {
                            Text(token?.symbol ?: RecipientChain.CKB.label, style = MaterialTheme.typography.titleMedium)
                            if (id != null) PaymentAssetIdentity(id)
                        }
                        if (selected) WalletGlyph(R.drawable.stemkey_ic_check)
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
    }
}

@Composable
internal fun ReceiveAddress(chain: RecipientChain, address: String, profile: JSONObject?, accountName: String,
    modifier: Modifier, assetSymbol: String? = null, backLabel: String? = null, explorers: WalletExplorers? = null,
    readOnly: Boolean = false, assetTypeHash: String? = null, requestToken: PaymentAssetOption? = null,
    chooseAsset: (() -> Unit)? = null, selectNetwork: ((RecipientChain) -> Unit)? = null, back: () -> Unit) {
    val genesis = profile?.optJSONObject(chain.profileKey)?.optString("genesis")
    key(chain, genesis, address, assetSymbol, assetTypeHash, requestToken?.decimals, readOnly) {
        ReceiveAddressPage(chain, address, profile, accountName, modifier, assetSymbol, backLabel, explorers, readOnly,
            assetTypeHash, requestToken, chooseAsset, selectNetwork, back)
    }
}

@Composable
private fun ReceiveAddressPage(chain: RecipientChain, address: String, profile: JSONObject?, accountName: String,
    modifier: Modifier, assetSymbol: String?, backLabel: String?, explorers: WalletExplorers?, readOnly: Boolean,
    assetTypeHash: String?, requestToken: PaymentAssetOption?, chooseAsset: (() -> Unit)?,
    selectNetwork: ((RecipientChain) -> Unit)?, back: () -> Unit) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val locale = walletLocale()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var editing by rememberSaveable { mutableStateOf(false) }
    var amountInput by rememberSaveable { mutableStateOf("") }
    var inputLocale by rememberSaveable { mutableStateOf(locale.toLanguageTag()) }
    var requestLink by rememberSaveable { mutableStateOf<String?>(null) }
    var copiedText by remember { mutableStateOf<String?>(null) }
    var addressOnly by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val canRequest = profile != null && address.isNotEmpty() && (assetSymbol == null || requestToken != null)
    val request = remember(profile, address, chain, requestLink, canRequest, requestToken) {
        if (!canRequest) null else requestLink?.let { link ->
            runCatching {
                val request = PaymentRequest.read(link).also {
                    require(it.chain == chain && it.recipient == address)
                    it.requireProfile(checkNotNull(profile))
                }
                if (requestToken != null) request.bindToken(requestToken)
                else request.also { check(it.token == null) }
            }.getOrNull()
        }
    }
    val contextLine = listOfNotNull(chain.label, accountName, stringResource(R.string.read_only).takeIf { readOnly }).joinToString(" · ")
    val copyError = stringResource(R.string.error_receive_copy)
    val shareError = stringResource(R.string.error_receive_share)
    fun announce(message: String) {
        snackbar.currentSnackbarData?.dismiss()
        scope.launch { snackbar.showSnackbar(message) }
    }
    fun copy(label: String, text: String, success: String) {
        try {
            checkNotNull(context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(ClipData.newPlainText(label, text))
            copiedText = text
            announce(success)
        } catch (_: IllegalStateException) {
            announce(copyError)
        } catch (_: SecurityException) {
            announce(copyError)
        }
    }
    LaunchedEffect(copiedText) {
        if (copiedText != null) {
            kotlinx.coroutines.delay(1400)
            copiedText = null
        }
    }
    fun share(label: String, text: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        try {
            context.startActivity(Intent.createChooser(send, label))
        } catch (_: android.content.ActivityNotFoundException) {
            announce(shareError)
        } catch (_: SecurityException) {
            announce(shareError)
        }
    }
    val keyboard = LocalSoftwareKeyboardController.current
    fun cancelEdit() {
        keyboard?.hide()
        focus.clearFocus()
        error = null
        editing = false
    }
    BackHandler(enabled = editing, onBack = ::cancelEdit)
    if (editing) {
        val amountLocale = Locale.forLanguageTag(inputLocale)
        val tokenInput = DecimalInput(amountInput, inputLocale)
        val precision = requestToken?.decimals
        val tokenValue = precision?.let(tokenInput::token)
        val displayInput = if (amountLocale == locale) amountInput else runCatching {
            localizedDecimal(canonicalRequestAmount(amountInput, amountLocale), locale)
        }.getOrDefault(amountInput)
        Page(modifier, footer = {
            val ready = if (tokenValue == null) amountInput.isNotBlank() else tokenValue.canonical != null
            Primary(stringResource(R.string.create_payment_request), canRequest && ready) {
                try {
                    val configured = checkNotNull(profile)
                    requestLink = if (requestToken == null)
                        PaymentRequest.create(configured, chain, address, canonicalRequestAmount(amountInput, amountLocale)).link()
                    else PaymentRequest.createToken(configured, chain, address, checkNotNull(tokenValue?.canonical), requestToken).link()
                    addressOnly = false
                    cancelEdit()
                } catch (failure: Exception) {
                    error = failure.message ?: "Couldn't create this payment request"
                }
            }
        }) {
            PageHeading(stringResource(R.string.request_amount), contextLine, stringResource(R.string.back_receive), back = ::cancelEdit)
            if (requestToken != null && precision != null && tokenValue != null) {
                PaymentAssetIdentity(requestToken.typeHash)
                DecimalField(stringResource(R.string.requested_amount_token, requestToken.label), tokenInput, tokenValue, { value ->
                    inputLocale = value.inputLocale ?: locale.toLanguageTag()
                    amountInput = value.text
                    error = null
                }, decimals = precision)
            } else Field(stringResource(R.string.requested_amount_ckb), displayInput, {
                inputLocale = locale.toLanguageTag()
                amountInput = it.take(40)
                error = null
            }, type = KeyboardType.Decimal)
            Alert(error)
            WalletTextButton(onClick = { requestLink = null; cancelEdit() }) { Text(stringResource(R.string.address_only)) }
        }
        return
    }

    val paymentMode = request != null && !addressOnly
    val payload = if (paymentMode) checkNotNull(request).link() else address
    val addressLabel = stringResource(R.string.wallet_address)
    val requestLabel = stringResource(R.string.payment_request)
    val addressCopied = stringResource(R.string.receive_address_copied)
    val linkCopied = stringResource(R.string.receive_link_copied)
    val shareLabel = stringResource(if (paymentMode) R.string.share_payment_link else R.string.share_address)
    val title = when {
        assetSymbol != null -> stringResource(R.string.receive_asset, assetSymbol)
        paymentMode -> stringResource(R.string.payment_request_on_chain, chain.label)
        else -> stringResource(R.string.receive_on_chain, chain.label)
    }
    val networkName = profile?.optString("name")?.takeIf(String::isNotBlank)
    val copyAddress = { copy(addressLabel, address, addressCopied) }
    val sharePayload = { share(shareLabel, payload) }
    val editAmount = {
        snackbar.currentSnackbarData?.dismiss()
        amountInput = request?.let { localizedDecimal(it.amount, locale) }.orEmpty()
        inputLocale = locale.toLanguageTag()
        error = null
        editing = true
    }
    val addressDetails: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth().testTag("wallet-receive-address"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.chain_address, chain.label), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelLarge)
            SelectionContainer {
                Text(address.ifEmpty { stringResource(R.string.address_unavailable) },
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
            }
        }
    }
    val renderQr: @Composable (Modifier) -> Unit = { qrModifier ->
        if (payload.isNotEmpty()) BoxWithConstraints(qrModifier.aspectRatio(1f), contentAlignment = Alignment.Center) {
            val size = with(LocalDensity.current) { maxWidth.roundToPx().coerceAtLeast(1) }
            val qr = remember(payload, size) { WalletQr.bitmap(payload, size).asImageBitmap() }
            Image(qr, if (paymentMode) stringResource(R.string.payment_qr) else stringResource(R.string.receive_qr, chain.label),
                Modifier.fillMaxSize().testTag("wallet-receive-qr"), filterQuality = FilterQuality.None)
        }
    }
    BoxWithConstraints(modifier.testTag("wallet-receive")) {
        val wide = maxWidth >= 590.dp && maxWidth > maxHeight
        val wideQrSize = (maxHeight - 128.dp).coerceIn(120.dp, 198.dp)
        val backText = backLabel ?: assetSymbol ?: stringResource(R.string.back_assets)
        val copyLabel = stringResource(if (paymentMode) R.string.copy_payment_link else R.string.copy_address)
        val copyAction = if (paymentMode) ({ copy(requestLabel, payload, linkCopied) }) else copyAddress
        val actions: @Composable () -> Unit = {
            Column(Modifier.fillMaxWidth().then(if (paymentMode) Modifier.testTag("wallet-payment-link-actions") else Modifier)) {
                WalletActionPair(shareLabel, copyLabel, withIcons = true,
                    first = { size ->
                        WalletPrimaryButton(shareLabel, sharePayload, size,
                            enabled = payload.isNotEmpty(), icon = R.drawable.stemkey_ic_share_network)
                    },
                    second = { size ->
                        val icon = if (copiedText == payload) R.drawable.stemkey_ic_check else R.drawable.stemkey_ic_copy
                        WalletSecondaryButton(copyAction, size, enabled = paymentMode || address.isNotEmpty(), icon = icon) {
                            Text(copyLabel, textAlign = TextAlign.Center)
                        }
                    },
                )
            }
        }
        val receiveActions: @Composable () -> Unit = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (chooseAsset != null) WalletTextButton(onClick = chooseAsset, icon = R.drawable.stemkey_ic_caret_down) {
                    Text(stringResource(R.string.receive_choose_asset))
                }
                if (canRequest) WalletTextButton(onClick = editAmount, modifier = Modifier.heightIn(min = ControlHeight),
                    icon = R.drawable.stemkey_ic_pencil_simple) {
                    Text(stringResource(if (paymentMode) R.string.edit_amount else R.string.request_amount))
                }
            }
        }
        val codeContext: @Composable () -> Unit = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (networkName != null) Text(networkName, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium)
                if (paymentMode) CapacityHeadline(localizedDecimal(checkNotNull(request).amount, locale),
                    Modifier.testTag("wallet-request-amount"), unit = request.token?.option?.label ?: "CKB")
                if (request != null) ReceiveQrModes(paymentMode) { addressOnly = !it }
            }
        }
        val fixedActions: (@Composable () -> Unit)? = if (!wide && payload.isNotEmpty()) ({
            Column(Modifier.fillMaxWidth()) {
                SnackbarHost(snackbar)
                actions()
            }
        }) else null
        Page(Modifier.fillMaxSize(), footer = fixedActions, compact = wide) {
            PageHeading(if (selectNetwork == null) title else stringResource(R.string.receive),
                if (selectNetwork == null) contextLine else accountName, backText, back = back)
            if (selectNetwork != null) FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (network in RecipientChain.entries) WalletFilterChip(network == chain, { selectNetwork(network) },
                    label = { Text(network.label) }, modifier = Modifier.testTag("wallet-receive-${network.profileKey}"))
            }
            if (wide) Row(Modifier.fillMaxWidth().testTag("wallet-receive-wide"), horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.Top) {
                renderQr(Modifier.width(wideQrSize))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    codeContext()
                    actions()
                    receiveActions()
                    if (!paymentMode) addressDetails()
                }
            } else {
                codeContext()
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    renderQr(Modifier.widthIn(max = if (paymentMode) 208.dp else 232.dp).fillMaxWidth())
                }
                receiveActions()
                if (!paymentMode) addressDetails()
            }
            if (paymentMode) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(Modifier.fillMaxWidth().testTag("wallet-receive-address-actions"),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    addressDetails()
                    val icon = if (copiedText == address) R.drawable.stemkey_ic_check else R.drawable.stemkey_ic_copy
                    WalletTextButton(onClick = copyAddress, modifier = Modifier.heightIn(min = ControlHeight), icon = icon) {
                        Text(stringResource(R.string.copy_address_only))
                    }
                }
                request.token?.let { ReviewRow(stringResource(R.string.watch_asset_type_hash), it.typeHash, identifier = true) }
            }
            if (!paymentMode) {
                assetTypeHash?.let { ReviewRow(stringResource(R.string.capped_type_hash), it, identifier = true) }
                ExplorerAction(explorers?.address(chain, address))
            }
        }
        if (fixedActions == null) SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(horizontal = 24.dp, vertical = 8.dp))
    }
}

@Composable
private fun ReceiveQrModes(paymentMode: Boolean, choose: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().selectableGroup()) {
        for (payment in listOf(true, false)) {
            val selected = payment == paymentMode
            Column(Modifier.weight(1f).selectable(selected, role = Role.Tab) { choose(payment) },
                horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.fillMaxWidth().heightIn(min = ControlHeight).padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
                    Text(stringResource(if (payment) R.string.receive_qr_payment_tab else R.string.receive_qr_address_tab),
                        textAlign = TextAlign.Center, style = MaterialTheme.typography.labelLarge,
                        color = if (selected) colors.primary else colors.onSurfaceVariant)
                }
                HorizontalDivider(thickness = 2.dp, color = if (selected) colors.primary else colors.outlineVariant)
            }
        }
    }
}

@Composable
internal fun PendingRequestBanner(title: String, reviewLabel: String, enabled: Boolean, reviewIcon: Int? = null,
    review: () -> Unit, dismiss: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
        .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(14.dp)).padding(horizontal = 12.dp)) {
        val actions: @Composable () -> Unit = {
            WalletTextButton(onClick = review, enabled = enabled, icon = reviewIcon) { Text(reviewLabel) }
            WalletTextButton(onClick = dismiss, enabled = enabled) { Text(stringResource(R.string.dismiss)) }
        }
        if (maxWidth < 300.dp || LocalDensity.current.fontScale > 1.35f) {
            Column(Modifier.padding(top = 8.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                FlowRow { actions() }
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                actions()
            }
        }
    }
}

internal data class PaymentRequestReplacement(
    val recipient: String,
    val amount: DecimalInput,
    val maximum: Boolean,
    val removedAssets: List<String> = emptyList(),
    val resetCells: Boolean = false,
    val tokenAmount: DecimalInput? = null,
) {
    val replacesDraft get() = recipient.isNotBlank() || amount.text.isNotBlank() || maximum || removedAssets.isNotEmpty() ||
        resetCells || tokenAmount?.text?.isNotBlank() == true
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReviewPaymentRequest(model: WalletModel, result: Result<PaymentRequest>?, onDismiss: () -> Unit,
    onUse: (PaymentRequest) -> Unit, networkSettings: (() -> Unit)? = null, retry: (() -> Unit)? = null, recipientNumber: Int? = null,
    replacement: PaymentRequestReplacement? = null, newDraft: Boolean = false) {
    val request = result?.getOrNull()
    val token = request?.token
    val option = token?.option
    val changes = replacement?.takeIf(PaymentRequestReplacement::replacesDraft)
    var balanceAttempt by remember(request) { mutableIntStateOf(0) }
    val balance = if (request != null && option != null) {
        val reservations = model.balanceReservations(request.chain)
        val checked by key(request, model.profile, model.account, reservations, balanceAttempt) {
            produceState<Result<String>?>(null) {
                value = try {
                    Result.success(model.availablePaymentAsset(request.chain, PaymentAsset(option.kind, option.id)))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Result.failure(failure)
                }
            }
        }
        checked
    } else null
    val available = balance?.getOrNull()
    val insufficient = available != null && request != null && available.toBigDecimal() < request.amount.toBigDecimal()
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().testTag("wallet-payment-request-review").padding(start = 24.dp, end = 24.dp, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.review_payment_request), style = MaterialTheme.typography.headlineSmall)
            if (result == null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.checking_payment_request))
                }
            } else if (request != null) {
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val requestedAmount = localizedDecimal(request.amount, walletLocale())
                    val unit = option?.label ?: "CKB"
                    if (changes == null || token != null && changes.tokenAmount?.text.isNullOrBlank())
                        ReviewRow(stringResource(R.string.amount), "$requestedAmount $unit", emphasized = true)
                    val networkName = model.profile?.optString("name")
                    val network = listOfNotNull(request.chain.label, networkName?.takeUnless { it.isBlank() || it == request.chain.label })
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        ReviewRow(stringResource(R.string.payment_request_payer), model.accounts.selected.displayName(),
                            modifier = Modifier.weight(1f))
                        ReviewRow(stringResource(R.string.network), network.joinToString(" · "), modifier = Modifier.weight(1f))
                    }
                    if (option != null) {
                        val balanceText = when {
                            available != null -> "${localizedDecimal(available, walletLocale())} $unit"
                            balance?.isFailure == true -> stringResource(R.string.payment_request_balance_unavailable)
                            else -> stringResource(R.string.payment_request_balance_checking)
                        }
                        ReviewRow(stringResource(R.string.payment_request_balance), balanceText,
                            details = if (insufficient) listOf(stringResource(R.string.payment_request_balance_insufficient)) else emptyList(),
                            modifier = Modifier.testTag("wallet-payment-request-balance").semantics(mergeDescendants = true) {
                                liveRegion = LiveRegionMode.Polite
                            })
                        if (balance?.isFailure == true) WalletTextButton(onClick = { balanceAttempt++ }, enabled = !model.busy,
                            icon = R.drawable.stemkey_ic_arrows_clockwise) {
                            Text(stringResource(R.string.payment_request_retry_balance))
                        }
                    }
                    if (changes == null) {
                        if (recipientNumber != null) PaymentRequestNote(stringResource(R.string.payment_request_target_row, recipientNumber))
                        ReviewRow(stringResource(R.string.recipient), request.recipient, identifier = true)
                    } else {
                        Column(Modifier.testTag("wallet-request-replacement-effects")) {
                            val title = if (recipientNumber == null) stringResource(R.string.payment_request_changes)
                                else stringResource(R.string.payment_request_row_changes, recipientNumber)
                            Text(title, style = MaterialTheme.typography.titleSmall)
                            val previousAmount = if (changes.maximum) stringResource(R.string.max)
                                else changes.amount.display(walletLocale()).ifBlank { stringResource(R.string.payment_request_unset) }
                            if (token == null) ReviewRow(stringResource(R.string.amount),
                                stringResource(R.string.payment_request_amount_change, previousAmount, requestedAmount))
                            else {
                                val oldToken = changes.tokenAmount?.display(walletLocale())?.takeIf(String::isNotBlank)
                                if (oldToken != null) ReviewRow(stringResource(R.string.token_amount),
                                    stringResource(R.string.payment_request_amount_with_unit, oldToken, requestedAmount, unit))
                                if (changes.maximum || changes.amount.text.isNotBlank()) {
                                    val oldCapacity = if (changes.maximum) previousAmount else "$previousAmount CKB"
                                    ReviewRow(stringResource(R.string.payment_request_ckb_amount),
                                        stringResource(R.string.payment_request_value_change, oldCapacity, stringResource(R.string.payment_request_unset)))
                                }
                            }
                            val isSameRecipient = changes.recipient == request.recipient
                            if (!isSameRecipient) {
                                ReviewRow(stringResource(R.string.payment_request_current_recipient),
                                    changes.recipient.ifBlank { stringResource(R.string.payment_request_unset) },
                                    identifier = changes.recipient.isNotBlank())
                            }
                            ReviewRow(stringResource(if (isSameRecipient) R.string.recipient else R.string.payment_request_requested_recipient),
                                request.recipient, identifier = true)
                            changes.removedAssets.firstOrNull()?.let {
                                ReviewRow(stringResource(R.string.payment_request_removed_assets), it, details = changes.removedAssets.drop(1))
                            }
                            if (changes.resetCells) ReviewRow(stringResource(R.string.payment_request_funding),
                                stringResource(R.string.payment_request_reset_cells))
                        }
                    }
                    if (token != null) {
                        val typeLabel = stringResource(R.string.watch_asset_type_hash)
                        DetailsDisclosure(typeLabel, subtitle = option?.name?.takeIf { it != unit } ?: shortAssetId(token.typeHash)) {
                            ReviewRow(typeLabel, token.typeHash, identifier = true)
                        }
                    }
                    if (newDraft) PaymentRequestNote(stringResource(R.string.payment_request_new_draft_note))
                }
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val action = when {
                        newDraft && (insufficient || balance?.isFailure == true) -> stringResource(R.string.payment_request_save_draft)
                        newDraft -> stringResource(R.string.payment_request_create_draft)
                        changes != null && recipientNumber != null -> stringResource(R.string.payment_request_replace_recipient, recipientNumber)
                        changes != null -> stringResource(R.string.payment_request_replace_details)
                        else -> stringResource(R.string.payment_request_fill_details)
                    }
                    WalletPrimaryButton(action, { onUse(request) },
                        Modifier.fillMaxWidth().testTag("wallet-payment-request-confirm"),
                        enabled = !model.busy && (!newDraft || option == null || balance != null))
                }
            } else {
                val failure = result.exceptionOrNull()
                Alert(failure?.message ?: stringResource(R.string.payment_request_open_failed))
                if (networkSettings != null && (failure is PaymentRequestNetworkMismatch || failure is PaymentRequestNetworkRequired)) {
                    Primary(stringResource(R.string.payment_request_open_network_settings), icon = R.drawable.stemkey_ic_tree_structure,
                        action = networkSettings)
                } else if (retry != null && failure is PaymentRequestLookupUnavailable) {
                    Primary(stringResource(R.string.payment_request_retry), !model.busy, R.drawable.stemkey_ic_arrows_clockwise, retry)
                }
            }
            Secondary(stringResource(R.string.cancel), action = onDismiss)
        }
    }
}

@Composable
private fun PaymentRequestNote(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun KeepPaymentDraft(clear: () -> Unit) {
    WalletTextButton(onClick = clear, modifier = Modifier.testTag("wallet-keep-payment-draft")) {
        Text(stringResource(R.string.payment_request_keep_draft))
    }
}
