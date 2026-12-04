package org.stem.wallet

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.json.JSONObject
import org.json.JSONTokener
import java.math.BigInteger
import java.text.NumberFormat

internal const val MAX_CKB_TYPE_SCRIPT_TEXT = 34 * 1024

internal fun activityFromCkbTypeScript(text: String): ActivityAsset {
    require(text.length <= MAX_CKB_TYPE_SCRIPT_TEXT)
    val parser = JSONTokener(text)
    val script = parser.nextValue() as? JSONObject ?: error("Expected a CKB Type script")
    require(parser.nextClean() == '\u0000' && script.length() == 3)
    val codeHash = parseActivityId(script.get("code_hash") as String) ?: error("Invalid CKB code hash")
    val hashType = (script.get("hash_type") as String).lowercase()
    val args = (script.get("args") as String).lowercase()
    require(args.startsWith("0x") && args.length % 2 == 0 && (2 until args.length).all { args[it] in "0123456789abcdef" })
    val canonical = JSONObject().put("code_hash", codeHash).put("hash_type", hashType).put("args", args)
    val hash = NativeWallet.run("ckb_script_hash", canonical) as String
    return ActivityAsset.ckbType(hash, canonical)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CkbTypeActivitySearch(onDismiss: () -> Unit, search: (ActivityAsset) -> Unit) {
    val context = LocalContext.current
    var text by rememberSaveable { mutableStateOf("") }
    var problem by rememberSaveable { mutableStateOf<Int?>(null) }
    fun edit(value: String) {
        text = value.take(MAX_CKB_TYPE_SCRIPT_TEXT + 1)
        problem = null
    }
    val issue = if (text.length > MAX_CKB_TYPE_SCRIPT_TEXT) R.string.activity_ckb_script_too_long else problem
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface) {
        val focus = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        Column(Modifier.fillMaxWidth().testTag("activity-ckb-script-search").verticalScroll(rememberScrollState())
            .padding(start = 24.dp, end = 24.dp, bottom = 18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.activity_find_ckb_script), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.activity_ckb_script_hint), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Field(stringResource(R.string.ckb_type_script_json), text, ::edit, lines = 4, identifier = true,
                modifier = Modifier.testTag("activity-ckb-script-input"), isError = issue != null,
                supportingText = issue?.let { stringResource(it) })
            WalletTextButton(onClick = {
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                val pasted = clipboard?.primaryClip?.getItemAt(0)?.text?.toString()
                if (pasted.isNullOrBlank()) problem = R.string.activity_ckb_script_clipboard_empty
                else {
                    edit(pasted)
                    focus.clearFocus()
                    keyboard?.hide()
                }
            }, icon = R.drawable.stemkey_ic_clipboard) { Text(stringResource(R.string.paste)) }
            Primary(stringResource(R.string.activity_search_ckb_cells), text.isNotBlank() && text.length <= MAX_CKB_TYPE_SCRIPT_TEXT,
                R.drawable.stemkey_ic_magnifying_glass) {
                val asset = runCatching { activityFromCkbTypeScript(text) }.getOrElse {
                    problem = R.string.activity_ckb_script_invalid
                    return@Primary
                }
                focus.clearFocus()
                keyboard?.hide()
                search(asset)
            }
            Secondary(stringResource(R.string.cancel), action = onDismiss)
        }
    }
}

@Composable
internal fun CopyCkbTypeScript(script: JSONObject) {
    val context = LocalContext.current
    val label = stringResource(R.string.ckb_copy_type_script)
    val clipboardLabel = stringResource(R.string.ckb_type_script_json)
    var copied by remember(script) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }
    WalletTextButton(onClick = {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText(clipboardLabel, script.toString()))
        copied = true
    }, icon = if (copied) R.drawable.stemkey_ic_check else R.drawable.stemkey_ic_copy) {
        Text(if (copied) stringResource(R.string.wallet_copied) else label)
    }
}

internal data class CkbHoldingCell(val outPoint: String, val capacity: BigInteger)

internal data class CkbTypedHolding(val hash: String, val script: JSONObject, val cells: List<CkbHoldingCell>) {
    val capacity = cells.fold(BigInteger.ZERO) { sum, cell -> sum + cell.capacity }
    val asset get() = ActivityAsset.ckbType(hash, script)
}

