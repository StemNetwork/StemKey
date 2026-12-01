package org.stem.wallet

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

internal enum class AccountPickerMode { LIST, RENAME, ADD, ADD_READ_ONLY }

@Composable
internal fun ManageAccountsPage(model: WalletModel, modifier: Modifier, manage: (AccountPickerMode) -> Unit, back: () -> Unit) {
    val account = model.accounts.selected
    Page(modifier) {
        PageHeading(stringResource(R.string.manage_accounts), backLabel = stringResource(R.string.back_settings), back = back)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            WalletGlyph(R.drawable.stemkey_ic_user_circle, 24.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.weight(1f)) {
                Text(account.displayName(), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.review_signing_account), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        DetailsDisclosure(stringResource(R.string.account_details)) {
            key(account.index) { SigningAccountDetails(model, account.index) }
        }
        Column {
            PreferenceRow(stringResource(R.string.choose_account), enabled = !model.busy, icon = R.drawable.stemkey_ic_users_three) {
                manage(AccountPickerMode.LIST)
            }
            PreferenceRow(stringResource(R.string.rename_account), enabled = !model.busy, icon = R.drawable.stemkey_ic_pencil_simple) {
                manage(AccountPickerMode.RENAME)
            }
            if (model.accounts.canAdd) PreferenceRow(stringResource(R.string.add_account), enabled = !model.busy,
                icon = R.drawable.stemkey_ic_user_plus) { manage(AccountPickerMode.ADD) }
            if (model.watchedAccounts.size < WatchAccount.LIMIT) PreferenceRow(stringResource(R.string.add_read_only),
                enabled = !model.busy && model.profile != null, icon = R.drawable.stemkey_ic_eye) { manage(AccountPickerMode.ADD_READ_ONLY) }
        }
    }
}

@Composable
private fun SigningAccountDetails(model: WalletModel, index: Int) {
    val keyResult by produceState<Result<String>?>(null, model) {
        value = try {
            Result.success(model.signingPublicKey(index))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }
    val key = keyResult?.getOrNull()
    when {
        key != null -> ReviewRow(stringResource(R.string.signing_public_key), key, identifier = true)
        keyResult == null -> Text(stringResource(R.string.signing_public_key_loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
        else -> Alert(stringResource(R.string.signing_public_key_unavailable))
    }
    val identity = model.account?.takeIf { it.optInt("account_index", -1) == index }
    if (identity == null) {
        Text(stringResource(R.string.account_addresses_require_network), color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        for (chain in RecipientChain.entries) {
            ReviewRow(stringResource(R.string.chain_address, chain.label), identity.getString(chain.profileKey), identifier = true)
        }
    }
}
