package org.stem.wallet

import androidx.compose.ui.res.stringResource
import android.app.Activity
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager

@Composable
internal fun PasskeySettings(model: WalletModel, modifier: Modifier, back: () -> Unit) {
    val host = LocalContext.current as? Activity
    val focus = LocalFocusManager.current
    val password = rememberPasswordInput()
    val available = model.passkeys.configured && host != null
    LaunchedEffect(model.passkeyEnabled) { if (model.passkeyEnabled) password.clearText() }
    val canEnable = available && !model.busy && password.text.isNotEmpty()
    val enable: () -> Unit = {
        if (canEnable) {
            focus.clearFocus()
            model.enablePasskey(host, password.text.toString())
        }
    }
    val wrongPassword = model.error?.takeIf { it == WRONG_WALLET_PASSWORD && available && !model.passkeyEnabled }
    Page(modifier, footer = {
        when {
            model.passkeyEnabled -> Secondary(stringResource(R.string.remove_passkey), !model.busy, model::disablePasskey)
            available -> Primary(if (model.busy) stringResource(R.string.waiting_passkey) else stringResource(R.string.create_passkey),
                canEnable, enable)
        }
    }) {
        PageHeading(stringResource(R.string.passkey_unlock), backLabel = stringResource(R.string.back_settings), enabled = !model.busy, back = back)
        when {
            model.passkeyEnabled -> {
                ReviewRow(stringResource(R.string.status), stringResource(R.string.passkey_ready))
                Text(stringResource(R.string.passkey_uses),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            available -> {
                Text(stringResource(R.string.passkey_setup_hint),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                PasswordField(stringResource(R.string.wallet_password), password, enabled = !model.busy,
                    error = wrongPassword, onDone = enable, onEdit = model::dismissError)
            }
            else -> Text(stringResource(R.string.passkey_domain_missing),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Alert(model.error.takeUnless { it == wrongPassword })
    }
}
