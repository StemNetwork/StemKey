package org.stem.wallet

import androidx.compose.foundation.text.input.clearText
import androidx.compose.ui.res.stringResource
import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private data class DriveConnection(val drive: GoogleDriveBackups?, val pending: Boolean, val error: String?, val connect: () -> Unit)

@Composable
private fun rememberDriveConnection(): DriveConnection {
    val context = LocalContext.current
    val auth = remember(context) { Identity.getAuthorizationClient(context) }
    var drive by remember { mutableStateOf<GoogleDriveBackups?>(null) }
    var pending by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    fun accept(result: AuthorizationResult) {
        pending = false
        try {
            val token = result.accessToken ?: error("Google Drive did not grant access.")
            require(result.grantedScopes.contains(GoogleDriveBackups.SCOPE)) { "Allow access to StemKey backups in Google Drive." }
            drive = GoogleDriveBackups(token)
        } catch (failure: Exception) {
            message = failure.message ?: "Google Drive authorization failed."
        }
    }
    val resolution = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            try { accept(auth.getAuthorizationResultFromIntent(result.data)) }
            catch (_: Exception) {
                pending = false
                message = "Google Drive authorization failed."
            }
        } else pending = false
    }
    return DriveConnection(drive, pending, message) {
        if (!pending) {
            drive = null
            message = null
            pending = true
            val request = AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(GoogleDriveBackups.SCOPE))).build()
            auth.authorize(request).addOnSuccessListener { result ->
                val intent = result.pendingIntent
                try {
                    if (intent != null) resolution.launch(IntentSenderRequest.Builder(intent.intentSender).build())
                    else accept(result)
                } catch (_: Exception) {
                    pending = false
                    message = "Couldn't open Google Drive authorization."
                }
            }.addOnFailureListener {
                pending = false
                message = "Google Drive authorization is unavailable on this device."
            }.addOnCanceledListener { pending = false }
        }
    }
}

