package org.stem.wallet

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.drop

internal const val WRONG_WALLET_PASSWORD = "Incorrect password or damaged wallet"
internal const val WRONG_BACKUP_PASSWORD = "Incorrect backup password or damaged file"
private const val MAX_NEW_PASSWORD_BYTES = 1024

internal fun newWalletPasswordProblem(password: CharSequence): String? {
    if (password.length > MAX_NEW_PASSWORD_BYTES) return "Choose a shorter password."
    if (Character.codePointCount(password, 0, password.length) < 12) return "Use a password of at least 12 characters"
    val bytes = password.toString().encodeToByteArray()
    return try {
        if (bytes.size > MAX_NEW_PASSWORD_BYTES) "Choose a shorter password." else null
    } finally {
        bytes.fill(0)
    }
}

internal fun passwordsReady(password: TextFieldState, confirmation: TextFieldState): Boolean =
    password.text.contentEquals(confirmation.text) && newWalletPasswordProblem(password.text) == null

@Composable
internal fun rememberPasswordInput(vararg keys: Any?): TextFieldState = remember(*keys) { TextFieldState() }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PasswordField(label: String, state: TextFieldState, enabled: Boolean = true, error: String? = null,
    leadingIcon: Int? = null, autofill: ContentType? = null, next: Boolean = false, onDone: (() -> Unit)? = null,
    onBlur: (() -> Unit)? = null, onEdit: (() -> Unit)? = null) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var revealed by remember(state) { mutableStateOf(false) }
    var focused by remember(state) { mutableStateOf(false) }
    val edit by rememberUpdatedState(onEdit)
    DisposableEffect(lifecycle, state) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) revealed = false
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val canShow = enabled && state.text.isNotEmpty()
    LaunchedEffect(canShow) { if (!canShow) revealed = false }
    if (onEdit != null) LaunchedEffect(state) {
        snapshotFlow { state.text }.drop(1).collect { edit?.invoke() }
    }
    val showing = revealed && canShow
    val action = when {
        onDone != null -> ImeAction.Done
        next -> ImeAction.Next
        else -> ImeAction.Default
    }
    OutlinedSecureTextField(state = state, enabled = enabled,
        modifier = Modifier.fillMaxWidth().testTag("wallet-field:$label")
            .onFocusChanged {
                if (focused && !it.isFocused) onBlur?.invoke()
                focused = it.isFocused
            }.then(if (autofill == null) Modifier else Modifier.semantics { contentType = autofill }),
        label = { Text(label) }, shape = ControlShape, textStyle = MaterialTheme.typography.bodyLarge,
        isError = error != null,
        supportingText = error?.let { message ->
            { Text(localizedWalletError(message), Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        },
        leadingIcon = leadingIcon?.let { icon -> { WalletGlyph(icon, 18.dp, color = MaterialTheme.colorScheme.onSurfaceVariant) } },
        trailingIcon = {
            val description = stringResource(if (showing) R.string.hide_password_field else R.string.show_password_field, label)
            WalletIconButton(onClick = { revealed = !showing }, enabled = canShow) {
                WalletGlyph(if (showing) R.drawable.stemkey_ic_eye_slash else R.drawable.stemkey_ic_eye, 20.dp, description = description)
            }
        },
        textObfuscationMode = if (showing) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = action),
        onKeyboardAction = onDone?.let { submit -> KeyboardActionHandler { submit() } })
}

@Composable
internal fun NewWalletPasswordFields(password: TextFieldState, confirmation: TextFieldState, passwordLabel: String,
    confirmationLabel: String, enabled: Boolean, onDone: () -> Unit, additionalProblem: String? = null, autofill: Boolean = false,
    onEdit: (() -> Unit)? = null) {
    var passwordChecked by remember(password) { mutableStateOf(false) }
    var confirmationChecked by remember(confirmation) { mutableStateOf(false) }
    val passwordProblem = if (password.text.isNotEmpty() && (passwordChecked || confirmation.text.isNotEmpty()))
        newWalletPasswordProblem(password.text) ?: additionalProblem else null
    val mismatch = confirmation.text.isNotEmpty() && !password.text.contentEquals(confirmation.text) &&
        (confirmationChecked || confirmation.text.length >= password.text.length)
    val contentType = ContentType.NewPassword.takeIf { autofill }
    PasswordField(passwordLabel, password, enabled, passwordProblem, autofill = contentType, next = true,
        onBlur = { passwordChecked = true }, onEdit = onEdit)
    PasswordField(confirmationLabel, confirmation, enabled, "Passwords must match".takeIf { mismatch },
        autofill = contentType, onDone = onDone, onBlur = { confirmationChecked = true }, onEdit = onEdit)
}
