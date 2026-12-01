package org.stem.wallet

import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.core.os.ConfigurationCompat
import androidx.core.os.LocaleListCompat

private enum class WalletLanguage(val tag: String, val label: Int) {
    SYSTEM("", R.string.language_system),
    ENGLISH("en", R.string.language_english),
    CHINESE("zh-Hans", R.string.language_chinese),
    TRADITIONAL_CHINESE("zh-Hant", R.string.language_chinese_traditional);

    companion object {
        fun selected(locales: LocaleListCompat): WalletLanguage {
            val locale = locales[0] ?: return SYSTEM
            if (locale.language != "zh") return ENGLISH
            return when (locale.script) {
                "Hans" -> CHINESE
                "Hant" -> TRADITIONAL_CHINESE
                else -> when (locale.country) {
                    "TW", "HK", "MO" -> TRADITIONAL_CHINESE
                    else -> CHINESE
                }
            }
        }
    }
}

@Composable
internal fun walletLocale() = ConfigurationCompat.getLocales(LocalConfiguration.current)[0] ?: java.util.Locale.ENGLISH

@Composable
internal fun WalletAccount.displayName(): String =
    if (defaultName) stringResource(R.string.account_number, (index + 1).toString()) else name

@Composable
internal fun WalletSlot.displayName(): String =
    defaultNumber?.let { stringResource(R.string.wallet_number, it.toString()) } ?: name

@Composable
internal fun localizedPayment(action: Action, token: TokenTransfer?, singleBatchRecipient: Boolean = false): String = when (action) {
    Action.CKB -> if (token == null) stringResource(R.string.ckb_payment)
        else stringResource(R.string.token_on_ckb, token.symbol)
    Action.STEM -> if (token == null) stringResource(R.string.stem_payment)
        else stringResource(R.string.token_on_stem, token.symbol)
    Action.CKB_BATCH -> stringResource(if (singleBatchRecipient) R.string.ckb_payment else R.string.ckb_batch_payment)
    Action.STEM_BATCH -> stringResource(if (singleBatchRecipient) R.string.stem_payment else R.string.stem_batch_payment)
    Action.CKB_CONSOLIDATE -> stringResource(R.string.funding_chain_consolidation, "CKB")
    Action.STEM_CONSOLIDATE -> stringResource(R.string.funding_chain_consolidation, "Stem")
    Action.STAKE_REGISTER -> stringResource(R.string.stake_register_validator)
    Action.STAKE_INCREASE -> stringResource(R.string.stake_increase_bond)
    Action.STAKE_EXIT -> stringResource(R.string.stake_request_exit)
    Action.STAKE_WITHDRAW -> stringResource(R.string.stake_withdraw_bond)
    Action.DELEGATE -> stringResource(R.string.stake_delegate)
    Action.DELEGATE_REDUCE -> stringResource(R.string.stake_reduce)
    Action.DELEGATE_WITHDRAW -> stringResource(R.string.stake_withdraw_unbonded)
    Action.DELEGATE_WITHDRAW_RETIRED -> stringResource(R.string.stake_withdraw_retired)
    Action.STEM_TOKEN_CREATE -> stringResource(R.string.capped_create)
    Action.STEM_TOKEN_MINT -> stringResource(R.string.capped_mint_title)
    Action.STEM_TOKEN_BURN -> stringResource(R.string.capped_burn_title)
    Action.STEM_TOKEN_SEND -> stringResource(R.string.capped_send_title)
    Action.STEM_TOKEN_OFFER -> stringResource(R.string.swap_post_offer)
    Action.STEM_TOKEN_SWAP -> stringResource(R.string.token_swap)
    Action.STEM_TOKEN_CANCEL_OFFER -> stringResource(R.string.swap_cancel_offer)
    Action.STEM_COLLECTIBLE_CREATE -> stringResource(R.string.collectible_create)
    Action.STEM_COLLECTIBLE_EDIT -> stringResource(R.string.collectible_edit)
    Action.STEM_COLLECTIBLE_SEND -> stringResource(R.string.collectible_send)
    Action.STEM_COLLECTIBLE_BURN -> stringResource(R.string.collectible_burn)
    Action.MARKET_SWAP -> stringResource(R.string.market_swap_title)
    Action.MARKET_PLACE -> stringResource(R.string.market_limit_order_title)
    Action.MARKET_CANCEL -> stringResource(R.string.market_order_cancel_title)
    Action.MARKET_FUND -> stringResource(R.string.market_fund_fees)
    Action.MARKET_SWEEP -> stringResource(R.string.market_return_fees)
    else -> action.summary(token)
}

