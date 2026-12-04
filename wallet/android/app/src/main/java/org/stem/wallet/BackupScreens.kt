package org.stem.wallet

import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import android.app.Activity
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
internal fun BackupHome(model: WalletModel, modifier: Modifier, backLabel: String, next: (check: Boolean) -> Unit,
    sendDevice: (() -> Unit)? = null, google: ((check: Boolean) -> Unit)? = null, passkey: (() -> Unit)? = null,
    restore: () -> Unit, viewPhrase: () -> Unit, back: () -> Unit) {
    Page(modifier.testTag("backup-home")) {
        PageHeading(stringResource(R.string.backups_recovery), stringResource(R.string.backups_recovery_description),
            backLabel, back = back)
        RecoveryCopyCard(model)
        Primary(stringResource(R.string.create_encrypted_backup), !model.busy, R.drawable.stemkey_ic_file_lock) { next(false) }
        Column {
            PreferenceRow(stringResource(R.string.restore_wallet), enabled = !model.busy, icon = R.drawable.stemkey_ic_archive, action = restore)
            PreferenceRow(stringResource(R.string.view_recovery_phrase), enabled = !model.busy, icon = R.drawable.stemkey_ic_eye, action = viewPhrase)
        }
        Column {
            PreferenceRow(stringResource(R.string.check_backup_file), enabled = !model.busy,
                icon = R.drawable.stemkey_ic_file_magnifying_glass) { next(true) }
            if (model.passkeyEnabled && passkey != null) PreferenceRow(stringResource(R.string.create_passkey_backup), enabled = !model.busy,
                icon = R.drawable.stemkey_ic_key, action = passkey)
            if (sendDevice != null) PreferenceRow(stringResource(R.string.backup_wallet_to_device), enabled = !model.busy,
                icon = R.drawable.stemkey_ic_devices, action = sendDevice)
            if (google != null) {
                PreferenceRow(stringResource(R.string.save_to_drive), enabled = !model.busy,
                    icon = R.drawable.stemkey_ic_cloud_arrow_up) { google(false) }
                PreferenceRow(stringResource(R.string.check_drive_backup), enabled = !model.busy,
                    icon = R.drawable.stemkey_ic_cloud_arrow_down) { google(true) }
            }
        }
    }
}

@Composable
internal fun BackupRestoreSources(modifier: Modifier, canAdd: Boolean, file: () -> Unit, phrase: () -> Unit,
    drive: () -> Unit, device: () -> Unit, back: () -> Unit) {
    Page(modifier) {
        PageHeading(stringResource(R.string.restore_wallet), stringResource(R.string.restore_adds_wallet),
            stringResource(R.string.back_backups), back = back)
        WalletRestoreMethods(canAdd, file, phrase, drive, device)
        if (!canAdd) Alert(stringResource(R.string.error_wallet_library_full))
    }
}

@Composable
internal fun WalletRestoreMethods(enabled: Boolean, file: () -> Unit, phrase: () -> Unit, drive: () -> Unit, device: () -> Unit) {
    Column {
        PreferenceRow(stringResource(R.string.restore_use_phrase), enabled = enabled,
            icon = R.drawable.stemkey_ic_key, action = phrase)
        PreferenceRow(stringResource(R.string.restore_backup_file), enabled = enabled,
            icon = R.drawable.stemkey_ic_file_lock, action = file)
        DetailsDisclosure(stringResource(R.string.restore_other_methods)) {
            PreferenceRow(stringResource(R.string.restore_google_drive), enabled = enabled,
                icon = R.drawable.stemkey_ic_cloud_arrow_down, action = drive)
            PreferenceRow(stringResource(R.string.receive_wallet_device), enabled = enabled,
                icon = R.drawable.stemkey_ic_arrow_down_left, action = device)
        }
    }
}

