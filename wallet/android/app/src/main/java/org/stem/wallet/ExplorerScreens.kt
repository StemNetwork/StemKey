package org.stem.wallet

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import java.net.URI

@Composable
internal fun ExplorerAction(url: URI?, label: String = stringResource(R.string.view_explorer)) {
    if (url == null) return
    val context = LocalContext.current
    var unavailable by remember(url) { mutableStateOf(false) }
    WalletTextButton(modifier = Modifier.fillMaxWidth(), icon = R.drawable.stemkey_ic_arrow_square_out, onClick = {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url.toASCIIString())).addCategory(Intent.CATEGORY_BROWSABLE)
            context.startActivity(intent)
            unavailable = false
        } catch (_: ActivityNotFoundException) {
            unavailable = true
        }
    }) { Text(label) }
    if (unavailable) Alert(stringResource(R.string.explorer_no_browser))
}

@Composable
internal fun ExplorerSettingsScreen(model: WalletModel, modifier: Modifier, back: () -> Unit) {
    val profile = model.profile ?: return
    val urls = model.explorers(profile)
    val default = profile.optJSONObject("ckb")?.let { defaultCkbExplorer(it.optString("genesis"), it.optString("hrp")) }
    val focus = LocalFocusManager.current
    var ckb by rememberSaveable(profile) { mutableStateOf(urls.ckb?.toASCIIString().orEmpty()) }
    var stem by rememberSaveable(profile) { mutableStateOf(urls.stem?.toASCIIString().orEmpty()) }
    var invalid by rememberSaveable(profile) { mutableStateOf<RecipientChain?>(null) }
    Page(modifier, footer = {
        Primary(stringResource(R.string.save_explorers), !model.busy) {
            val ckbBase = try {
                explorerBase(ckb)
            } catch (_: IllegalArgumentException) {
                invalid = RecipientChain.CKB
                return@Primary
            }
            val stemBase = try {
                explorerBase(stem)
            } catch (_: IllegalArgumentException) {
                invalid = RecipientChain.STEM
                return@Primary
            }
            focus.clearFocus()
            if (model.saveExplorers(profile, ckbBase, stemBase)) back()
        }
    }) {
        PageHeading(stringResource(R.string.explorers), profile.optString("name"), stringResource(R.string.node_back_network), back = back)
        Field(stringResource(R.string.explorer_url, RecipientChain.CKB.label), ckb,
            { ckb = it.take(2048); invalid = null }, type = KeyboardType.Uri)
        if (default != null && ckb != default.toASCIIString()) {
            WalletTextButton(onClick = { ckb = default.toASCIIString(); invalid = null }) {
                Text(stringResource(R.string.use_official_explorer))
            }
        }
        Field(stringResource(R.string.explorer_url, RecipientChain.STEM.label), stem,
            { stem = it.take(2048); invalid = null }, type = KeyboardType.Uri)
        invalid?.let { Alert(stringResource(R.string.explorer_invalid, it.label)) }
        Text(stringResource(R.string.explorer_optional), color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium)
    }
}