@Composable
internal fun localizedPhase(phase: ReceiptPhase): String = stringResource(when (phase) {
    ReceiptPhase.READY -> R.string.receipt_submission_unknown
    ReceiptPhase.SUBMITTED -> R.string.receipt_submitted
    ReceiptPhase.ACCEPTED -> R.string.receipt_accepted
    ReceiptPhase.CKB_CONFIRMED -> R.string.receipt_ckb_confirmed
    ReceiptPhase.CERTIFIED -> R.string.receipt_certified
    ReceiptPhase.CHECKPOINTED -> R.string.receipt_checkpointed
    ReceiptPhase.SETTLED -> R.string.receipt_settled
    ReceiptPhase.EXPIRED -> R.string.receipt_expired
    ReceiptPhase.REJECTED -> R.string.receipt_rejected
})

private val legacyStemLabel = Regex("(?<![A-Za-z0-9_-])STEM(?![A-Za-z0-9_-])")
private val minimumPaymentOutput = Regex("(?:Recipient ([1-8]): )?Minimum output capacity is ([0-9]+(?:\\.[0-9]+)?) CKB")

@Composable
internal fun localizedWalletError(message: String): String = when (message) {
    "The collectible edit draft changed. Review its content again." -> stringResource(R.string.collectible_edit_draft_changed)
    "Wallet changed during password update" -> stringResource(R.string.error_password_wallet_changed)
    "Couldn't save the password change" -> stringResource(R.string.error_password_save_failed)
    "CKB token code differs from the profile", "CKB token program is empty" -> stringResource(R.string.ckb_token_program_changed)
    "This xUDT is unavailable on this network" -> stringResource(R.string.ckb_payment_token_unavailable)
    "Message belongs to a different network genesis" -> stringResource(R.string.message_wrong_network)
    "This request is addressed to a different wallet." -> stringResource(R.string.message_wrong_wallet)
    "Invalid message document" -> stringResource(R.string.message_invalid_document)
    "Message validity must be between 1 and 300 seconds" -> stringResource(R.string.message_invalid_validity)
    "This message request is not active yet" -> stringResource(R.string.message_request_not_active)
    "This message request has expired" -> stringResource(R.string.message_request_expired)
    "Invalid message signature" -> stringResource(R.string.message_invalid_signature)
    APP_STORE_UNAVAILABLE -> stringResource(R.string.app_inbox_unavailable)
    APP_INBOX_RESET_FAILED -> stringResource(R.string.app_inbox_reset_failed)
    "Invalid space invitation link" -> stringResource(R.string.space_link_invalid)
    "Choose a vault policy or community invitation" -> stringResource(R.string.space_invalid_invite)
    "This community belongs to a different network or deployment" -> stringResource(R.string.space_wrong_community)
    "The community State Cell is unavailable" -> stringResource(R.string.space_no_community)
    "Enter a valid Stem block height" -> stringResource(R.string.space_stem_vault_block_invalid)
    "Enter a complete transaction ID" -> stringResource(R.string.space_vault_tx_id_invalid)
    "Vault transaction belongs to a different network" -> stringResource(R.string.space_vault_tx_network_mismatch)
    "Connect a Stem archive to look up this vault transaction" -> stringResource(R.string.space_stem_vault_archive_required)
    "Stem archive is still catching up" -> stringResource(R.string.space_stem_vault_archive_catching_up)
    "More archived blocks remain. Review again to continue the search." -> stringResource(R.string.space_stem_vault_archive_continue)
    "The archive does not have the Stem vault transaction" -> stringResource(R.string.space_stem_vault_tx_missing)
    "The transaction is missing from this Stem block" -> stringResource(R.string.space_stem_vault_block_mismatch)
    "No supported vault rules were disclosed" -> stringResource(R.string.space_vault_rules_missing)
    "The archive did not prove a supported Stem vault input" -> stringResource(R.string.space_stem_vault_input_missing)
    "This profile has no STEM governance deployment" -> stringResource(R.string.space_no_governance)
    GOVERNANCE_COLLECTIBLES_RULE -> stringResource(R.string.app_voting_collectible_rule)
    GOVERNANCE_COLLECTIBLES_INELIGIBLE -> stringResource(R.string.app_voting_collectible_ineligible)
    APP_GOVERNANCE_STALE -> stringResource(R.string.app_governance_state_changed)
    "Reviewed voting collectibles differ from the request" -> stringResource(R.string.app_voting_collectible_mismatch)
    "A selected voting collectible is duplicated, ineligible, or no longer available" ->
        stringResource(R.string.governance_collectible_selection_unavailable)
    "The signing account or network changed. Review the transaction again." -> stringResource(R.string.review_signer_changed)
    "Collectible content changed. Reopen it before reviewing." -> stringResource(R.string.collectible_review_stale)
    "Change at least one collectible field" -> stringResource(R.string.collectible_review_unchanged)
    "Signed collectible content differs from review" -> stringResource(R.string.collectible_review_mismatch)
    WRONG_WALLET_PASSWORD -> stringResource(R.string.error_wallet_password)
    "You can save up to 16 wallets on this device" -> stringResource(R.string.error_wallet_library_full)
    WRONG_BACKUP_PASSWORD -> stringResource(R.string.error_backup_password)
    "Couldn't save the encrypted backup." -> stringResource(R.string.error_backup_destination)
    "Passwords must match" -> stringResource(R.string.error_password_mismatch)
    "Use a password of at least 12 characters" -> stringResource(R.string.error_password_length)
    "Choose a shorter password." -> stringResource(R.string.error_password_too_long)
    "Choose a different password" -> stringResource(R.string.error_password_unchanged)
    "This backup belongs to another wallet" -> stringResource(R.string.error_other_wallet_backup)
    "The backup file changed. Open it again to review." -> stringResource(R.string.error_backup_changed)
    "The passkey did not unlock this wallet data." -> stringResource(R.string.error_passkey_unlock)
    "This passkey provider does not support encrypted wallet recovery (PRF)." -> stringResource(R.string.error_passkey_prf)
    "Enter a valid HTTPS app address" -> stringResource(R.string.error_app_address)
    "Invalid device transfer code.", "Enter a valid device transfer code." -> stringResource(R.string.contract_transfer_invalid_code)
    "Mint exceeds the cumulative cap" -> stringResource(R.string.capped_mint_limit)
    "This code is for a different type of transfer." -> stringResource(R.string.contract_transfer_wrong_kind)
    "This transfer code has expired." -> stringResource(R.string.contract_transfer_expired)
    "This contract request has expired." -> stringResource(R.string.contract_expired)
    "This contract request expired or its network changed." -> stringResource(R.string.contract_transfer_request_changed)
    "Use the same relay as the receiving device." -> stringResource(R.string.contract_transfer_wrong_relay)
    "This invitation already carries a different request." -> stringResource(R.string.contract_transfer_reused_code)
    "Enter the relay’s HTTPS origin without a path." -> stringResource(R.string.contract_transfer_invalid_relay)
    "The encrypted transfer could not be verified." -> stringResource(R.string.contract_transfer_bad_frame)
    "The transfer receipt could not be verified." -> stringResource(R.string.contract_transfer_bad_receipt)
    "Clear an earlier contract delivery before starting another." -> stringResource(R.string.contract_transfer_outbox_full)
    "Copy an address or request first" -> stringResource(R.string.error_paste_address)
    "This address is already saved" -> stringResource(R.string.error_recipient_duplicate)
    "This recipient is unavailable", "Wallet or network changed while saving the address" -> stringResource(R.string.error_recipient_unavailable)
    "Invalid CKB recipient address" -> stringResource(R.string.recipient_address_error, RecipientChain.CKB.label)
    "Invalid STEM recipient address" -> stringResource(R.string.recipient_address_error, RecipientChain.STEM.label)
    "Address book is full" -> stringResource(R.string.error_recipient_book_full)
    "Use a recipient name of 1–32 visible characters" -> stringResource(R.string.error_recipient_name_length)
    "Enter an amount with up to 8 decimal places" -> stringResource(R.string.error_request_precision)
    "Enter an amount greater than zero" -> stringResource(R.string.error_request_positive)
    "Amount is out of range" -> stringResource(R.string.error_request_range)
    "This address cannot be used in a request" -> stringResource(R.string.error_request_address)
    "Invalid payment request link" -> stringResource(R.string.error_request_link)
    "This payment request uses an unavailable token Type" -> stringResource(R.string.error_request_token_type)
    "This request is for a different token" -> stringResource(R.string.error_request_token_mismatch)
    "This draft has too many assets for the request" -> stringResource(R.string.error_request_asset_limit)
    "This payment request is too long" -> stringResource(R.string.error_request_length)
    "This request uses CKB. Choose that network to pay." -> stringResource(R.string.error_request_other_chain, RecipientChain.CKB.label)
    "This request uses Stem. Choose that network to pay." -> stringResource(R.string.error_request_other_chain, RecipientChain.STEM.label)
    "This request belongs to a different CKB network" -> stringResource(R.string.error_request_other_network, RecipientChain.CKB.label)
    "This request belongs to a different Stem network" -> stringResource(R.string.error_request_other_network, RecipientChain.STEM.label)
    "Connect the request's network before continuing" -> stringResource(R.string.error_request_network_needed)
    "Couldn't check this payment request" -> stringResource(R.string.payment_request_lookup_unavailable)
    "The payment request contains an invalid recipient format" -> stringResource(R.string.error_request_invalid_recipient)
    "Enter a public recipient address for this token transfer" -> stringResource(R.string.error_request_token_address)
    "Couldn't create this payment request" -> stringResource(R.string.error_create_request)
    "Choose a supported image format." -> stringResource(R.string.local_cover_format_error)
    "Choose an image smaller than 8 MB." -> stringResource(R.string.local_cover_file_size_error)
    "Image dimensions are too large." -> stringResource(R.string.local_cover_dimensions_error)
    "This image could not be opened.", "Couldn’t prepare the cover." -> stringResource(R.string.artwork_open_error)
    "This image is too detailed for a cover. Choose a smaller image." -> stringResource(R.string.local_cover_detail_error)
    "Remove a local cover to make room for this image.", "Asset showcase is too large." ->
        stringResource(R.string.local_cover_storage_error)
    "The collectible or account changed." -> stringResource(R.string.local_cover_scope_error)
    else -> minimumPaymentOutput.matchEntire(message)?.let { minimum ->
        val amount = localizedDecimal(minimum.groupValues[2], walletLocale())
        val detail = stringResource(R.string.payment_output_minimum, amount)
        val recipient = minimum.groupValues[1].toIntOrNull()
        if (recipient == null) detail else stringResource(R.string.payment_named_issue, stringResource(R.string.numbered_recipient, recipient), detail)
    } ?: message.replace("Nervos L1", "CKB").replace("Nervos CKB", "CKB")
        .replace("STEM Wallet", "StemKey").replace("Stem Wallet", "StemKey").replace(legacyStemLabel, "Stem")
}

