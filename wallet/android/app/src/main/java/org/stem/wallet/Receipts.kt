package org.stem.wallet

import org.json.JSONArray
import org.json.JSONObject

internal enum class Action(val caption: String, val ckbSource: Boolean) {
    CKB("CKB payment", true),
    STEM("Stem payment", false),
    CKB_BATCH("Batch payment on CKB", true),
    CKB_SPACE_PAYMENT("Shared space payment", true),
    STEM_SPACE_PAYMENT("Shared space payment on Stem", false),
    STEM_GOVERNANCE("Stem community governance", false),
    STEM_BATCH("Batch payment on Stem", false),
    CKB_CONSOLIDATE("Combine Cells on CKB", true),
    STEM_CONSOLIDATE("Combine Cells on Stem", false),
    DEPOSIT("CKB → Stem", true),
    WITHDRAW("Stem → CKB", false),
    VAULT_PAYOUT("CKB Vault payout", true),
    INTERCELL("Intercell message", false),
    INTERCELL_CKB("CKB Intercell message", true),
    INTERCELL_RECEIVE("Receive Intercell on Stem", false),
    INTERCELL_CKB_RECEIVE("Receive Intercell on CKB", true),
    SPORE_DEPOSIT("Deposit Spore", true),
    SPORE_RETURN("Return Spore to CKB", false),
    SPORE_IMPORT("Import Spore on Stem", false),
    SPORE_SEND("Send Spore on Stem", false),
    STAKE_REGISTER("Register validator", true),
    STAKE_INCREASE("Increase validator bond", true),
    STAKE_EXIT("Request validator exit", true),
    STAKE_WITHDRAW("Withdraw validator bond", true),
    DELEGATE("Delegate CKB", true),
    DELEGATE_REDUCE("Reduce delegation", true),
    DELEGATE_WITHDRAW("Withdraw unbonded delegation", true),
    DELEGATE_WITHDRAW_RETIRED("Withdraw from retired validator", true),
    STAKE_ACCRUE("Accrue stake rewards", false),
    STAKE_REDEEM("Redeem stake rewards", false),
    MARKET_SWAP("AMM swap", false),
    MARKET_PLACE("CLOB limit order", false),
    MARKET_CANCEL("Cancel CLOB order", false),
    MARKET_FUND("Fund trading fees", false),
    MARKET_SWEEP("Return trading fees", false),
    STEM_TOKEN_CREATE("Create token on Stem", false),
    STEM_TOKEN_MINT("Mint token on Stem", false),
    STEM_TOKEN_BURN("Burn token on Stem", false),
    STEM_TOKEN_SEND("Send token on Stem", false),
    STEM_TOKEN_OFFER("Post token offer", false),
    STEM_TOKEN_SWAP("Exchange tokens on Stem", false),
    STEM_TOKEN_CANCEL_OFFER("Cancel token offer", false),
    STEM_COLLECTIBLE_CREATE("Create collectible", false),
    STEM_COLLECTIBLE_EDIT("Edit artwork content", false),
    STEM_COLLECTIBLE_SEND("Send collectible", false),
    STEM_COLLECTIBLE_BURN("Burn collectible", false);
    val nativeCollectible get() = this in setOf(STEM_COLLECTIBLE_CREATE, STEM_COLLECTIBLE_EDIT, STEM_COLLECTIBLE_SEND, STEM_COLLECTIBLE_BURN)
    val cappedToken get() = this in setOf(STEM_TOKEN_CREATE, STEM_TOKEN_MINT, STEM_TOKEN_BURN, STEM_TOKEN_SEND)
    val changesCappedSupply get() = this == STEM_TOKEN_MINT || this == STEM_TOKEN_BURN
    val tokenSwap get() = this == STEM_TOKEN_OFFER || this == STEM_TOKEN_SWAP || this == STEM_TOKEN_CANCEL_OFFER
    val spore get() = this in setOf(SPORE_DEPOSIT, SPORE_RETURN, SPORE_SEND, SPORE_IMPORT)
    val consolidation get() = this == CKB_CONSOLIDATE || this == STEM_CONSOLIDATE
    val batchPayment get() = this == CKB_BATCH || this == STEM_BATCH
    val directRecipientPayment get() = this in setOf(CKB, STEM, STEM_TOKEN_SEND, STEM_COLLECTIBLE_SEND, SPORE_SEND)
    val bridge get() = this in setOf(DEPOSIT, WITHDRAW, SPORE_DEPOSIT, SPORE_RETURN)
    val hasSettlement get() = bridge || this == SPORE_IMPORT || this == STAKE_REDEEM || this == VAULT_PAYOUT || intercell
    val intercell get() = this in setOf(INTERCELL, INTERCELL_CKB, INTERCELL_RECEIVE, INTERCELL_CKB_RECEIVE)
    val creditsStem get() = this == DEPOSIT || this == SPORE_DEPOSIT || this == SPORE_IMPORT
    val paysVault get() = this == WITHDRAW || this == STAKE_REDEEM
    val staking get() = this in setOf(STAKE_REGISTER, STAKE_INCREASE, STAKE_EXIT, STAKE_WITHDRAW,
        DELEGATE, DELEGATE_REDUCE, DELEGATE_WITHDRAW, DELEGATE_WITHDRAW_RETIRED)
    val usesDelegation get() = this in setOf(DELEGATE_REDUCE, DELEGATE_WITHDRAW, DELEGATE_WITHDRAW_RETIRED)
    val needsMaturity get() = this in setOf(STAKE_WITHDRAW, DELEGATE_WITHDRAW, DELEGATE_WITHDRAW_RETIRED)
    val returnsStakeCkb get() = needsMaturity
    val rewards get() = this == STAKE_ACCRUE || this == STAKE_REDEEM
    val marketTrade get() = this in setOf(MARKET_SWAP, MARKET_PLACE, MARKET_CANCEL)
    val marketFunding get() = this == MARKET_FUND || this == MARKET_SWEEP
}

