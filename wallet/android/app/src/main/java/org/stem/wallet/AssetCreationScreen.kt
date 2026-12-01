package org.stem.wallet

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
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
    select: (AssetCreationKind) -> Unit, back: () -> Unit) {
    val focus = LocalFocusManager.current
    val choices = AssetCreationKind.entries.filter { it.supported(model.profile) }
    val selected = kind.takeIf { it in choices } ?: choices.firstOrNull()
    val header: @Composable ColumnScope.() -> Unit = {
        PageHeading(stringResource(R.string.asset_create), "Stem · ${model.accounts.selected.displayName()}",
            stringResource(R.string.back_assets), enabled = !model.busy, back = back)
        if (choices.isNotEmpty()) FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically) {
            for (choice in choices) {
                WalletFilterChip(selected == choice, onClick = {
                    if (selected != choice) {
                        focus.clearFocus()
                        model.dismissError()
                        select(choice)
                    }
                }, label = { Text(stringResource(choice.label)) }, enabled = !model.busy)
            }
        }
    }
    if (selected == null || model.account == null) {
        Page(modifier) {
            header()
            Text(stringResource(R.string.asset_create_no_deployment), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    } else drafts.SaveableStateProvider(selected.name) {
        when (selected) {
            AssetCreationKind.TOKEN -> CappedEditor(model, modifier, CappedOperation.CREATE, null, header = header, back = back)
            AssetCreationKind.COLLECTIBLE -> CollectibleEditor(model, modifier, CollectibleOperation.CREATE, null, back, header = header)
        }
    }
}
