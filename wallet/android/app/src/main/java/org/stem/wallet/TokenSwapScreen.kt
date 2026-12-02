package org.stem.wallet

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.security.SecureRandom

internal enum class TokenSwapOperation(val wire: String, val action: Action) {
    POST("lock", Action.STEM_TOKEN_OFFER),
    TAKE("fill", Action.STEM_TOKEN_SWAP),
    CANCEL("cancel", Action.STEM_TOKEN_CANCEL_OFFER),
}

internal data class TokenSwapForm(
    val operation: TokenSwapOperation,
    val fee: String = "0.01",
    val point: JSONObject? = null,
    val offer: JSONObject? = null,
    val give: String? = null,
    val giveAmount: String = "",
    val wantedSeed: JSONObject? = null,
    val wantedAmount: String = "",
    val wantedOwner: String? = null,
    val salt: String = "",
)

internal fun newSwapSalt(): String {
    val digits = "0123456789abcdef"
    val bytes = ByteArray(32).also(SecureRandom()::nextBytes)
    return buildString(64) {
        for (byte in bytes) {
            append(digits[(byte.toInt() and 0xff) ushr 4])
            append(digits[byte.toInt() and 0x0f])
        }
    }
}

private enum class SwapPage { HOME, TAKE, POST, OFFERS }