internal fun Action.summary(token: TokenTransfer?): String = when {
    token != null && this == Action.CKB -> "${token.symbol} on CKB"
    token != null && this == Action.STEM -> "${token.symbol} on Stem"
    else -> caption
}

internal data class TokenTransfer(val id: String, val symbol: String, val decimals: Int, val amount: String, val change: String) {
    fun encode() = JSONObject().put("id", id).put("symbol", symbol).put("decimals", decimals)
        .put("amount", amount).put("change", change)

    companion object {
        fun read(value: JSONObject) = with(value) {
            TokenTransfer(getString("id"), getString("symbol"), getInt("decimals"), getString("amount"), getString("change"))
        }
    }
}

internal enum class ReceiptChain { CKB, STEM }

internal enum class ReceiptRecheckStatus { CHECKING, CHECKED, PARTIAL, UNAVAILABLE }

internal data class ReceiptRecheck(val id: String, val status: ReceiptRecheckStatus)

internal data class RepeatPaymentTemplate(val recipients: List<PaymentDraftRecipient>, val includesUniqueAsset: Boolean)

internal enum class ReceiptCheck {
    CKB_SOURCE, STEM_EXECUTION, BRIDGE_MINT, MESSAGE_DELIVERY, STAKE_REGISTRY,
    CHECKPOINT, VAULT_RELEASE, VAULT_CKB_RELEASE, SPORE_RELEASE, STAKE_RELEASE, INTERCELL_CKB_DELIVERY
}

internal enum class ReceiptPhase(val label: String) {
    READY("Submission unconfirmed"), SUBMITTED("Submitted"), ACCEPTED("Accepted"), CKB_CONFIRMED("CKB confirmed"),
    CERTIFIED("Certified"), CHECKPOINTED("Checkpointed"), SETTLED("Settled"),
    EXPIRED("Expired"), REJECTED("Rejected")
}

internal const val RECEIPT_SUBMISSION_HISTORY_LIMIT = 16

internal data class ReceiptSubmissionAttempt(val number: Long, val startedAtMs: Long, val acknowledged: Boolean = false) {
    fun encode() = JSONObject().put("number", number).put("started_at_ms", startedAtMs).put("acknowledged", acknowledged)

    companion object {
        fun read(value: JSONObject) = ReceiptSubmissionAttempt(
            value.getLong("number"), value.getLong("started_at_ms"), value.optBoolean("acknowledged"))
    }
}