@Composable
internal fun RestoreWalletPhrasePage(model: WalletModel, modifier: Modifier, nameWallet: Boolean, addToLibrary: Boolean = false,
    back: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var phrase by remember { mutableStateOf("") }
    var phraseFocused by remember { mutableStateOf(false) }
    var phraseChecked by remember { mutableStateOf(false) }
    var validPhrase by remember(phrase) { mutableStateOf<Boolean?>(null) }
    val password = rememberPasswordInput()
    val confirmation = rememberPasswordInput()
    val focus = LocalFocusManager.current
    LaunchedEffect(phrase) {
        val entered = phrase
        validPhrase = entered.isNotBlank() && withContext(Dispatchers.Default) {
            val bytes = entered.trim().toByteArray()
            try {
                NativeWallet.run("validate_mnemonic", secret = bytes)
                true
            } catch (_: IllegalStateException) {
                false
            } finally {
                bytes.fill(0)
            }
        }
    }
    val canRestore = !model.busy && validPhrase == true && passwordsReady(password, confirmation)
    val restore: () -> Unit = {
        if (canRestore) {
            focus.clearFocus()
            model.create(phrase, password.text.toString(), confirmation.text.toString(), name.takeIf { it.isNotBlank() },
                addToLibrary = addToLibrary)
        }
    }
    Page(modifier, footer = {
        Primary(stringResource(if (model.busy) R.string.saving else R.string.restore_wallet),
            canRestore, R.drawable.stemkey_ic_key, restore)
    }) {
        if (!addToLibrary) Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            LanguageEntry(!model.busy, compact = true)
        }
        PageHeading(stringResource(R.string.restore_use_phrase), stringResource(R.string.restore_phrase_scope), stringResource(R.string.back),
            enabled = !model.busy, back = back)
        val phraseError = phraseChecked && validPhrase == false
        Field(stringResource(R.string.recovery_phrase), phrase, { phrase = it; model.dismissError() }, lines = 3,
            type = KeyboardType.Password, autoCorrect = false, enabled = !model.busy, isError = phraseError,
            supportingText = stringResource(if (phraseError) R.string.restore_phrase_invalid else R.string.restore_phrase_lengths),
            modifier = Modifier.onFocusChanged {
                if (phraseFocused && !it.isFocused) phraseChecked = true
                phraseFocused = it.isFocused
            })
        if (nameWallet) Field(stringResource(R.string.wallet_name), name, { name = it.take(64) }, enabled = !model.busy)
        NewWalletPasswordFields(password, confirmation, stringResource(R.string.password_min), stringResource(R.string.confirm_password),
            enabled = !model.busy, onDone = restore, onEdit = model::dismissError)
        Alert(model.error)
    }
}

private class PhraseVerification(val password: String)

