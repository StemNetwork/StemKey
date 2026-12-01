package org.stem.wallet

import androidx.compose.foundation.text.input.clearText
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

private enum class WalletEdit { RENAME, REMOVE }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WalletLibraryPage(model: WalletModel, modifier: Modifier, backLabel: String, back: () -> Unit) {
    val library = model.walletLibrary
    val current = library.current
    val currentName = current?.displayName().orEmpty()
    var edit by remember { mutableStateOf<WalletEdit?>(null) }
    var name by remember { mutableStateOf("") }
    val password = rememberPasswordInput()
    var recoveryConfirmed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current

    LaunchedEffect(saving, model.busy) {
        if (saving && !model.busy) {
            saving = false
            if (model.error == null) edit = null
        }
    }

    Page(modifier.testTag("wallet-library"), footer = {
        if (library.canAdd) Primary(stringResource(R.string.add_wallet), !model.busy, R.drawable.stemkey_ic_plus, model::beginWalletAdd)
    }) {
        PageHeading(stringResource(R.string.wallets), backLabel = backLabel, enabled = !model.busy, back = back)
        for (wallet in library.wallets) {
            val active = wallet.id == library.active
            val colors = MaterialTheme.colorScheme
            Surface(shape = MaterialTheme.shapes.large,
                color = if (active) colors.primary.copy(alpha = .1f) else colors.surfaceContainer) {
                Row(Modifier.fillMaxWidth().heightIn(min = ControlHeight).testTag("wallet-slot-${wallet.id}")
                    .selectable(active, enabled = !model.busy, role = Role.RadioButton) {
                        if (active) back() else model.selectWallet(wallet.id)
                    }.padding(CardInsets),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(wallet.displayName(), style = MaterialTheme.typography.titleMedium)
                        Text(if (active) stringResource(R.string.selected_wallet) else stringResource(R.string.locked), color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    RadioButton(selected = active, onClick = null)
                }
            }
        }
        if (current != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                WalletTextButton(enabled = !model.busy, onClick = {
                    model.dismissError()
                    name = currentName
                    edit = WalletEdit.RENAME
                }) { Text(stringResource(R.string.rename_wallet)) }
                if (model.unlocked) WalletTextButton(enabled = !model.busy, onClick = {
                    model.dismissError()
                    password.clearText()
                    recoveryConfirmed = false
                    edit = WalletEdit.REMOVE
                }) { Text(stringResource(R.string.remove_wallet), color = MaterialTheme.colorScheme.error) }
            }
        }
        if (edit == null) Alert(model.error)
    }

    val action = edit
    if (current != null && action != null) {
        val close = {
            if (!model.busy) {
                password.clearText()
                model.dismissError()
                edit = null
            }
        }
        ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)
                .padding(bottom = 24.dp).testTag("wallet-library-edit"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (action == WalletEdit.RENAME) {
                    Heading(stringResource(R.string.rename_wallet))
                    Field(stringResource(R.string.wallet_name), name, { name = it.take(64) })
                    Alert(model.error)
                    Primary(stringResource(R.string.save_name), !model.busy && name.isNotBlank() && name.trim() != currentName) {
                        focus.clearFocus()
                        saving = true
                        model.renameWallet(name)
                    }
                } else {
                    Heading(stringResource(R.string.remove_named_wallet, currentName))
                    Text(stringResource(R.string.remove_wallet_hint),
                        style = MaterialTheme.typography.bodyMedium)
                    val wrongPassword = model.error?.takeIf { it == WRONG_WALLET_PASSWORD }
                    PasswordField(stringResource(R.string.wallet_password), password, enabled = !model.busy,
                        error = wrongPassword, onEdit = model::dismissError)
                    RecoveryConfirmation(stringResource(R.string.saved_wallet_recovery), recoveryConfirmed, !model.busy) {
                        recoveryConfirmed = it
                    }
                    Alert(model.error.takeUnless { it == wrongPassword })
                    Primary(stringResource(R.string.remove_from_device), !model.busy && recoveryConfirmed && password.text.isNotEmpty()) {
                        focus.clearFocus()
                        saving = true
                        model.removeWallet(password.text.toString(), recoveryConfirmed)
                        password.clearText()
                    }
                }
                Secondary(stringResource(R.string.cancel), !model.busy, close)
            }
        }
    }
}

@Composable
internal fun RecoveryConfirmation(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, enabled = enabled,
        role = Role.Checkbox, onValueChange = change), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Checkbox(checked, null, enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}