internal data class Receipt(
    val id: String,
    val action: Action,
    val recipient: String,
    val amount: String,
    val fee: String,
    val network: String,
    val transaction: String,
    val inputs: String,
    val nextHeight: Long,
    val submitted: Boolean = false,
    val accepted: Boolean = false,
    val ckbConfirmed: Boolean = false,
    val certified: Long? = null,
    val nonce: Long? = null,
    val checkpoint: Long? = null,
    val settled: Boolean = false,
    val rejected: String? = null,
    val messageId: String? = null,
    val token: TokenTransfer? = null,
    val spore: String? = null,
    val escrowInput: String? = null,
    val releaseHash: String? = null,
    val messageHash: String? = null,
    val stake: String? = null,
    val tracksCheckpoint: Boolean = false,
    val market: String? = null,
    val marketExpires: Long? = null,
    val marketOutcome: String? = null,
    val withdrawalTicket: String? = null,
    val mailboxType: String? = null,
    val mailboxSearchFrom: Long? = null,
    val sourceReceipt: String? = null,
    val vaultOutputHint: String? = null,
    val accountIndex: Int = 0,
    val batch: String? = null,
    val spaceProposal: String? = null,
    val consolidation: String? = null,
    val supply: String? = null,
    val collectible: String? = null,
    val spaceMotion: String? = null,
    val spaceAsset: String? = null,
    val governance: String? = null,
    val recordedAtMs: Long? = null,
    val paymentDraftId: String? = null,
    val paymentAccounting: PaymentAccounting? = null,
    val submissionAttempts: List<ReceiptSubmissionAttempt> = emptyList(),
    val collectibleEditDraftId: String? = null,
    val swap: String? = null,
) {
    val hasPaymentDetails get() = batch != null || paymentAccounting != null
    val pending get() = nextCheck(ReceiptChain.CKB) != null || nextCheck(ReceiptChain.STEM) != null ||
        (action == Action.INTERCELL && !settled && rejected == null)
    val canRecheck get() = ReceiptChain.entries.any { nextCheck(it) != null }
    val needsVaultPayoutReference get() = action.paysVault && rejected == null && checkpoint != null &&
        withdrawalTicket != null && releaseHash == null

    private fun singleBatchPayment(): JSONObject? = batch?.let { details ->
        runCatching {
            JSONObject(details).getJSONArray("recipients").takeIf { it.length() == 1 }?.getJSONObject(0)
        }.getOrNull()
    }

    fun singleBatchRecipient(): String? = singleBatchPayment()?.optString("recipient")?.takeIf(String::isNotBlank)

    fun paysAsset(kind: PaymentAssetKind, id: String): Boolean {
        if (token?.id == id && (if (action.cappedToken) kind == PaymentAssetKind.CAPPED else kind == PaymentAssetKind.TOKEN)) return true
        return batch?.let { details ->
            runCatching {
                JSONObject(details).getJSONArray("recipients").objects().any { recipient ->
                    recipient.getJSONArray("outputs").objects().any { it.paymentAssetKey() == (kind to id) }
                }
            }.getOrDefault(false)
        } ?: false
    }

    fun repeatPaymentTemplate(): RepeatPaymentTemplate? {
        val confirmed = if (action.ckbSource) ckbConfirmed else certified != null
        if (!confirmed || rejected != null || spaceProposal != null) return null
        return when {
            action.directRecipientPayment -> {
                if (recipient.isBlank()) return null
                val unique = action == Action.SPORE_SEND || action == Action.STEM_COLLECTIBLE_SEND
                val asset = token?.takeUnless { unique }?.let {
                    PaymentDraftAsset(if (action == Action.STEM_TOKEN_SEND) PaymentAssetKind.CAPPED else PaymentAssetKind.TOKEN, it.id)
                }
                RepeatPaymentTemplate(listOf(PaymentDraftRecipient(recipient, assets = listOfNotNull(asset))), unique)
            }
            action.batchPayment -> readRepeatBatch()
            else -> null
        }
    }

    private fun readRepeatBatch(): RepeatPaymentTemplate? = runCatching {
        val rows = JSONObject(checkNotNull(batch)).getJSONArray("recipients")
        require(rows.length() in 1..MAX_PAYMENT_RECIPIENTS)
        var includesUniqueAsset = false
        var assetCount = 0
        val recipients = rows.objects().map { row ->
            val address = row.getString("recipient").also { require(it.isNotBlank()) }
            val outputs = if (row.has("outputs")) row.getJSONArray("outputs").objects() else emptyList()
            val assets = outputs.filter { it.getString("kind") != "capacity" }.mapNotNull { output ->
                val (kind, id) = checkNotNull(output.paymentAssetKey())
                require(id.isNotBlank())
                assetCount++
                if (kind.quantity) PaymentDraftAsset(kind, id) else {
                    includesUniqueAsset = true
                    null
                }
            }.distinct()
            val separate = assets.isNotEmpty() && outputs.any { it.getString("kind") == "capacity" }
            PaymentDraftRecipient(address, assets = assets, separateCapacity = separate)
        }
        require(assetCount <= MAX_PAYMENT_ASSETS)
        RepeatPaymentTemplate(recipients, includesUniqueAsset)
    }.getOrNull()

    fun nextCheck(chain: ReceiptChain): ReceiptCheck? {
        if (rejected != null) return null
        return when (chain) {
            ReceiptChain.CKB -> when {
                action.ckbSource && !ckbConfirmed -> ReceiptCheck.CKB_SOURCE
                action.returnsStakeCkb && !settled -> ReceiptCheck.STAKE_RELEASE
                action.staking && certified == null && stake != null -> ReceiptCheck.STAKE_REGISTRY
                (action.hasSettlement || tracksCheckpoint) && certified != null && checkpoint == null -> ReceiptCheck.CHECKPOINT
                needsVaultPayoutReference && !settled -> ReceiptCheck.VAULT_CKB_RELEASE
                action == Action.SPORE_RETURN && checkpoint != null && !settled -> ReceiptCheck.SPORE_RELEASE
                action == Action.INTERCELL && checkpoint != null && mailboxType != null && !settled -> ReceiptCheck.INTERCELL_CKB_DELIVERY
                else -> null
            }
            ReceiptChain.STEM -> when {
                !action.ckbSource && certified == null -> ReceiptCheck.STEM_EXECUTION
                action == Action.DEPOSIT && ckbConfirmed && certified == null -> ReceiptCheck.BRIDGE_MINT
                action in setOf(Action.SPORE_DEPOSIT, Action.INTERCELL_CKB) && ckbConfirmed && certified == null && messageId != null ->
                    ReceiptCheck.MESSAGE_DELIVERY
                action.paysVault && nonce != null && checkpoint != null && !settled ->
                    ReceiptCheck.VAULT_RELEASE
                else -> null
            }
        }
    }

    val reservesInputs get() = rejected == null && if (action.ckbSource) !ckbConfirmed else certified == null
    val canRetry get() = reservesInputs && transaction.isNotEmpty()

    fun withoutRetryData(): Receipt = if (transaction.isEmpty() && inputs == "[]") this else copy(transaction = "", inputs = "[]")

    fun expireIfFeeLive(verifiedHeight: Long, feeLive: Boolean): Receipt {
        val expiry = marketExpires ?: return this
        if (certified != null || !feeLive || verifiedHeight < expiry) return this
        return copy(rejected = "Command expired without a certified execution.", nextHeight = maxOf(nextHeight, expiry))
    }

    val phase get() = when {
        rejected != null && marketExpires != null -> ReceiptPhase.EXPIRED
        rejected != null -> ReceiptPhase.REJECTED
        settled -> ReceiptPhase.SETTLED
        action in setOf(Action.INTERCELL_CKB_RECEIVE, Action.VAULT_PAYOUT) && accepted -> ReceiptPhase.ACCEPTED
        action in setOf(Action.INTERCELL_CKB_RECEIVE, Action.VAULT_PAYOUT) && submitted -> ReceiptPhase.SUBMITTED
        checkpoint != null -> ReceiptPhase.CHECKPOINTED
        certified != null -> ReceiptPhase.CERTIFIED
        ckbConfirmed -> ReceiptPhase.CKB_CONFIRMED
        accepted -> ReceiptPhase.ACCEPTED
        submitted -> ReceiptPhase.SUBMITTED
        else -> ReceiptPhase.READY
    }

    fun merge(observed: Receipt): Receipt {
        require(id == observed.id && network == observed.network && action == observed.action)
        val confirmation = ckbConfirmed || observed.ckbConfirmed
        val certificate = certified ?: observed.certified
        val release = releaseHash ?: observed.releaseHash
        return copy(
            nextHeight = maxOf(nextHeight, observed.nextHeight),
            submitted = submitted || observed.submitted,
            accepted = accepted || observed.accepted,
            ckbConfirmed = confirmation,
            certified = certificate,
            nonce = nonce ?: observed.nonce,
            checkpoint = checkpoint ?: observed.checkpoint,
            settled = settled || observed.settled,
            rejected = if (confirmation || (!action.ckbSource && certificate != null)) null else rejected ?: observed.rejected,
            releaseHash = release,
            marketOutcome = marketOutcome ?: observed.marketOutcome,
            withdrawalTicket = withdrawalTicket ?: observed.withdrawalTicket,
            vaultOutputHint = if (release == null) vaultOutputHint ?: observed.vaultOutputHint else null,
            recordedAtMs = recordedAtMs ?: observed.recordedAtMs,
            paymentDraftId = observed.paymentDraftId ?: paymentDraftId,
            collectibleEditDraftId = collectibleEditDraftId ?: observed.collectibleEditDraftId,
            paymentAccounting = paymentAccounting?.takeIf { it.funding != null } ?: observed.paymentAccounting ?: paymentAccounting,
            submissionAttempts = if (observed.submissionAttempts.isEmpty() || observed.submissionAttempts == submissionAttempts)
                submissionAttempts else {
                    val attempts = submissionAttempts.associateBy { it.number }.toMutableMap()
                    for (attempt in observed.submissionAttempts) {
                        val prior = attempts[attempt.number]
                        attempts[attempt.number] = prior?.copy(acknowledged = prior.acknowledged || attempt.acknowledged) ?: attempt
                    }
                    attempts.values.sortedBy { it.number }.takeLast(RECEIPT_SUBMISSION_HISTORY_LIMIT)
                },
        )
    }

    fun confirmVaultPayout(payout: Receipt): Receipt {
        if (!action.paysVault || payout.action != Action.VAULT_PAYOUT || !payout.ckbConfirmed || !payout.settled ||
            id != payout.sourceReceipt || network != payout.network || withdrawalTicket == null || withdrawalTicket != payout.withdrawalTicket) {
            return this
        }
        return merge(copy(settled = true, releaseHash = payout.id))
    }

    fun encode() = JSONObject().put("id", id).put("action", action.name).put("recipient", recipient)
        .put("amount", amount).put("fee", fee).put("network", network).put("transaction", transaction)
        .put("inputs", inputs).put("next_height", nextHeight).put("submitted", submitted).put("accepted", accepted)
        .put("ckb_confirmed", ckbConfirmed).put("certified", certified).put("nonce", nonce)
        .put("checkpoint", checkpoint).put("settled", settled).put("rejected", rejected).put("message_id", messageId).put("token", token?.encode()).put("spore", spore)
        .put("escrow_input", escrowInput).put("release_hash", releaseHash).put("message_hash", messageHash).put("stake", stake)
        .put("tracks_checkpoint", tracksCheckpoint).put("market", market).put("market_expires", marketExpires)
        .put("market_outcome", marketOutcome)
        .put("withdrawal_ticket", withdrawalTicket).put("mailbox_type", mailboxType).put("mailbox_search_from", mailboxSearchFrom)
        .put("source_receipt", sourceReceipt).put("vault_output_hint", vaultOutputHint).put("account_index", accountIndex)
        .put("batch", batch?.let(::JSONObject)).put("space_proposal", spaceProposal)
        .put("consolidation", consolidation?.let(::JSONObject)).put("supply", supply?.let(::JSONObject))
        .put("collectible", collectible?.let(::JSONObject)).put("space_motion", spaceMotion?.let(::JSONObject))
        .put("space_asset", spaceAsset?.let(::JSONObject))
        .put("governance", governance?.let(::JSONObject))
        .put("recorded_at_ms", recordedAtMs).put("payment_draft_id", paymentDraftId)
        .put("collectible_edit_draft_id", collectibleEditDraftId)
        .put("swap", swap?.let(::JSONObject))
        .put(if (action.batchPayment) "batch_accounting" else "payment_accounting", paymentAccounting?.encode())
        .put("submission_attempts", submissionAttempts.takeIf { it.isNotEmpty() }
            ?.let { JSONArray(it.map(ReceiptSubmissionAttempt::encode)) })

    companion object {
        fun read(value: JSONObject) = with(value) {
            Receipt(getString("id"), Action.valueOf(getString("action")), getString("recipient"),
                getString("amount"), getString("fee"), getString("network"),
                optString("transaction"), getString("inputs"), getLong("next_height"),
                optBoolean("submitted"), getBoolean("accepted"), getBoolean("ckb_confirmed"),
                optLongOrNull("certified"), optLongOrNull("nonce"), optLongOrNull("checkpoint"),
                getBoolean("settled"), optString("rejected").ifBlank { null }, optString("message_id").ifBlank { null },
                optJSONObject("token")?.let(TokenTransfer::read), optString("spore").ifBlank { null },
                optString("escrow_input").ifBlank { null }, optString("release_hash").ifBlank { null },
                optString("message_hash").ifBlank { null }, optString("stake").ifBlank { null },
                optBoolean("tracks_checkpoint", optBoolean("stake_checkpoint") || optBoolean("market_checkpoint")),
                optString("market").ifBlank { null }, optLongOrNull("market_expires"),
                optString("market_outcome").ifBlank { null },
                optString("withdrawal_ticket").ifBlank { null }, optString("mailbox_type").ifBlank { null },
                optLongOrNull("mailbox_search_from"), optString("source_receipt").ifBlank { null },
                optString("vault_output_hint").ifBlank { null }, optInt("account_index"), optJSONObject("batch")?.toString(),
                optString("space_proposal").ifBlank { null }, optJSONObject("consolidation")?.toString(), optJSONObject("supply")?.toString(),
                optJSONObject("collectible")?.toString(), optJSONObject("space_motion")?.toString(), optJSONObject("space_asset")?.toString(),
                optJSONObject("governance")?.toString(), optLongOrNull("recorded_at_ms"), optString("payment_draft_id").ifEmpty { null },
                (optJSONObject("payment_accounting") ?: optJSONObject("batch_accounting"))?.let(PaymentAccounting::decode),
                optJSONArray("submission_attempts")?.objects()?.map(ReceiptSubmissionAttempt::read).orEmpty()
                    .takeLast(RECEIPT_SUBMISSION_HISTORY_LIMIT), optString("collectible_edit_draft_id").ifEmpty { null },
                optJSONObject("swap")?.toString())
        }
    }
}