@Composable
internal fun RecoveryPhrasePage(model: WalletModel, modifier: Modifier, back: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val focus = LocalFocusManager.current
    val password = rememberPasswordInput()
    var request by remember { mutableStateOf<PhraseVerification?>(null) }
    var words by remember { mutableStateOf(emptyList<String>()) }
    var error by remember { mutableStateOf<String?>(null) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                request = null
                password.clearText()
                words = emptyList()
                error = null
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(request) {
        val submitted = request ?: return@LaunchedEffect
        try {
            model.viewRecoveryPhrase(submitted.password) { phrase ->
                if (request === submitted && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    words = phrase.toString(Charsets.UTF_8).trim().split(Regex("[\\s\\p{Z}]+"))
                }
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            if (request === submitted) error = failure.message ?: "Wallet operation failed"
        } finally {
            if (request === submitted) request = null
        }
    }
    val verify: () -> Unit = {
        if (request == null && password.text.isNotEmpty()) {
            focus.clearFocus()
            request = PhraseVerification(password.text.toString())
            password.clearText()
            error = null
        }
    }
    Page(modifier, footer = {
        if (words.isEmpty()) {
            Primary(stringResource(if (request == null) R.string.view_recovery_phrase else R.string.opening),
                enabled = request == null && password.text.isNotEmpty(), icon = R.drawable.stemkey_ic_eye, action = verify)
        } else {
            Primary(stringResource(R.string.hide_recovery_phrase), icon = R.drawable.stemkey_ic_eye_slash) { words = emptyList() }
        }
    }) {
        PageHeading(stringResource(R.string.recovery_phrase),
            stringResource(if (words.isEmpty()) R.string.recovery_phrase_verify_password else R.string.recovery_phrase_privacy),
            stringResource(R.string.back_backups), back = back)
        if (words.isEmpty()) {
            PasswordField(stringResource(R.string.wallet_password), password, enabled = request == null, error = error,
                leadingIcon = R.drawable.stemkey_ic_lock_simple, onDone = verify, onEdit = { error = null })
        } else {
            Column(Modifier.fillMaxWidth().testTag("wallet-recovery-words"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                words.chunked(2).forEachIndexed { rowIndex, row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        row.forEachIndexed { index, word ->
                            Text("${rowIndex * 2 + index + 1}. $word", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun RecoveryReminder(model: WalletModel, openBackups: () -> Unit) {
    val title = when {
        model.recoveryCopy == null -> R.string.recovery_copy_missing
        !model.recoveryChanges.isNullOrEmpty() -> R.string.recovery_copy_update
        else -> return
    }
    val colors = MaterialTheme.colorScheme
    WalletTextButton(openBackups, Modifier.fillMaxWidth().testTag("wallet-recovery-reminder"), enabled = !model.busy,
        contentPadding = PaddingValues(vertical = 5.dp), icon = R.drawable.stemkey_ic_archive) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(R.string.back_up_wallet), style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
            Text(stringResource(title), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        WalletGlyph(R.drawable.stemkey_ic_caret_right, 16.dp, color = colors.onSurfaceVariant)
    }
}

@Composable
internal fun RecoveryCopyCard(model: WalletModel) {
    val copy = model.recoveryCopy
    val changes = model.recoveryChanges.orEmpty()
    val title = when {
        copy == null -> R.string.recovery_copy_missing
        changes.isNotEmpty() -> R.string.recovery_copy_update
        model.recoveryChanges != null -> R.string.recovery_copy_current
        else -> R.string.recovery_copy_recorded
    }
    Column(Modifier.fillMaxWidth().testTag("wallet-recovery-status").padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
        if (copy == null) {
            Text(stringResource(R.string.recovery_copy_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            val method = when (copy.method) {
                BackupCopyMethod.FILE -> R.string.recovery_copy_file
                BackupCopyMethod.DRIVE -> R.string.backup_saved_to_drive
                BackupCopyMethod.CHECKED -> R.string.recovery_copy_checked
                BackupCopyMethod.RESTORED -> R.string.recovery_copy_restored
            }
            val date = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
                .withLocale(walletLocale()).withZone(ZoneId.systemDefault()).format(copy.savedAt)
            Text(stringResource(method), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            ReviewRow(stringResource(R.string.saved), date)
            if (changes.isNotEmpty()) ReviewRow(stringResource(R.string.changed_since_backup), backupChangesLabel(changes))
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
internal fun ExportBackup(model: WalletModel, modifier: Modifier, back: () -> Unit, withPasskey: Boolean = false) {
    val host = LocalContext.current as? Activity
    val password = rememberPasswordInput()
    var choosingDestination by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        model.savePreparedBackup(it)
        choosingDestination = false
    }
    LaunchedEffect(model.backupReady, choosingDestination) {
        if (model.backupReady && !choosingDestination) {
            choosingDestination = true
            password.clearText()
            picker.launch(if (withPasskey) "stem-wallet-passkey.stembak" else "stem-wallet-backup.stembak")
        }
    }
    val canPrepare = !model.busy && !model.backupReady && password.text.isNotEmpty()
    val prepare: () -> Unit = {
        if (canPrepare) {
            focus.clearFocus()
            model.prepareBackup(password.text.toString())
        }
    }
    val wrongPassword = model.error?.takeIf { it == WRONG_WALLET_PASSWORD && !withPasskey }
    Page(modifier, footer = {
        if (model.backupSaved) Primary(stringResource(R.string.done), action = back)
        else if (withPasskey) Primary(if (model.busy) stringResource(R.string.working) else stringResource(R.string.use_passkey), host != null && !model.busy && !model.backupReady) {
            if (host != null) model.preparePasskeyBackup(host)
        }
        else Primary(if (model.busy) stringResource(R.string.working) else stringResource(R.string.choose_save_destination), canPrepare, prepare)
    }) {
        val title = if (model.backupSaved) stringResource(R.string.backup_saved) else if (withPasskey) stringResource(R.string.create_passkey_backup) else stringResource(R.string.create_encrypted_backup)
        PageHeading(title, backLabel = stringResource(R.string.back_backups),
            enabled = !model.busy, back = back)
        if (model.backupSaved) {
            Text(if (withPasskey) stringResource(R.string.backup_keep_passkey)
                else stringResource(R.string.backup_keep_password), style = MaterialTheme.typography.bodyMedium)
        } else {
            if (withPasskey) Text(stringResource(R.string.backup_export_passkey), style = MaterialTheme.typography.bodyMedium)
            else {
                Text(stringResource(R.string.backup_export_password), style = MaterialTheme.typography.bodyMedium)
                PasswordField(stringResource(R.string.wallet_password), password, enabled = !model.busy && !model.backupReady,
                    error = wrongPassword, onDone = prepare, onEdit = model::dismissError)
            }
            BackupAppHistoryNotice(model)
        }
        Alert(model.error.takeUnless { it == wrongPassword })
    }
}

@Composable
internal fun BackupAppHistoryNotice(model: WalletModel) {
    if (model.appStoreError != null) Alert("Saved app history is unavailable for this backup.")
}

@Composable
internal fun OpenBackup(model: WalletModel, modifier: Modifier, checkWallet: Boolean, nameWallet: Boolean = false,
    addToLibrary: Boolean = false, back: () -> Unit) {
    val host = LocalContext.current as? Activity
    var file by rememberSaveable { mutableStateOf<Uri?>(null) }
    val backupPassword = rememberPasswordInput()
    val password = rememberPasswordInput()
    val confirmation = rememberPasswordInput()
    var walletName by remember { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val review = model.backupReview
    var passkeyFile by remember(file) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(file) {
        file?.let { selected ->
            passkeyFile = try { model.isPasskeyBackup(selected) }
            catch (failure: CancellationException) { throw failure }
            catch (_: Exception) { false }
        }
    }
    LaunchedEffect(review, backupPassword.text.isEmpty(), passkeyFile) {
        if (!checkWallet && review != null && passkeyFile == false && backupPassword.text.isEmpty()) model.clearBackupReview()
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { selected ->
        if (selected != null) {
            file = selected
            backupPassword.clearText()
            password.clearText()
            confirmation.clearText()
            model.clearBackupReview()
        }
    }
    val chooseFile = { picker.launch(arrayOf("*/*")) }
    val canRestore = !model.busy && passkeyFile != null && passwordsReady(password, confirmation)
    val canOpen = !model.busy && passkeyFile == false && backupPassword.text.isNotEmpty()
    val restore: () -> Unit = restore@{
        val selected = file ?: return@restore
        if (!canRestore) return@restore
        focus.clearFocus()
        val name = walletName.takeIf { it.isNotBlank() }
        val newPassword = password.text.toString()
        val confirmed = confirmation.text.toString()
        if (passkeyFile == true && host != null) model.restorePasskeyBackup(host, selected, newPassword, confirmed, name, addToLibrary)
        else model.restoreBackup(selected, backupPassword.text.toString(), newPassword, confirmed, name, addToLibrary)
    }
    val open: () -> Unit = open@{
        val selected = file ?: return@open
        if (!canOpen) return@open
        focus.clearFocus()
        model.inspectBackup(selected, backupPassword.text.toString(), checkWallet)
    }
    val wrongPassword = model.error?.takeIf { it == WRONG_BACKUP_PASSWORD && review == null && passkeyFile == false }
    Page(modifier, footer = {
        val selected = file
        when {
            review != null && checkWallet -> Primary(stringResource(R.string.done), action = back)
            review != null && selected != null -> Primary(if (model.busy) stringResource(R.string.restoring) else stringResource(R.string.restore_this_wallet),
                canRestore, restore)
            selected != null && passkeyFile == true -> Primary(if (model.busy) stringResource(R.string.opening) else stringResource(R.string.open_with_passkey),
                !model.busy && host != null && model.passkeys.configured) {
                if (host != null) model.inspectPasskeyBackup(host, selected, checkWallet)
            }
            selected != null -> Primary(if (model.busy) stringResource(R.string.opening) else stringResource(R.string.open_backup),
                canOpen, open)
            else -> Primary(stringResource(R.string.choose_backup_file), !model.busy, R.drawable.stemkey_ic_file_arrow_up, chooseFile)
        }
    }) {
        val title = when {
            review != null -> if (checkWallet) stringResource(R.string.backup_verified) else stringResource(R.string.review_backup)
            checkWallet -> stringResource(R.string.check_backup_file)
            else -> stringResource(R.string.restore_backup_file)
        }
        PageHeading(title, backLabel = if (checkWallet) stringResource(R.string.back_backups) else stringResource(R.string.back_restore_wallet), enabled = !model.busy, back = back)
        if (review != null) {
            BackupFacts(review)
            if (review.changedSections.isNotEmpty()) {
                ReviewRow(stringResource(R.string.changed_since_backup), backupChangesLabel(review.changedSections))
            }
            if (!checkWallet) {
                if (nameWallet) Field(stringResource(R.string.wallet_name), walletName, { walletName = it.take(64) })
                NewWalletPasswordFields(password, confirmation, stringResource(R.string.new_wallet_password_min),
                    stringResource(R.string.confirm_new_wallet_password), !model.busy, restore, onEdit = model::dismissError)
            }
        } else if (file != null) {
            when (passkeyFile) {
                true -> Text(if (model.passkeys.configured) stringResource(R.string.use_matching_passkey)
                    else stringResource(R.string.backup_domain_required), style = MaterialTheme.typography.bodyMedium)
                false -> {
                    Text(stringResource(R.string.use_original_backup_password), style = MaterialTheme.typography.bodyMedium)
                    PasswordField(stringResource(R.string.backup_file_password), backupPassword, enabled = !model.busy,
                        error = wrongPassword, onDone = open, onEdit = model::dismissError)
                }
                null -> Text(stringResource(R.string.checking_backup_file), style = MaterialTheme.typography.bodyMedium)
            }
        } else {
            Text(stringResource(R.string.backup_choose_hint),
                style = MaterialTheme.typography.bodyMedium)
        }
        if (file != null) WalletTextButton(onClick = chooseFile, enabled = !model.busy,
            modifier = Modifier.testTag("wallet-replace-backup-file")) { Text(stringResource(R.string.choose_different_file)) }
        Alert(model.error.takeUnless { it == wrongPassword })
    }
}

@Composable
internal fun BackupFacts(review: BackupReview) {
    ReviewRow(stringResource(R.string.selected_account), review.selectedAccount.displayName())
    val accounts = pluralStringResource(R.plurals.backup_account_count, review.accounts, review.accounts)
    val recipients = pluralStringResource(R.plurals.backup_recipient_count, review.recipients, review.recipients)
    ReviewRow(stringResource(R.string.accounts_recipients), "$accounts · $recipients")
    if (review.contractRequests > 0 || review.websiteResults > 0) {
        val contracts = pluralStringResource(R.plurals.backup_contract_count, review.contractRequests, review.contractRequests)
        val results = pluralStringResource(R.plurals.backup_website_result_count, review.websiteResults, review.websiteResults)
        ReviewRow(stringResource(R.string.saved_signing_work), "$contracts · $results")
        if (review.websiteResults > 0) Text(stringResource(R.string.reconnect_websites_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (review.watchedAccounts > 0) ReviewRow(stringResource(R.string.read_only_accounts), review.watchedAccounts.toString())
    if (review.spaces > 0) ReviewRow(stringResource(R.string.shared_spaces), review.spaces.toString())
    if (review.pinnedAssets > 0) ReviewRow(stringResource(R.string.pinned_assets), review.pinnedAssets.toString())
    if (review.localCovers > 0) ReviewRow(stringResource(R.string.local_covers), review.localCovers.toString())
    val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(walletLocale())
        .format(review.savedAt.atZone(ZoneId.systemDefault()))
    ReviewRow(stringResource(R.string.saved), date)
    review.network?.let { ReviewRow(stringResource(R.string.network_profile), it) }
}

@Composable
internal fun backupChangesLabel(changes: List<BackupSection>): String =
    changes.map { stringResource(it.label) }.joinToString(" · ")
