package org.stem.wallet

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import org.json.JSONObject

@Composable
internal fun SigningRecoveryPage(model: WalletModel, work: AppSigningRecovery, modifier: Modifier,
    backLabel: String, back: () -> Unit, sendWithCode: (() -> Unit)? = null) {
    val isMessage = work is AppSigningRecovery.Website && work.request.kind == AppRequestKind.MESSAGE
    val account = model.accounts.entries.firstOrNull { it.index == work.account }?.displayName()
    val transaction = JSONObject(work.result).optString("txId")
    val canRetry = model.canRetrySigningSave(work)
    Page(modifier.testTag("wallet-signing-recovery")) {
        PageHeading(stringResource(R.string.signing_recovery_title), work.title, backLabel, !model.busy, back)
        Text(stringResource(R.string.signing_recovery_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
        JsonDocumentActions(
            stringResource(if (isMessage) R.string.signing_recovery_save_proof else R.string.contract_save_signed),
            stringResource(R.string.contract_copy_signed),
            "stem-signed-${work.id.take(8)}.json", work.result, primary = true, enabled = !model.busy,
        )
        if (sendWithCode != null && model.transfers != null) {
            Secondary(stringResource(R.string.contract_transfer_send_signatures), !model.busy, R.drawable.stemkey_ic_qr_code, sendWithCode)
        }
        if (canRetry) Secondary(stringResource(R.string.signing_recovery_retry), !model.busy, R.drawable.stemkey_ic_arrows_clockwise) {
            model.retrySigningSave(work)
        }
        Alert(model.error)
        if (work is AppSigningRecovery.Website) ReviewRow(stringResource(R.string.website), work.grant.origin)
        if (transaction.isNotEmpty()) ReviewRow(stringResource(R.string.transaction_id), transaction, identifier = true)
        if (account != null) ReviewRow(stringResource(R.string.contract_signing_account), account)
        if (work is AppSigningRecovery.External || work is AppSigningRecovery.Website && work.request.kind == AppRequestKind.CONTRACT) {
            ContractDataDisclosure(work.result, signed = true)
        }
    }
}
