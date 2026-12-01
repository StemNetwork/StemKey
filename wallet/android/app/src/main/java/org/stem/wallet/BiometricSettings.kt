package org.stem.wallet

import androidx.compose.ui.res.stringResource
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.fragment.app.FragmentActivity

@Composable
internal fun BiometricSettings(model: WalletModel, modifier: Modifier, back: () -> Unit) {
    val host = LocalContext.current as? FragmentActivity
    val focus = LocalFocusManager.current
    val password = rememberPasswordInput()
    var available by remember(host) { mutableStateOf(host != null && BiometricWallet.available(host)) }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        available = host != null && BiometricWallet.available(host)
    }
    LaunchedEffect(model.biometricEnabled) { if (model.biometricEnabled) password.clearText() }
    val canEnable = available && host != null && !model.busy && password.text.isNotEmpty()
    val enable: () -> Unit = {
        if (canEnable) {
            focus.clearFocus()
            model.enableBiometric(host, password.text.toString())
        }
    }
    val wrongPassword = model.error?.takeIf { it == WRONG_WALLET_PASSWORD && available && !model.biometricEnabled }
    Page(modifier, footer = {
        when {
            model.biometricEnabled -> Secondary(stringResource(R.string.disable_biometric), !model.busy, model::disableBiometric)
            available && host != null -> Primary(stringResource(R.string.enable_biometric), canEnable, enable)
        }
    }) {
        PageHeading(stringResource(R.string.biometric_unlock), backLabel = stringResource(R.string.back_settings), enabled = !model.busy, back = back)
        when {
            model.biometricEnabled ->
                ReviewRow(stringResource(R.string.status), if (available) stringResource(R.string.enabled_device) else stringResource(R.string.use_wallet_password))
            available -> {
                Text(stringResource(R.string.biometric_setup_hint),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                PasswordField(stringResource(R.string.wallet_password), password, enabled = !model.busy,
                    error = wrongPassword, onDone = enable, onEdit = model::dismissError)
            }
            else -> {
                Text(stringResource(R.string.biometric_device_setup_hint),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (host != null) Secondary(stringResource(R.string.android_security_settings), !model.busy) {
                    val intent = if (Build.VERSION.SDK_INT >= 30) {
                        Intent(Settings.ACTION_BIOMETRIC_ENROLL).putExtra(Settings.EXTRA_BIOMETRIC_AUTHENTICATORS_ALLOWED,
                            BiometricManager.Authenticators.BIOMETRIC_STRONG)
                    } else Intent(Settings.ACTION_SECURITY_SETTINGS)
                    settings.launch(intent)
                }
            }
        }
        Alert(model.error.takeUnless { it == wrongPassword })
    }
}
