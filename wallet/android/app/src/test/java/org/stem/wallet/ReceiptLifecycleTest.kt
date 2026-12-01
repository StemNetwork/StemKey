package org.stem.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiptLifecycleTest {
    private fun receipt(action: Action) = Receipt("0xtx", action, "recipient", "500", "1", "ckb/stem",
        "signed bytes", "[]", 20)

    @Test
    fun submissionHistorySurvivesChainUpdatesAndRetryDataPruning() {
        val draft = receipt(Action.CKB)
        assertTrue(Receipt.read(draft.encode()).submissionAttempts.isEmpty())
        val first = ReceiptSubmissionAttempt(1, 1000)
        val second = ReceiptSubmissionAttempt(2, 2000)
        val acknowledged = draft.copy(submissionAttempts = listOf(first, second.copy(acknowledged = true)))
        val stale = draft.copy(submissionAttempts = listOf(first, second))
        val confirmed = mergeReceiptUpdates(listOf(acknowledged), listOf(stale, draft.copy(ckbConfirmed = true))).single()
        assertEquals(acknowledged.submissionAttempts, confirmed.submissionAttempts)
        assertEquals("", confirmed.transaction)
        assertEquals(confirmed, Receipt.read(confirmed.encode()))

        val updates = (3L..(RECEIPT_SUBMISSION_HISTORY_LIMIT + 2L)).map { number ->
            draft.copy(submissionAttempts = listOf(ReceiptSubmissionAttempt(number, number * 1000)))
        }
        val bounded = mergeReceiptUpdates(listOf(confirmed), updates + stale).single()
        assertEquals(RECEIPT_SUBMISSION_HISTORY_LIMIT, bounded.submissionAttempts.size)
        assertEquals(3L, bounded.submissionAttempts.first().number)
    }

    @Test
    fun withdrawalShowsCertificationBeforeCkbAndVaultCompletion() {
        val draft = receipt(Action.WITHDRAW)
        assertNull(draft.nextCheck(ReceiptChain.CKB))
        assertEquals(ReceiptCheck.STEM_EXECUTION, draft.nextCheck(ReceiptChain.STEM))
        val applied = draft.copy(certified = 27, nonce = 0, submitted = true, accepted = true)
        assertEquals(ReceiptPhase.CERTIFIED, applied.phase)
        assertNull(applied.nextCheck(ReceiptChain.STEM))
        assertEquals(ReceiptCheck.CHECKPOINT, applied.nextCheck(ReceiptChain.CKB))
        assertFalse(applied.reservesInputs)

        val ckb = applied.copy(checkpoint = 29)
        assertEquals(ReceiptPhase.CHECKPOINTED, ckb.phase)
        assertNull(ckb.nextCheck(ReceiptChain.CKB))
        assertEquals(ReceiptCheck.VAULT_RELEASE, ckb.nextCheck(ReceiptChain.STEM))
        val settled = ckb.copy(settled = true)
        assertEquals(ReceiptPhase.SETTLED, settled.phase)
        assertFalse(settled.pending)
    }

    @Test
    fun nativePaymentTracksCkbCheckpointWhenTheProfileProvidesOne() {
        val payment = receipt(Action.STEM).copy(submitted = true, accepted = true, certified = 27)
        assertFalse(payment.pending)
        val tracked = Receipt.read(payment.copy(tracksCheckpoint = true).encode())
        assertEquals(ReceiptPhase.CERTIFIED, tracked.phase)
        assertEquals(ReceiptCheck.CHECKPOINT, tracked.nextCheck(ReceiptChain.CKB))
        assertNull(tracked.nextCheck(ReceiptChain.STEM))
        assertFalse(tracked.reservesInputs)
        val anchored = tracked.merge(tracked.copy(checkpoint = 29))
        assertEquals(ReceiptPhase.CHECKPOINTED, anchored.phase)
        assertFalse(anchored.pending)
        assertFalse(anchored.settled)
    }

    @Test
    fun repeatPaymentUsesConfirmedDirectAndBatchRecipients() {
        val stem = receipt(Action.STEM_BATCH).copy(recipient = "", certified = 27,
            batch = """{"recipients":[{"recipient":"batch recipient"}]}""")
        val ckb = stem.copy(action = Action.CKB_BATCH, certified = null, ckbConfirmed = true)
        fun addresses(item: Receipt) = item.repeatPaymentTemplate()?.recipients?.map(PaymentDraftRecipient::address)
        assertEquals(listOf("batch recipient"), addresses(Receipt.read(stem.withoutRetryData().encode())))
        assertEquals(listOf("batch recipient"), addresses(ckb))
        assertEquals(listOf("recipient"), addresses(receipt(Action.CKB).copy(ckbConfirmed = true)))
        for (action in listOf(Action.STEM_TOKEN_SEND, Action.STEM_COLLECTIBLE_SEND, Action.SPORE_SEND)) {
            assertEquals(listOf("recipient"), addresses(receipt(action).copy(certified = 27)))
            assertNull(addresses(receipt(action).copy(accepted = true)))
        }
        assertNull(addresses(stem.copy(certified = null)))
        assertNull(addresses(ckb.copy(ckbConfirmed = false, certified = 27)))
        assertNull(addresses(stem.copy(rejected = "Rejected")))
        assertNull(addresses(stem.copy(spaceProposal = "Space proposal")))
        assertEquals(listOf("one", "two"), addresses(stem.copy(batch = """{"recipients":[{"recipient":"one"},{"recipient":"two"}]}""")))
        assertNull(addresses(stem.copy(batch = """{"recipients":[{}]}""")))
        assertNull(addresses(stem.copy(action = Action.STEM_CONSOLIDATE)))
    }

    @Test
    fun repeatedBatchPreservesEachFungibleTypeAndSeparateCkbChoice() {
        val batch = """{"recipients":[
            {"recipient":"one","capacity":"34200000000","outputs":[
                {"kind":"capacity","capacity":"20000000000"},
                {"kind":"token","id":"type-one","amount":"250","capacity":"14200000000"},
                {"kind":"collectible","id":"unique"}]},
            {"recipient":"two","outputs":[{"kind":"token","id":"type-two","amount":"10"},
                {"kind":"capped","id":"capped","amount":"1"}]},
            {"recipient":"three","outputs":[{"kind":"spore","id":"spore"}]}
        ]}""".trimIndent()
        val item = receipt(Action.STEM_BATCH).copy(batch = batch, certified = 27)
        val expected = RepeatPaymentTemplate(listOf(
            PaymentDraftRecipient("one", assets = listOf(PaymentDraftAsset(PaymentAssetKind.TOKEN, "type-one")), separateCapacity = true),
            PaymentDraftRecipient("two", assets = listOf(PaymentDraftAsset(PaymentAssetKind.TOKEN, "type-two"),
                PaymentDraftAsset(PaymentAssetKind.CAPPED, "capped"))),
            PaymentDraftRecipient("three"),
        ), includesUniqueAsset = true)
        assertEquals(expected, Receipt.read(item.withoutRetryData().encode()).repeatPaymentTemplate())
        assertNull(item.copy(batch = batch.replace("\"collectible\"", "\"unknown\"")).repeatPaymentTemplate())
    }

    @Test
    fun legacyStakeAndMarketReceiptsContinueTrackingCheckpoints() {
        for ((action, flag) in listOf(Action.DELEGATE to "stake_checkpoint", Action.MARKET_SWAP to "market_checkpoint")) {
            val previous = receipt(action).copy(ckbConfirmed = action.ckbSource, certified = 27).encode()
            previous.remove("tracks_checkpoint")
            previous.put(flag, true)
            assertEquals(ReceiptCheck.CHECKPOINT, Receipt.read(previous).nextCheck(ReceiptChain.CKB))
        }
    }

    @Test
    fun freshSwapRestoresIntentOnlyAfterVerifiedFailureOnTheSameMarket() {
        val market = MarketRoute("pool", "Market", "BASE", "QUOTE", true)
        val quote = """{"venue":{"id":"pool","base":"BASE","quote":"QUOTE"},
            "terms":{"operation":"swap","sold":"QUOTE","bought":"BASE","amount":"120","slippage_bps":50}}"""
        val awaiting = receipt(Action.MARKET_SWAP).copy(market = quote, fee = "100000", marketExpires = 30)
        assertNull(awaiting.freshMarketSwap(listOf(market)))
        assertNull(awaiting.copy(certified = 27, marketOutcome = "applied").freshMarketSwap(listOf(market)))
        assertNull(awaiting.copy(marketOutcome = "rejected").freshMarketSwap(listOf(market)))

        val failed = awaiting.copy(certified = 27, marketOutcome = "rejected")
        val expected = FreshMarketSwap("pool", "120", "0.001", "50", reverse = true)
        assertEquals(expected, Receipt.read(failed.withoutRetryData().encode()).freshMarketSwap(listOf(market)))
        assertEquals(expected, awaiting.expireIfFeeLive(30, true).freshMarketSwap(listOf(market)))
        assertNull(failed.freshMarketSwap(listOf(market.copy(quote = "OTHER"))))
        assertNull(failed.copy(market = quote.replace("50", "5001")).freshMarketSwap(listOf(market)))
    }

    @Test
    fun ckbPayoutCanSettleACertifiedWithdrawalOrRewardReceipt() {
        for (action in listOf(Action.WITHDRAW, Action.STAKE_REDEEM)) {
            val certified = receipt(action).copy(certified = 27, nonce = 3, withdrawalTicket = "certified-ticket")
            assertEquals(ReceiptCheck.CHECKPOINT, certified.nextCheck(ReceiptChain.CKB))

            val checkpointed = certified.copy(checkpoint = 29)
            assertEquals(ReceiptCheck.VAULT_CKB_RELEASE, checkpointed.nextCheck(ReceiptChain.CKB))
            assertEquals(ReceiptCheck.VAULT_RELEASE, checkpointed.nextCheck(ReceiptChain.STEM))

            val reconciled = checkpointed.copy(settled = true, vaultOutputHint = "{\"tx_hash\":\"0xckb\",\"index\":\"0x1\"}")
            val reconciliation = Receipt.read(reconciled.encode())
            assertEquals(reconciled, reconciliation)
            assertEquals(ReceiptPhase.SETTLED, reconciliation.phase)
            assertFalse(reconciliation.pending)
            assertNull(reconciliation.nextCheck(ReceiptChain.CKB))
            assertNull(reconciliation.nextCheck(ReceiptChain.STEM))
            assertTrue(reconciliation.needsVaultPayoutReference)
            val payout = checkpointed.copy(settled = true, releaseHash = "0xckb")
            val settled = Receipt.read(reconciliation.merge(payout).encode())
            assertEquals(payout, settled)
            assertEquals(payout, payout.merge(reconciliation))
            assertEquals(ReceiptPhase.SETTLED, settled.phase)
            assertFalse(settled.pending)
            assertFalse(settled.needsVaultPayoutReference)
        }
    }

    @Test
    fun walletPayoutLinksToTheRightSourceOnlyAfterCkbConfirmation() {
        for (action in listOf(Action.WITHDRAW, Action.STAKE_REDEEM)) {
            val source = receipt(action).copy(certified = 27, checkpoint = 32, withdrawalTicket = "ticket")
            val payout = receipt(Action.VAULT_PAYOUT).copy(id = "0xckb", sourceReceipt = source.id,
                certified = 27, checkpoint = 32, withdrawalTicket = "ticket")
            assertEquals(payout, Receipt.read(payout.encode()))
            assertEquals(ReceiptPhase.CHECKPOINTED, payout.phase)
            assertEquals(ReceiptPhase.SUBMITTED, payout.copy(submitted = true).phase)
            val accepted = payout.copy(submitted = true, accepted = true)
            assertEquals(ReceiptPhase.ACCEPTED, accepted.phase)
            assertTrue(accepted.canRetry)
            assertEquals(ReceiptCheck.CKB_SOURCE, accepted.nextCheck(ReceiptChain.CKB))
            assertEquals(source, source.confirmVaultPayout(accepted))

            val settled = accepted.copy(ckbConfirmed = true, settled = true)
            assertEquals(source, source.confirmVaultPayout(settled.copy(withdrawalTicket = "different")))
            assertEquals(source, source.confirmVaultPayout(settled.copy(network = "other deployment")))
            assertEquals(source.copy(settled = true, releaseHash = settled.id), source.confirmVaultPayout(settled))
            assertNull(settled.nextCheck(ReceiptChain.CKB))
            assertFalse(settled.reservesInputs)
            assertFalse(settled.canRetry)
        }
    }

    @Test
    fun ckbDepositMintsIndependentlyOfAFutureCheckpoint() {
        val draft = receipt(Action.DEPOSIT)
        assertEquals(ReceiptCheck.CKB_SOURCE, draft.nextCheck(ReceiptChain.CKB))
        assertNull(draft.nextCheck(ReceiptChain.STEM))
        val committed = draft.copy(submitted = true, accepted = true, ckbConfirmed = true)
        assertNull(committed.nextCheck(ReceiptChain.CKB))
        assertEquals(ReceiptCheck.BRIDGE_MINT, committed.nextCheck(ReceiptChain.STEM))
        val minted = committed.copy(certified = 36, settled = true)
        assertEquals(ReceiptPhase.SETTLED, minted.phase)
        assertEquals(ReceiptCheck.CHECKPOINT, minted.nextCheck(ReceiptChain.CKB))
        assertTrue(minted.pending)
        assertFalse(minted.copy(checkpoint = 41).pending)
    }

    @Test
    fun ckbMessageTracksTheStemInboxAndCheckpointSeparately() {
        val posted = receipt(Action.INTERCELL_CKB).copy(ckbConfirmed = true, messageId = "id", messageHash = "record")
        assertEquals(ReceiptCheck.MESSAGE_DELIVERY, posted.nextCheck(ReceiptChain.STEM))
        assertNull(posted.nextCheck(ReceiptChain.CKB))
        val delivered = posted.merge(posted.copy(certified = 31, settled = true))
        assertEquals(ReceiptPhase.SETTLED, delivered.phase)
        assertNull(delivered.nextCheck(ReceiptChain.STEM))
        assertEquals(ReceiptCheck.CHECKPOINT, delivered.nextCheck(ReceiptChain.CKB))
        assertFalse(delivered.merge(delivered.copy(checkpoint = 39)).pending)
    }

    @Test
    fun stemMessageCheckpointAndCkbDeliveryAreDifferentMilestones() {
        val certified = receipt(Action.INTERCELL).copy(certified = 31, messageId = "id", messageHash = "record")
        assertEquals(ReceiptPhase.CERTIFIED, certified.phase)
        assertEquals(ReceiptCheck.CHECKPOINT, certified.nextCheck(ReceiptChain.CKB))
        val anchored = certified.merge(certified.copy(checkpoint = 39))
        assertEquals(ReceiptPhase.CHECKPOINTED, anchored.phase)
        assertTrue(anchored.pending)
        assertNull(anchored.nextCheck(ReceiptChain.CKB))
        assertFalse(anchored.canRetry)
        val delivered = anchored.merge(certified.copy(settled = true, releaseHash = "ckb-relay"))
        assertEquals(39L, delivered.checkpoint)
        assertEquals("ckb-relay", delivered.releaseHash)
        assertEquals(ReceiptPhase.SETTLED, delivered.phase)
        assertFalse(delivered.pending)
    }

    @Test
    fun sharedMailboxIsWatchedAfterCheckpointAndRestoredAcrossWalletRestarts() {
        val certified = receipt(Action.INTERCELL).copy(certified = 31, messageId = "id", messageHash = "record",
            mailboxType = "{\"code_hash\":\"0x01\"}", mailboxSearchFrom = 24)
        assertEquals(ReceiptCheck.CHECKPOINT, certified.nextCheck(ReceiptChain.CKB))
        val anchored = Receipt.read(certified.copy(checkpoint = 39).encode())
        assertEquals(24L, anchored.mailboxSearchFrom)
        assertEquals(certified.mailboxType, anchored.mailboxType)
        assertEquals(ReceiptCheck.INTERCELL_CKB_DELIVERY, anchored.nextCheck(ReceiptChain.CKB))
        val delivered = anchored.merge(anchored.copy(settled = true, releaseHash = "ckb-relay"))
        assertEquals(ReceiptPhase.SETTLED, delivered.phase)
        assertFalse(delivered.pending)
        assertNull(delivered.nextCheck(ReceiptChain.CKB))
    }

    @Test
    fun walletRelayWaitsForCkbEvenWithAnAuthenticatedSourceProof() {
        val draft = receipt(Action.INTERCELL_CKB_RECEIVE).copy(
            certified = 30, checkpoint = 32, messageId = "id", messageHash = "record")
        assertEquals(ReceiptPhase.CHECKPOINTED, draft.phase)
        assertEquals(ReceiptCheck.CKB_SOURCE, draft.nextCheck(ReceiptChain.CKB))
        assertNull(draft.nextCheck(ReceiptChain.STEM))
        assertTrue(draft.reservesInputs)
        val submitted = draft.copy(submitted = true)
        assertEquals(ReceiptPhase.SUBMITTED, submitted.phase)
        val accepted = submitted.copy(accepted = true)
        assertEquals(ReceiptPhase.ACCEPTED, accepted.phase)
        val rejected = accepted.merge(submitted.copy(rejected = "Mailbox Cell spent on CKB"))
        assertEquals(ReceiptPhase.REJECTED, rejected.phase)
        assertFalse(rejected.reservesInputs)
        val settled = accepted.merge(accepted.copy(ckbConfirmed = true, settled = true))
        assertEquals(ReceiptPhase.SETTLED, settled.phase)
        assertFalse(settled.pending)
    }

    @Test
    fun delayedSubmissionAndProofRepliesMergeWithoutRegressingMilestones() {
        val draft = receipt(Action.MARKET_SWAP).copy(marketExpires = 148, tracksCheckpoint = true)
        val submitted = draft.copy(submitted = true, accepted = true)
        val certified = draft.copy(certified = 26, marketOutcome = "applied", nextHeight = 27)
        assertEquals(ReceiptPhase.CERTIFIED, certified.phase)
        val checkpoint = certified.copy(checkpoint = 40)
        for (order in listOf(
            listOf(submitted, certified, checkpoint),
            listOf(checkpoint, submitted, certified),
            listOf(certified, checkpoint, submitted)
        )) {
            var current = order.fold(draft, Receipt::merge)
            repeat(512) { offset ->
                current = current.merge(draft.copy(nextHeight = 21L + offset % 6))
            }
            assertEquals("0xtx", current.id)
            assertEquals(ReceiptPhase.CHECKPOINTED, current.phase)
            assertTrue(current.accepted)
            assertTrue(current.submitted)
            assertEquals(26L, current.certified)
            assertEquals(27L, current.nextHeight)
            assertEquals("applied", current.marketOutcome)
            assertFalse(current.pending)
        }
    }

    @Test
    fun receiptBatchPreservesOrderAndMergesLateRepliesAgainstCurrentState() {
        val original = List(128) { index -> receipt(Action.STEM).copy(id = "0x$index", submitted = true) }
        val anotherNetwork = original.first().copy(network = "another deployment")
        val current = original + anotherNetwork
        val certifications = original.reversed().map { it.copy(certified = 26, nextHeight = 27, accepted = true) }
        val merged = mergeReceiptUpdates(current, certifications + original)

        assertEquals(current.map { it.id }, merged.map { it.id })
        assertSame(anotherNetwork, merged.last())
        for (row in merged.dropLast(1)) {
            assertEquals(ReceiptPhase.CERTIFIED, row.phase)
            assertEquals(27L, row.nextHeight)
            assertFalse(row.canRetry)
            assertEquals("", row.transaction)
        }
        assertSame(merged, mergeReceiptUpdates(merged, original + anotherNetwork.copy(network = "untracked")))
    }

    @Test
    fun receiptBatchLinksPayoutBeforePruningAndKeepsPendingSignedTransactions() {
        val source = receipt(Action.WITHDRAW).copy(certified = 27, checkpoint = 32)
        val payout = receipt(Action.VAULT_PAYOUT).copy(id = "0xckb", sourceReceipt = source.id, withdrawalTicket = "ticket")
        val confirmed = payout.copy(ckbConfirmed = true, settled = true)
        val old = List(150) { index -> receipt(Action.CKB).copy(id = "0xold$index", ckbConfirmed = true).withoutRetryData() }
        val pending = receipt(Action.STEM).copy(id = "0xpending")
        val current = listOf(payout, source) + old
        val inserted = mergeReceiptUpdates(current, listOf(pending), insert = true)
        assertEquals(pending, inserted.first())
        assertTrue(inserted.first().canRetry)

        val updated = mergeReceiptUpdates(inserted, listOf(confirmed, source.copy(withdrawalTicket = "ticket")))
        assertEquals(pending, updated.first())
        assertEquals(ReceiptPhase.SETTLED, updated[1].phase)
        assertEquals(ReceiptPhase.SETTLED, updated[2].phase)
        assertEquals(confirmed.id, updated[2].releaseHash)
        assertEquals(151, updated.size)
    }

    @Test
    fun marketExpiryRequiresAnAuthenticatedLiveFeeCellAtTheSignedHeight() {
        val draft = receipt(Action.MARKET_SWAP).copy(marketExpires = 148, tracksCheckpoint = true)
        assertEquals(draft, draft.expireIfFeeLive(147, true))
        assertEquals(draft, draft.expireIfFeeLive(149, false))
        val expired = draft.expireIfFeeLive(148, true)
        assertEquals(ReceiptPhase.EXPIRED, expired.phase)
        assertFalse(expired.reservesInputs)

        val rejectedExecution = draft.copy(certified = 90, marketOutcome = "rejected")
        val recovered = expired.merge(rejectedExecution)
        assertEquals(ReceiptPhase.CERTIFIED, recovered.phase)
        assertNull(recovered.rejected)
        assertEquals(recovered, recovered.expireIfFeeLive(150, true))
        assertEquals(ReceiptCheck.CHECKPOINT, recovered.nextCheck(ReceiptChain.CKB))
        val checkpointed = recovered.merge(recovered.copy(checkpoint = 154))
        assertEquals(ReceiptPhase.CHECKPOINTED, checkpointed.phase)
        assertEquals("rejected", Receipt.read(checkpointed.encode()).marketOutcome)
    }

    @Test
    fun detachedMetadataAndOldInlineReceiptsDecodeWithoutLosingIdentity() {
        val original = receipt(Action.SPORE_DEPOSIT).copy(messageId = "message", messageHash = "payload-hash")
        assertEquals(original, Receipt.read(original.encode()))
        val stored = original.encode().apply { remove("transaction") }
        val decoded = Receipt.read(stored)
        assertEquals(original.id, decoded.id)
        assertEquals(original.messageHash, decoded.messageHash)
        assertTrue(decoded.reservesInputs)
        assertFalse(decoded.canRetry)
        assertEquals(original, decoded.copy(transaction = original.transaction))
    }
}