internal data class FreshMarketSwap(val marketId: String, val amount: String, val fee: String,
    val slippage: String, val reverse: Boolean)

internal fun Receipt.freshMarketSwap(markets: List<MarketRoute>): FreshMarketSwap? {
    val failed = phase == ReceiptPhase.EXPIRED || (certified != null && marketOutcome == "rejected")
    if (action != Action.MARKET_SWAP || !failed) return null
    val snapshot = market ?: return null
    return runCatching {
        val subject = JSONObject(snapshot)
        val venue = subject.getJSONObject("venue")
        val route = markets.single { it.amm && it.id == venue.getString("id") &&
            it.base == venue.getString("base") && it.quote == venue.getString("quote") }
        val terms = subject.getJSONObject("terms")
        require(terms.getString("operation") == "swap")
        require(route.base != route.quote && fee.toULongOrNull()?.let { it > 0uL } == true)
        val units = terms.getString("amount")
        val bps = terms.getInt("slippage_bps")
        require(units.isNotEmpty() && units.all { it in '0'..'9' } && units.any { it != '0' } && bps in 0..5000)
        val reverse = terms.getString("sold") == route.quote
        require(terms.getString("sold") == (if (reverse) route.quote else route.base) &&
            terms.getString("bought") == (if (reverse) route.base else route.quote))
        FreshMarketSwap(route.id, units, capacity(fee), bps.toString(), reverse)
    }.getOrNull()
}

