package org.stem.wallet

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal enum class WalletAppearance(val preference: String, val label: Int) {
    SYSTEM("system", R.string.language_system),
    LIGHT("light", R.string.appearance_light),
    DARK("dark", R.string.appearance_dark);

    @Composable
    fun isDark(): Boolean = isDark(LocalConfiguration.current)

    fun isDark(configuration: Configuration): Boolean = when (this) {
        SYSTEM -> configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        LIGHT -> false
        DARK -> true
    }

    companion object {
        fun fromPreference(value: String?) = entries.firstOrNull { it.preference == value } ?: DARK
    }
}

@Composable
internal fun AppearanceEntry(model: WalletModel) {
    var choosing by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val title = stringResource(R.string.appearance)
    PreferenceRow(
        title, stringResource(model.appearance.label), enabled = !model.busy, tag = "wallet-appearance", icon = R.drawable.stemkey_ic_circle_half_tilt,
    ) {
        focus.clearFocus()
        choosing = true
    }
    if (choosing) PreferenceChoiceSheet(
        title = title,
        options = WalletAppearance.entries,
        selection = model.appearance,
        label = WalletAppearance::label,
        tag = { "wallet-appearance-${it.preference}" },
        onDismiss = { choosing = false },
    ) { selected ->
        choosing = false
        model.selectAppearance(selected)
    }
}