@Composable
internal fun ExportGoogleBackup(model: WalletModel, modifier: Modifier, back: () -> Unit) {
    val connection = rememberDriveConnection()
    val drive = connection.drive
    val host = LocalContext.current as? Activity
    val focus = LocalFocusManager.current
    val password = rememberPasswordInput()
    var usePasskey by remember { mutableStateOf(false) }
    LaunchedEffect(model.googleUploadReady, model.backupSaved) {
        if (model.googleUploadReady || model.backupSaved) password.clearText()
    }
    val canSave = !model.busy && (password.text.isNotEmpty() || model.googleUploadReady || (usePasskey && host != null))
    val save: () -> Unit = save@{
        if (!canSave || drive == null) return@save
        focus.clearFocus()
        if (usePasskey && host != null && !model.googleUploadReady) model.saveGooglePasskeyBackup(host, drive)
        else model.saveGoogleBackup(drive, password.text.toString())
    }
    val wrongPassword = model.error?.takeIf { it == WRONG_WALLET_PASSWORD && drive != null && !usePasskey }
    Page(modifier, footer = {
        when {
            model.backupSaved -> Primary(stringResource(R.string.done), action = back)
            drive == null -> Primary(if (connection.pending) stringResource(R.string.connecting_progress) else stringResource(R.string.connect_drive),
                !connection.pending && !model.busy, connection.connect)
            else -> Primary(if (model.busy) stringResource(R.string.saving) else if (model.googleUploadReady) stringResource(R.string.retry_upload)
                else if (usePasskey) stringResource(R.string.save_with_passkey) else stringResource(R.string.save_encrypted_backup),
                canSave, save)
        }
    }) {
        PageHeading(if (model.backupSaved) stringResource(R.string.backup_saved_to_drive) else stringResource(R.string.save_to_drive),
            backLabel = stringResource(R.string.back_backups), enabled = !model.busy && !connection.pending, back = back)
        if (!model.backupSaved) {
            if (drive == null) Text(stringResource(R.string.choose_drive_account),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            else {
                if (!model.googleUploadReady) {
                    if (model.passkeyEnabled && host != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        WalletFilterChip(!usePasskey, { usePasskey = false; model.dismissError() }, { Text(stringResource(R.string.password)) }, enabled = !model.busy)
                        WalletFilterChip(usePasskey, { password.clearText(); usePasskey = true; model.dismissError() },
                            { Text(stringResource(R.string.passkey_option)) }, enabled = !model.busy)
                    }
                    if (usePasskey) Text(stringResource(R.string.drive_passkey_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else PasswordField(stringResource(R.string.wallet_password), password, enabled = !model.busy,
                        error = wrongPassword, onDone = save, onEdit = model::dismissError)
                }
                WalletTextButton(enabled = !model.busy, onClick = { model.dismissError(); connection.connect() }) { Text(stringResource(R.string.reconnect_drive)) }
                BackupAppHistoryNotice(model)
            }
            Alert(connection.error ?: model.error.takeUnless { it == wrongPassword })
        }
    }
}

@Composable
internal fun OpenGoogleBackup(model: WalletModel, modifier: Modifier, checkWallet: Boolean, nameWallet: Boolean = false,
    addToLibrary: Boolean = false, back: () -> Unit) {
    val connection = rememberDriveConnection()
    val drive = connection.drive
    val selection = model.googleBackupSelection
    val review = model.backupReview
    val withPasskey = model.googleBackupUsesPasskey
    val openingDownload = selection != null && review == null
    val canGoBack = !model.busy && !connection.pending
    val goBack = {
        if (openingDownload) {
            model.dismissError()
            model.clearGoogleDownload()
        } else back()
    }
    BackHandler(enabled = openingDownload && canGoBack, onBack = goBack)
    val host = LocalContext.current as? Activity
    val focus = LocalFocusManager.current
    val backupPassword = rememberPasswordInput(selection)
    val password = rememberPasswordInput(selection)
    val confirmation = rememberPasswordInput(selection)
    var walletName by remember(selection) { mutableStateOf("") }
    LaunchedEffect(drive) { if (drive != null && model.googleBackups == null) model.listGoogleBackups(drive) }
    LaunchedEffect(review, backupPassword.text.isEmpty(), withPasskey) {
        if (!checkWallet && !withPasskey && review != null && backupPassword.text.isEmpty()) model.clearBackupReview()
    }
    val canRestore = !model.busy && passwordsReady(password, confirmation) && (!withPasskey || host != null)
    val canOpen = !model.busy && backupPassword.text.isNotEmpty()
    val restore: () -> Unit = restore@{
        if (!canRestore) return@restore
        focus.clearFocus()
        val name = walletName.takeIf { it.isNotBlank() }
        val newPassword = password.text.toString()
        val confirmed = confirmation.text.toString()
        if (withPasskey && host != null) model.restoreGooglePasskeyBackup(host, newPassword, confirmed, name, addToLibrary)
        else model.restoreGoogleBackup(backupPassword.text.toString(), newPassword, confirmed, name, addToLibrary)
    }
    val open: () -> Unit = {
        if (canOpen) {
            focus.clearFocus()
            model.inspectGoogleBackup(backupPassword.text.toString(), checkWallet)
        }
    }
    val wrongPassword = model.error?.takeIf { it == WRONG_BACKUP_PASSWORD && review == null && selection != null && !withPasskey }
    Page(modifier, footer = {
        when {
            review != null && checkWallet -> Primary(stringResource(R.string.done), action = back)
            review != null && selection != null -> Primary(if (model.busy) stringResource(R.string.restoring) else stringResource(R.string.restore_this_wallet),
                canRestore, restore)
            selection != null && withPasskey -> Primary(if (model.busy) stringResource(R.string.opening) else stringResource(R.string.open_with_passkey),
                !model.busy && host != null && model.passkeys.configured) {
                if (host != null) model.inspectGooglePasskeyBackup(host, checkWallet)
            }
            selection != null -> Primary(if (model.busy) stringResource(R.string.opening) else stringResource(R.string.review_encrypted_backup),
                canOpen, open)
            drive == null -> Primary(if (connection.pending) stringResource(R.string.connecting_progress) else stringResource(R.string.connect_drive),
                !connection.pending && !model.busy, connection.connect)
            model.googleBackups == null && !model.busy -> Primary(stringResource(R.string.load_backups)) { model.listGoogleBackups(drive) }
        }
    }) {
        val title = when {
            review != null && checkWallet -> stringResource(R.string.drive_backup_verified)
            review != null -> stringResource(R.string.review_drive_backup)
            selection != null -> stringResource(R.string.open_encrypted_backup)
            else -> stringResource(R.string.drive_backups)
        }
        val previous = stringResource(when {
            openingDownload -> R.string.back_drive
            checkWallet -> R.string.back_backups
            else -> R.string.back_restore_wallet
        })
        PageHeading(title, backLabel = previous, enabled = canGoBack, back = goBack)
        when {
            review != null -> {
                BackupFacts(review)
                if (review.changedSections.isNotEmpty()) ReviewRow(stringResource(R.string.changed_since_backup), backupChangesLabel(review.changedSections))
                if (!checkWallet) {
                    if (nameWallet) Field(stringResource(R.string.wallet_name), walletName, { walletName = it.take(64) })
                    NewWalletPasswordFields(password, confirmation, stringResource(R.string.new_wallet_password_min),
                        stringResource(R.string.confirm_new_wallet_password), !model.busy, restore, onEdit = model::dismissError)
                }
            }
            selection != null -> {
                ReviewRow(stringResource(R.string.backup_saved), driveDate(selection))
                if (withPasskey) Text(if (model.passkeys.configured) stringResource(R.string.use_matching_passkey)
                    else stringResource(R.string.backup_domain_required), color = MaterialTheme.colorScheme.onSurfaceVariant)
                else PasswordField(stringResource(R.string.backup_password), backupPassword, enabled = !model.busy,
                    error = wrongPassword, onDone = open, onEdit = model::dismissError)
            }
            drive != null -> {
                val files = model.googleBackups
                if (files?.isEmpty() == true) Text(stringResource(R.string.no_drive_backups),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                files.orEmpty().forEach { entry ->
                    Secondary(driveDate(entry), !model.busy) { model.getGoogleBackup(drive, entry) }
                }
                if (model.googleNextPage != null) Secondary(stringResource(R.string.load_more_backups), !model.busy) { model.listGoogleBackups(drive, more = true) }
                WalletTextButton(enabled = !model.busy, onClick = { model.resetBackup(); model.dismissError(); connection.connect() }) {
                    Text(stringResource(R.string.reconnect_drive))
                }
            }
        }
        Alert(connection.error ?: model.error.takeUnless { it == wrongPassword })
    }
}

@Composable
private fun driveDate(entry: DriveBackupEntry): String = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
    .withLocale(walletLocale()).withZone(ZoneId.systemDefault()).format(entry.created)