internal fun mergeReceiptUpdates(current: List<Receipt>, updates: List<Receipt>, insert: Boolean = false): List<Receipt> {
    val incoming = if (insert) updates.single() else null
    val added = incoming?.takeUnless { row -> current.any { it.journalKey == row.journalKey } }
    val entries = if (added == null) current else listOf(added) + current
    val indexed = entries.associateByTo(linkedMapOf(), Receipt::journalKey)
    val payouts = mutableListOf<Receipt>()
    var changed = added != null
    for (update in updates) {
        val key = update.journalKey
        val previous = indexed[key] ?: continue
        val merged = previous.merge(update)
        val row = if (merged.reservesInputs) merged else merged.withoutRetryData()
        if (row == previous && added == null) continue
        indexed[key] = row
        changed = true
        if (row.action == Action.VAULT_PAYOUT && row.settled) payouts += row
    }
    if (!changed) return current
    for (payout in payouts) {
        val source = payout.sourceReceipt ?: continue
        val key = payout.network to source
        val receipt = indexed[key] ?: continue
        indexed[key] = receipt.confirmVaultPayout(payout)
    }
    var completed = 0
    return indexed.values.filter { it.pending || completed++ < 150 }
}

private val Receipt.journalKey get() = network to id

internal fun JSONObject.optLongOrNull(name: String) = if (isNull(name)) null else getLong(name)