@Composable
internal fun CkbTypedHoldings(holdings: List<CkbTypedHolding>, query: String = "", enabled: Boolean = true,
    pins: Set<String> = emptySet(), togglePin: ((String) -> Unit)? = null,
    paymentToken: (String) -> CkbPaymentToken? = { null },
    paymentActions: @Composable (CkbPaymentToken) -> Unit = {}, openActivity: (ActivityAsset) -> Unit) {
    var shown by rememberSaveable(query) { mutableIntStateOf(12) }
    Column(Modifier.padding(top = 10.dp).testTag("ckb-typed-holdings"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.ckb_other_holdings), Modifier.semantics { heading() },
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
        for (holding in holdings.take(shown)) key(holding.hash) {
            CkbTypedHoldingRow(holding, enabled, holding.hash in pins, togglePin, paymentToken(holding.hash), paymentActions, openActivity)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        if (holdings.size > shown) Secondary(stringResource(R.string.collectible_more)) { shown += 12 }
    }
}

@Composable
private fun CkbTypedHoldingRow(holding: CkbTypedHolding, enabled: Boolean, pinned: Boolean, togglePin: ((String) -> Unit)?,
    token: CkbPaymentToken?, paymentActions: @Composable (CkbPaymentToken) -> Unit,
    openActivity: (ActivityAsset) -> Unit) {
    val locale = walletLocale()
    fun amount(units: BigInteger) = "${localizedDecimal(capacity(units.toString()), locale)} CKB"
    val count = holding.cells.size
    val cells = pluralStringResource(R.plurals.ckb_holding_cells, count, NumberFormat.getIntegerInstance(locale).format(count))
    val identity = if (token == null) shortAssetId(holding.hash)
        else stringResource(R.string.payment_asset_type_hash, shortPaymentAssetHash(holding.hash))
    val subtitle = listOf(cells, amount(holding.capacity), identity).joinToString(" · ")
    Column(Modifier.testTag("ckb-holding-${holding.hash}")) {
        DetailsDisclosure(token?.symbol ?: stringResource(R.string.ckb_holding_unidentified), subtitle = subtitle, pinned = pinned) {
            if (token != null) paymentActions(token)
            ReviewRow(stringResource(R.string.watch_asset_type_hash), holding.hash, identifier = true)
            WalletTextButton(onClick = { openActivity(token?.let(ActivityAsset::ckbToken) ?: holding.asset) }, enabled = enabled,
                icon = R.drawable.stemkey_ic_list_bullets, modifier = Modifier.testTag("ckb-holding-activity-${holding.hash}")) {
                Text(stringResource(R.string.watch_view_asset_activity))
            }
            if (togglePin != null) WalletTextButton(onClick = { togglePin(holding.hash) }, enabled = enabled,
                icon = if (pinned) R.drawable.stemkey_ic_push_pin_slash else R.drawable.stemkey_ic_push_pin,
                modifier = Modifier.testTag("ckb-holding-pin-${holding.hash}")) {
                Text(stringResource(if (pinned) R.string.asset_library_unpin else R.string.asset_library_pin))
            }
            DetailsDisclosure(stringResource(R.string.ckb_view_holding_cells)) {
                var shown by rememberSaveable(holding.hash) { mutableIntStateOf(12) }
                for (cell in holding.cells.take(shown)) {
                    ReviewRow(amount(cell.capacity), cell.outPoint, identifier = true, copySubject = stringResource(R.string.ckb_holding_outpoint))
                }
                if (count > shown) Secondary(stringResource(R.string.collectible_more)) { shown += 12 }
            }
            DetailsDisclosure(stringResource(R.string.ckb_view_type_script)) {
                CopyCkbTypeScript(holding.script)
                ReviewRow(stringResource(R.string.ckb_type_code_hash), holding.script.getString("code_hash"), identifier = true)
                val args = holding.script.getString("args")
                ReviewRow(stringResource(R.string.ckb_type_args), args, valueLines = 3.takeIf { args.length > 128 }, identifier = true)
                ReviewRow(stringResource(R.string.ckb_type_hash_mode), holding.script.getString("hash_type"))
            }
        }
    }
}
