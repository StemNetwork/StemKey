package org.stem.wallet

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun RecipientContactForm(model: WalletModel, chain: RecipientChain, contact: SavedRecipient?, initialAddress: String,
    addressEditable: Boolean, backLabel: String, close: () -> Unit) {
    val focus = LocalFocusManager.current
    var name by remember { mutableStateOf(contact?.name.orEmpty()) }
    var address by remember { mutableStateOf(contact?.address ?: initialAddress) }
    var saving by remember { mutableStateOf(false) }
    val validName = SavedRecipient.isValidName(name)
    val nameError = name.isNotBlank() && !validName
    LaunchedEffect(model.busy, saving) {
        if (saving && !model.busy) {
            saving = false
            if (model.error == null) close()
        }
    }
    Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Field(stringResource(R.string.recipient_name), name, { name = it }, enabled = !model.busy, isError = nameError,
            supportingText = if (nameError) stringResource(R.string.error_recipient_name_length) else null)
        if (addressEditable) Field(stringResource(R.string.contact_address), address, { address = it },
            lines = 2, identifier = true, enabled = !model.busy)
        Alert(model.error)
        if (contact != null) WalletTextButton(onClick = {
            focus.clearFocus()
            saving = true
            model.removeRecipient(contact)
        }, enabled = !model.busy, icon = R.drawable.stemkey_ic_trash) {
            Text(stringResource(R.string.remove_saved_recipient), color = MaterialTheme.colorScheme.error)
        }
    }
    Primary(stringResource(R.string.save_recipient), validName && address.isNotBlank() && !model.busy) {
        focus.clearFocus()
        saving = true
        model.saveRecipient(chain, name, address, contact)
    }
    Secondary(backLabel, !model.busy) {
        focus.clearFocus()
        model.dismissError()
        close()
    }
}

@Composable
internal fun RecipientContactActions(model: WalletModel, chain: RecipientChain, address: String) {
    val canonical = remember(model, model.profile, chain, address) { normalizedPaymentAddress(model, chain, address) } ?: return
    var editing by remember(model, model.profile, chain, canonical) { mutableStateOf(false) }
    val contact = model.savedRecipients(chain).firstOrNull { it.address == canonical }
    if (editing) {
        RecipientContactForm(model, chain, contact, canonical, addressEditable = false,
            backLabel = stringResource(R.string.back)) { editing = false }
    } else {
        WalletTextButton(onClick = {
            model.dismissError()
            editing = true
        }, enabled = !model.busy, icon = if (contact == null) R.drawable.stemkey_ic_user_plus else R.drawable.stemkey_ic_pencil_simple) {
            Text(stringResource(if (contact == null) R.string.save_recipient else R.string.edit_recipient))
        }
    }
}
