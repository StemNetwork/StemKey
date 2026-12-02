package org.stem.wallet

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import org.json.JSONObject

internal enum class AssetCreationKind(@get:StringRes val label: Int, val program: String, val action: Action) {
    TOKEN(R.string.asset_create_token, "capped_token", Action.STEM_TOKEN_CREATE),
    COLLECTIBLE(R.string.asset_create_collectible, "collectible", Action.STEM_COLLECTIBLE_CREATE);

    fun supported(profile: JSONObject?): Boolean = profile?.has(program) == true
}

internal fun Receipt.creationKind() = AssetCreationKind.entries.firstOrNull { it.action == action }

internal fun Receipt.creationAsset(kind: AssetCreationKind): JSONObject? =
    (if (kind == AssetCreationKind.TOKEN) supply else collectible)?.let { runCatching { JSONObject(it) }.getOrNull() }

@Composable
internal fun AssetCreationScreen(model: WalletModel, modifier: Modifier, kind: AssetCreationKind, drafts: SaveableStateHolder,
    back: () -> Unit) {
    val title = if (kind == AssetCreationKind.TOKEN) R.string.capped_create else R.string.collectible_create
    val header: @Composable ColumnScope.() -> Unit = {
        PageHeading(stringResource(title), "Stem · ${model.accounts.selected.displayName()}",
            stringResource(R.string.back_assets), enabled = !model.busy, back = back)
    }
    if (!kind.supported(model.profile) || model.account == null) {
        Page(modifier) {
            header()
            Text(stringResource(R.string.asset_create_no_deployment), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    } else drafts.SaveableStateProvider(kind.name) {
        when (kind) {
            AssetCreationKind.TOKEN -> CappedEditor(model, modifier, CappedOperation.CREATE, null, header = header, back = back)
            AssetCreationKind.COLLECTIBLE -> CollectibleEditor(model, modifier, CollectibleOperation.CREATE, null, back, header = header)
        }
    }
}