@Composable
internal fun localizedBalanceStatus(status: String): String = when {
    status == NODE_CATCHING_UP -> stringResource(R.string.activity_node_catching_up)
    status.startsWith("Unable to resolve host ") || status.startsWith("failed to lookup address information:") ->
        stringResource(R.string.network_address_unavailable)
    else -> status
}

@Composable
internal fun LanguageEntry(enabled: Boolean, compact: Boolean = false) {
    var choosing by remember { mutableStateOf(false) }
    val locale = walletLocale()
    val current = remember(locale, choosing) { WalletLanguage.selected(AppCompatDelegate.getApplicationLocales()) }
    val focus = LocalFocusManager.current
    val action = { focus.clearFocus(); choosing = true }
    val title = stringResource(R.string.language)
    if (compact) {
        WalletTextButton(action, Modifier.testTag("wallet-language"), enabled) { Text(title) }
    } else {
        PreferenceRow(title, stringResource(current.label), enabled, "wallet-language", R.drawable.stemkey_ic_translate, action = action)
    }
    if (choosing) PreferenceChoiceSheet(
        title, WalletLanguage.entries, current, WalletLanguage::label,
        tag = { "wallet-language-${it.name.lowercase()}" },
        onDismiss = { choosing = false },
    ) { language ->
        choosing = false
        if (current != language) AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(language.tag))
    }
}