@Composable
internal fun TokenSwapScreen(model: WalletModel, modifier: Modifier, posted: String?, openedPosted: () -> Unit,
    close: () -> Unit) {
    var page by rememberSaveable { mutableStateOf(SwapPage.HOME) }
    var giveId by rememberSaveable { mutableStateOf<String?>(null) }
    var wantId by rememberSaveable { mutableStateOf<String?>(null) }
    var giveAmount by rememberSaveable { mutableStateOf("") }
    var wantAmount by rememberSaveable { mutableStateOf("") }
    var input by rememberSaveable { mutableStateOf("") }
    var otherAddress by rememberSaveable { mutableStateOf("") }
    var remoteHolder by rememberSaveable { mutableStateOf<String?>(null) }
    var remoteTokens by remember { mutableStateOf(emptyList<CappedToken>()) }
    var loadingTokens by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var copied by remember { mutableStateOf<String?>(null) }
    var copying by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val context = LocalContext.current
    val coroutine = rememberCoroutineScope()
    val copyLabel = stringResource(R.string.swap_offer_code)
    val enabled = !model.busy && !copying && !loadingTokens
    val inventory = rememberAssetInventory(model, page == SwapPage.POST, 0, load = model::cappedTokens)
    val available = inventory.rows
    val held = available.filter { it.balance != "0" }
    val give = if (giveId == null) held.singleOrNull { it.id != wantId } else held.firstOrNull { it.id == giveId }
    val wantedOptions = (available + remoteTokens).distinctBy(CappedToken::id)
    val want = if (wantId == null) wantedOptions.singleOrNull { it.id != give?.id } else wantedOptions.firstOrNull { it.id == wantId }
    val savedOffers = model.activeReceipts().filter { it.action == Action.STEM_TOKEN_OFFER && it.rejected == null && it.swap != null }
    LaunchedEffect(remoteHolder) {
        val address = remoteHolder
        remoteTokens = emptyList()
        if (address != null) {
            loadingTokens = true
            try {
                remoteTokens = model.cappedTokens(address)
                if (remoteTokens.isEmpty()) error = context.getString(R.string.swap_address_no_tokens)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message
            } finally { loadingTokens = false }
        }
    }
    val offer = remember(input) { runCatching { JSONObject(input) }.getOrNull() }
    fun open(next: SwapPage) {
        focus.clearFocus()
        page = next
        copied = null
        error = null
        model.dismissError()
    }
    fun back() {
        if (page == SwapPage.HOME) close() else open(SwapPage.HOME)
    }
    fun importOffer(value: String) {
        input = value.take(4096)
        error = if (AssetSeed.read(runCatching { JSONObject(input) }.getOrNull()?.optJSONObject("out_point")) == null)
            context.getString(R.string.swap_offer_invalid) else null
        model.dismissError()
    }
    val importFromFile = rememberWalletFile(4096, ::importOffer, { error = it })
    LaunchedEffect(posted) {
        if (posted != null) {
            open(SwapPage.OFFERS)
            openedPosted()
        }
    }
    BackHandler(enabled) { back() }
    Page(modifier.testTag("wallet-token-swap"), footer = when (page) {
        SwapPage.TAKE -> ({
            val point = offer?.optJSONObject("out_point")
            Primary(stringResource(R.string.swap_review), enabled && AssetSeed.read(point) != null) {
                focus.clearFocus()
                model.reviewSwap(TokenSwapForm(TokenSwapOperation.TAKE, point = point, offer = offer))
            }
        })
        SwapPage.POST -> ({
            val send = give?.let { giveAmount.units(it.decimals) }
            val receive = want?.let { wantAmount.units(it.decimals) }
            Primary(stringResource(R.string.swap_review_offer),
                enabled && give != null && want?.seed != null && send != null && receive != null) {
                val hold = checkNotNull(give)
                val seed = checkNotNull(want?.seed)
                focus.clearFocus()
                model.reviewSwap(TokenSwapForm(TokenSwapOperation.POST, give = hold.id, giveAmount = checkNotNull(send),
                    wantedSeed = JSONObject().put("tx_hash", seed.transactionId).put("index", "0x" + seed.index.toString(16)),
                    wantedAmount = checkNotNull(receive),
                    wantedOwner = remoteHolder.takeIf { available.none { token -> token.id == want.id } },
                    salt = newSwapSalt()))
            }
        })
        SwapPage.HOME, SwapPage.OFFERS -> null
    }) {
        val title = when (page) {
            SwapPage.HOME -> R.string.token_swap
            SwapPage.TAKE -> R.string.swap_take_offer
            SwapPage.POST -> R.string.swap_post_offer
            SwapPage.OFFERS -> R.string.swap_your_offers
        }
        PageHeading(stringResource(title), "Stem",
            stringResource(if (page == SwapPage.HOME) R.string.back_assets else R.string.token_swap), enabled = enabled, back = ::back)
        when (page) {
            SwapPage.HOME -> {
                PreferenceRow(stringResource(R.string.swap_take_offer), enabled = enabled, icon = R.drawable.stemkey_ic_clipboard) {
                    open(SwapPage.TAKE)
                }
                PreferenceRow(stringResource(R.string.swap_post_offer), enabled = enabled, icon = R.drawable.stemkey_ic_plus) {
                    open(SwapPage.POST)
                }
                if (savedOffers.isNotEmpty()) PreferenceRow(stringResource(R.string.swap_your_offers), enabled = enabled,
                    icon = R.drawable.stemkey_ic_list_bullets) { open(SwapPage.OFFERS) }
            }
            SwapPage.TAKE -> {
                if (offer != null && AssetSeed.read(offer.optJSONObject("out_point")) != null) {
                    Text(stringResource(R.string.swap_offer_ready), color = MaterialTheme.colorScheme.tertiary,
                        style = MaterialTheme.typography.bodyMedium)
                }
                WalletActionPair(stringResource(R.string.paste), stringResource(R.string.swap_open_offer_file), withIcons = true,
                    first = { width ->
                        WalletSecondaryButton(onClick = {
                            val pasted = context.getSystemService(ClipboardManager::class.java)?.primaryClip
                                ?.getItemAt(0)?.text?.toString().orEmpty()
                            importOffer(pasted)
                        }, modifier = width, enabled = enabled, icon = R.drawable.stemkey_ic_clipboard) {
                            Text(stringResource(R.string.paste))
                        }
                    }, second = { width ->
                        WalletSecondaryButton(importFromFile, width, enabled = enabled, icon = R.drawable.stemkey_ic_file_arrow_up) {
                            Text(stringResource(R.string.swap_open_offer_file))
                        }
                    })
                DetailsDisclosure(copyLabel) {
                    Field(copyLabel, input, ::importOffer, lines = 3,
                        enabled = enabled, isError = input.isNotBlank() && offer == null, identifier = true)
                }
            }
            SwapPage.POST -> {
                when {
                    inventory.failed -> Text(stringResource(R.string.capped_load_error), color = MaterialTheme.colorScheme.error)
                    !inventory.loaded -> Text(stringResource(R.string.capped_loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    held.isEmpty() -> Text(stringResource(R.string.swap_need_tokens), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else -> {
                        SwapTokenChoice(R.string.swap_give, held.filter { it.id != wantId }, give, enabled) { giveId = it.id }
                        Field(stringResource(R.string.swap_give_amount), giveAmount, { giveAmount = it.take(80) },
                            type = KeyboardType.Decimal, enabled = enabled)
                        SwapTokenChoice(R.string.swap_get, wantedOptions.filter { it.id != give?.id }, want, enabled) { wantId = it.id }
                        DetailsDisclosure(stringResource(R.string.swap_find_token)) {
                            Field(stringResource(R.string.stem_recipient), otherAddress, { otherAddress = it.take(160); error = null },
                                enabled = enabled, identifier = true)
                            WalletTextButton(onClick = {
                                focus.clearFocus()
                                error = null
                                val address = otherAddress.trim()
                                if (address != remoteHolder) remoteHolder = address
                            }, enabled = enabled && otherAddress.isNotBlank() && otherAddress.trim() != remoteHolder) {
                                Text(stringResource(R.string.search))
                            }
                        }
                        Field(stringResource(R.string.swap_get_amount), wantAmount, { wantAmount = it.take(80) },
                            type = KeyboardType.Decimal, enabled = enabled)
                    }
                }
            }
            SwapPage.OFFERS -> {
                if (savedOffers.isEmpty()) Text(stringResource(R.string.swap_no_offers), color = MaterialTheme.colorScheme.onSurfaceVariant)
                for (post in savedOffers) key(post.id) {
                    val terms = remember(post.swap) { JSONObject(checkNotNull(post.swap)) }
                    val point = terms.getJSONObject("out_point")
                    val label = swapAmount(terms.getJSONObject("pay")) + " → " + swapAmount(terms.getJSONObject("receive"))
                    var expanded by rememberSaveable { mutableStateOf(false) }
                    var live by remember { mutableStateOf<Boolean?>(null) }
                    LaunchedEffect(expanded, post.certified) {
                        if (expanded && post.certified != null) {
                            try {
                                live = model.swapOfferLive(point)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                error = failure.message
                            }
                        }
                    }
                    val subtitle = when {
                        post.certified == null -> stringResource(R.string.swap_pending_offer)
                        live == false -> stringResource(R.string.swap_closed_offer)
                        else -> null
                    }
                    DetailsDisclosure(label, subtitle, expanded = expanded, onExpandedChange = { expanded = it }) {
                        if (live == true) {
                            WalletTextButton(onClick = {
                                copying = true
                                copied = null
                                error = null
                                coroutine.launch {
                                    try {
                                        val document = model.signSwapOffer(post.id)
                                        context.getSystemService(ClipboardManager::class.java)
                                            .setPrimaryClip(ClipData.newPlainText(copyLabel, document))
                                        copied = post.id
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        error = failure.message
                                    } finally { copying = false }
                                }
                            }, enabled = enabled, icon = R.drawable.stemkey_ic_copy) {
                                Text(stringResource(if (copied == post.id) R.string.swap_code_copied else R.string.swap_copy_offer))
                            }
                            WalletTextButton(onClick = {
                                model.reviewSwap(TokenSwapForm(TokenSwapOperation.CANCEL, point = point))
                            }, enabled = enabled) {
                                Text(stringResource(R.string.swap_cancel_offer))
                            }
                        }
                    }
                }
            }
        }
        Alert(error ?: model.error)
    }
}

@Composable
private fun SwapTokenChoice(@androidx.annotation.StringRes label: Int, tokens: List<CappedToken>, selected: CappedToken?,
    enabled: Boolean, choose: (CappedToken) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        PreferenceRow(stringResource(label), selected?.symbol, enabled && tokens.isNotEmpty()) { expanded = true }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            for (token in tokens) DropdownMenuItem(text = { Text("${token.name} · ${token.symbol}") }, onClick = {
                expanded = false
                choose(token)
            })
        }
    }
}

private fun String.units(decimals: Int): String? {
    val amount = trim().replace(',', '.')
    if (!Regex("[0-9]+(?:\\.[0-9]+)?").matches(amount) || amount.substringAfter('.', "").length > decimals) return null
    return amount.takeIf { it.toBigDecimal().signum() > 0 }
}

@Composable
internal fun SwapSummary(terms: JSONObject) {
    terms.optJSONObject("pay")?.let {
        ReviewRow(stringResource(R.string.swap_give), swapAmount(it), emphasized = true)
    }
    terms.optJSONObject("receive")?.let {
        ReviewRow(stringResource(R.string.swap_get), swapAmount(it), emphasized = true)
    }
    terms.optLongOrNull("expires")?.let {
        ReviewRow(stringResource(R.string.swap_expiry_height), localizedDecimal(it.toString(), walletLocale()))
    }
}

@Composable
private fun swapAmount(asset: JSONObject) =
    "${localizedDecimal(decimalUnits(asset.getString("units"), asset.getInt("decimals")), walletLocale())} ${asset.getString("symbol")}"
