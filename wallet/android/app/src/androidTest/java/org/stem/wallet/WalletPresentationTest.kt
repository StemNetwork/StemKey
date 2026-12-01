package org.stem.wallet

import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class WalletPresentationTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun communityAgendaRanksAvailableActionsAndShowsTheRightDeadline() {
        val state = JSONObject("""
            {"proposals":[
              {"id":1,"title":"Vote on materials","closed":false,"executed":false,"passed":false,
               "closes_ms":1200,"unlock_at_ms":0,"can_execute":false,"can_archive":false,"ballots":[]},
              {"id":2,"title":"Scheduled payment","closed":true,"executed":false,"passed":true,
               "closes_ms":900,"unlock_at_ms":1400,"can_execute":false,"can_archive":false,"ballots":[]},
              {"id":3,"title":"Completed motion","closed":true,"executed":true,"passed":true,
               "closes_ms":900,"unlock_at_ms":0,"can_execute":false,"can_archive":true,"ballots":[]},
              {"id":4,"title":"Collect voting assets","closed":true,"executed":false,"passed":true,
               "closes_ms":900,"unlock_at_ms":0,"can_execute":true,"can_archive":false,"ballots":[{"owner":"mine"}]},
              {"id":5,"title":"Approved grant","closed":true,"executed":false,"passed":true,
               "closes_ms":950,"unlock_at_ms":0,"can_execute":true,"can_archive":false,"ballots":[]},
              {"id":6,"title":"Closing first","closed":false,"executed":false,"passed":false,
               "closes_ms":1100,"unlock_at_ms":0,"can_execute":false,"can_archive":false,"ballots":[]}
            ]}
        """.trimIndent())
        val snapshot = GovernanceSnapshot(state, emptyList(), emptyList(), 21, 1000)
        val agenda = snapshot.agenda("mine")
        assertEquals(listOf(4L, 5L, 6L, 1L, 3L, 2L), agenda.map { it.proposal.id })
        assertEquals(GovernanceOperation.EXECUTE, snapshot.agenda("another").firstOrNull()?.action)
        assertEquals(1400L, agenda.last().deadline)
        val fresh = mutableStateOf(true)
        val language = mutableStateOf("en")
        compose.setContent {
            val context = LocalContext.current
            val configuration = Configuration(context.resources.configuration).apply {
                setLocales(LocaleList.forLanguageTags(language.value))
            }
            val resources = context.createConfigurationContext(configuration).resources
            CompositionLocalProvider(LocalConfiguration provides configuration, LocalResources provides resources) {
                StemTheme {
                    Column(Modifier.width(320.dp)) {
                        GovernanceAgendaRow(agenda.first(), "mine", true, showAction = fresh.value, open = {})
                        GovernanceAgendaRow(agenda[2], "mine", true, showAction = fresh.value, open = {})
                        GovernanceAgendaRow(agenda.last(), "mine", true, showAction = fresh.value, open = {})
                    }
                }
            }
        }
        compose.onNodeWithText("Return voting assets").assertIsDisplayed()
        compose.onNode(hasText("Voting closes", substring = true)).assertIsDisplayed()
        compose.onNode(hasText("Treasury unlocks", substring = true)).assertIsDisplayed()
        compose.runOnIdle { fresh.value = false }
        compose.onNodeWithText("Return voting assets").assertDoesNotExist()
        compose.onNodeWithText("Passed").assertIsDisplayed()
        compose.runOnIdle {
            fresh.value = true
            language.value = "zh-Hans"
        }
        compose.onNodeWithText("取回投票资产").assertIsDisplayed()
        compose.onNode(hasText("投票截止", substring = true)).assertIsDisplayed()
        compose.onNode(hasText("国库解锁", substring = true)).assertIsDisplayed()
    }

    @Test
    fun collectibleRefundShowsTheSameCopyableTypeInEnglishAndChinese() {
        val type = "0x" + "bc".repeat(32)
        val receipt = JSONObject().put("operation", "release").put("weight", "1").put("choice", "for")
            .put("power", JSONObject().put("kind", "collectibles"))
            .put("voting_collectibles", org.json.JSONArray(listOf(type)))
            .put("voting_collectible_labels", JSONObject().put(type, "Birch Print"))
        val language = mutableStateOf("en")
        compose.setContent {
            val context = LocalContext.current
            val configuration = Configuration(context.resources.configuration).apply {
                setLocales(LocaleList.forLanguageTags(language.value))
            }
            val resources = context.createConfigurationContext(configuration).resources
            CompositionLocalProvider(LocalConfiguration provides configuration, LocalResources provides resources) {
                StemTheme { Column(Modifier.width(320.dp)) { GovernanceReceiptFacts(receipt) } }
            }
        }
        compose.onNodeWithText("Voting assets returned").assertIsDisplayed()
        compose.onNodeWithText("1 collectible").assertIsDisplayed()
        compose.onNode(hasText("Birch Print") and hasClickAction()).performClick()
        compose.onNodeWithText(type).assertIsDisplayed()
        compose.runOnIdle { language.value = "zh-Hans" }
        compose.onNodeWithText("退回的投票资产").assertIsDisplayed()
        compose.onNodeWithText("1 件藏品").assertIsDisplayed()
        compose.onNodeWithText(type).assertIsDisplayed()
        compose.onNodeWithContentDescription("复制收藏品 Type 哈希").assertIsDisplayed()
    }

    @Test
    fun stakingTotalsKeepTheBondWhenDelegationHistoryIsUnavailable() {
        val validator = StakeValidator("key", "45000000000", "0", 12, 0, 1, null, frozen = false, owned = true)
        val state = mutableStateOf(StakePortfolio(42, listOf(validator), null))
        compose.setContent {
            StemTheme { StakeTotals(state.value, state.value.validators, "wallet") }
        }
        fun total(field: String, amount: String) =
            compose.onNode(hasText(amount) and hasAnyAncestor(hasTestTag("wallet-stake-$field"))).assertIsDisplayed()
        total("bonded", "450 CKB")
        total("delegated", "— CKB")
        total("unbonding", "— CKB")
        compose.runOnIdle { state.value = state.value.copy(delegations = emptyList()) }
        total("delegated", "0 CKB")
        total("unbonding", "0 CKB")
    }

    @Test
    fun stakingWithdrawalUsesTheCheckpointedReductionOrTheRetirement() {
        val validator = StakeValidator("validator", "40000000000", "6500000000", 20, 40, 1, 2,
            frozen = false, owned = true, withdrawalBlock = 150)
        val delegation = StakeDelegation("delegation", validator.key, true, true, "6500000000",
            "3500000000", 30, 35, withdrawalBlock = 120)
        assertEquals(null, delegation.copy(cutoff = 0).withdrawalFrom(validator))
        assertEquals(120L, delegation.withdrawalFrom(validator)?.block)
        val completed = delegation.copy(pending = "0", cutoff = 0, withdrawalBlock = null)
        assertEquals(150L, completed.withdrawalFrom(validator)?.block)
        assertEquals(null, completed.withdrawalFrom(validator.copy(retiredHeight = 0)))
        assertEquals(null, delegation.withdrawalFrom(null)?.block)
        val frozen = validator.copy(frozen = true, faultStartHeight = 31, faultHeight = 36)
        assertTrue(frozen.bondWithdrawal().restricted)
        assertTrue(frozen.copy(bonded = "0").bondWithdrawal().readyAt(150))
        assertTrue(checkNotNull(delegation.withdrawalFrom(frozen)).readyAt(120))
        assertTrue(checkNotNull(completed.withdrawalFrom(frozen)).restricted)

        val entry = mutableStateOf(checkNotNull(completed.withdrawalFrom(validator)))
        val indexed = mutableStateOf<Long?>(149)
        compose.setContent { StemTheme { StakeWithdrawalStatus(entry.value, indexed.value) } }
        compose.onNodeWithText("Withdrawable at CKB block 150").assertIsDisplayed()
        compose.runOnIdle {
            indexed.value = 150
            assertTrue(entry.value.readyAt(indexed.value))
        }
        compose.onNodeWithText("Ready to withdraw · CKB block 150").assertIsDisplayed()
        compose.runOnIdle { indexed.value = null }
        compose.onNodeWithText("Can’t check withdrawal status · Unlocks at CKB block 150").assertIsDisplayed()
        compose.runOnIdle { entry.value = StakeWithdrawal(null) }
        compose.onNodeWithText("Withdrawal block unavailable").assertIsDisplayed()
        compose.runOnIdle {
            entry.value = checkNotNull(completed.withdrawalFrom(frozen))
            indexed.value = 160
            assertFalse(entry.value.readyAt(indexed.value))
        }
        compose.onNodeWithText("Withdrawal restricted by a validator fault").assertIsDisplayed()
    }

    @Test
    fun narrowDropdownKeepsOneAccessibleActionAndTheFullLabel() {
        val label = "A market name that needs more space than this control has"
        val action = "Choose market"
        var presses = 0
        var density = 0f
        compose.setContent {
            StemTheme {
                density = LocalDensity.current.density
                CompositionLocalProvider(LocalDensity provides Density(density, 1.4f)) {
                    Box(Modifier.width(138.dp)) { WalletDropdownButton(label, action) { presses++ } }
                }
            }
        }
        val button = compose.onNodeWithText(label).assertIsDisplayed()
        val node = button.fetchSemanticsNode()
        assertEquals(action, node.config[SemanticsActions.OnClick].label)
        assertTrue(node.boundsInRoot.height / density >= 47.5f)
        button.performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(1, presses)
    }

    @Test
    fun narrowAmountRowsPutLongLabelsAboveExactValues() {
        val width = mutableStateOf(390.dp)
        val label = "Output capacity total"
        val number = "128.50000001"
        val unit = "CKB"
        compose.setContent {
            StemTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.4f)) {
                    val amount = WalletAmount(number, unit, MaterialTheme.typography.titleMedium)
                    val columns = rememberAmountColumns(listOf(amount), MaterialTheme.typography.bodySmall)
                    Box(Modifier.width(width.value)) { WalletAmountRow(label, amount, columns) }
                }
            }
        }
        val labelNode = compose.onNodeWithText(label).assertIsDisplayed()
        val amountNode = compose.onNodeWithText("$number $unit").assertIsDisplayed()
        assertTrue(amountNode.fetchSemanticsNode().boundsInRoot.top < labelNode.fetchSemanticsNode().boundsInRoot.bottom)

        compose.runOnIdle { width.value = 185.dp }
        val labelBounds = labelNode.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val amountBounds = amountNode.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(labelBounds.bottom <= amountBounds.top)
    }

    @Test
    fun tokenNetworkRowsStayActionableAtDoubleFontSize() {
        var receiving: RecipientChain? = null
        compose.setContent {
            StemTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                    val stem = WalletAmount("0", "LONGTOKEN", MaterialTheme.typography.titleMedium)
                    val ckb = stem.copy(number = "—")
                    val amounts = rememberAmountColumns(listOf(stem, ckb), MaterialTheme.typography.bodySmall)
                    Column(Modifier.width(320.dp)) {
                        TokenNetworkRow(RecipientChain.STEM, TokenBalanceView("0"), stem, amounts, false, true,
                            send = {}, receive = { receiving = RecipientChain.STEM })
                        TokenNetworkRow(RecipientChain.CKB, TokenBalanceView(error = "Test node unavailable"), ckb, amounts, false, true,
                            send = {}, receive = { receiving = RecipientChain.CKB })
                    }
                }
            }
        }
        fun action(chain: String, label: String) =
            compose.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(hasTestTag("wallet-token-$chain")))
        compose.onNodeWithText("0 LONGTOKEN").assertIsDisplayed()
        compose.onNodeWithText("Balance unavailable").assertIsDisplayed()
        action("stem", "Send").assertIsNotEnabled()
        action("ckb", "Send").assertIsNotEnabled()
        action("stem", "Receive").assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(RecipientChain.STEM, receiving) }
        action("ckb", "Receive").assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(RecipientChain.CKB, receiving) }
    }

    @Test
    fun sendAvailabilityDistinguishesCheckingFailureAndVerifiedAmounts() {
        val availability = mutableStateOf(AssetSendAvailability())
        compose.setContent {
            StemTheme {
                val balance = WalletAmount("40", "STUDIO", MaterialTheme.typography.titleMedium)
                val columns = rememberAmountColumns(listOf(balance), MaterialTheme.typography.bodySmall)
                Box(Modifier.width(280.dp)) {
                    TokenNetworkRow(RecipientChain.STEM, TokenBalanceView("40"), balance, columns, false, true,
                        send = {}, receive = {}, availability = availability.value)
                }
            }
        }
        val send = compose.onNodeWithText("Send")
        val receive = compose.onNodeWithText("Receive")
        val refresh = compose.onNodeWithTag("wallet-asset-send-refresh")
        compose.onNodeWithText("Checking what can be sent…").assertIsDisplayed()
        send.assertIsNotEnabled()
        receive.assertIsEnabled()
        refresh.assertDoesNotExist()
        compose.runOnIdle { availability.value = AssetSendAvailability(refresh = { availability.value = AssetSendAvailability() }) }
        compose.onNodeWithText("Couldn’t check what can be sent.").assertIsDisplayed()
        send.assertIsNotEnabled()
        receive.assertIsEnabled()
        refresh.assertIsDisplayed().assertIsEnabled().performClick()
        compose.onNodeWithText("Checking what can be sent…").assertIsDisplayed()
        send.assertIsNotEnabled()
        refresh.assertDoesNotExist()
        for (amount in listOf("0", "12.5")) {
            compose.runOnIdle { availability.value = AssetSendAvailability(amount) }
            compose.onNodeWithText("Available to send · $amount STUDIO").assertIsDisplayed()
            if (amount == "0") send.assertIsNotEnabled() else send.assertIsEnabled()
            receive.assertIsEnabled()
            refresh.assertDoesNotExist()
        }
    }

    @Test
    fun legacyBatchReceiptRetainsAssetAndCapacityDetailsAcrossConfirmation() {
        val batch = JSONObject("""
            {"recipients":[{"recipient":"receiver","capacity":"14200000000","outputs":[
              {"kind":"token","id":"original-token","symbol":"TKN","amount":"125","decimals":2,"capacity":"14200000000"}
            ]}],"token_change":[]}
        """.trimIndent())
        val pending = Receipt("batch", Action.CKB_BATCH, "receiver", "14200000000", "100000", "devnet",
            "signed", "[]", 22, submitted = true, accepted = true, batch = batch.toString())
        val receipt = mutableStateOf(pending.copy(submitted = false, accepted = false))
        compose.setContent {
            StemTheme {
                ReceiptDetails(receipt.value, Modifier.width(360.dp), false, null, null,
                    open = {}, retry = {}, verifyDelivery = { _, _ -> }, reviewPayout = { _, _, _ -> })
            }
        }
        compose.onNodeWithTag("wallet-milestone:Submitted").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Submission unconfirmed"))
        compose.runOnIdle { receipt.value = pending }
        compose.onNodeWithTag("wallet-milestone:Accepted").assertIsDisplayed()
        compose.onNodeWithText("Net account debit").assertDoesNotExist()
        compose.onNodeWithText("1.25 TKN").assertIsDisplayed()
        compose.onNodeWithText("Output capacity total").assertDoesNotExist()
        compose.runOnIdle { receipt.value = pending.copy(ckbConfirmed = true).withoutRetryData() }
        compose.onNodeWithTag("wallet-milestone:CKB confirmed").assertIsDisplayed()
        compose.onNodeWithText("Status history").performClick()
        compose.onNodeWithTag("wallet-milestone:Accepted").assertIsDisplayed()
        compose.onNodeWithText("Status history").performClick()
        compose.onNodeWithText("Transaction details").performScrollTo().performClick()
        compose.onNodeWithText("Recipient 1 carried capacity").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("1.25 TKN · 142 CKB").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { receipt.value = pending.copy(rejected = "Test transaction rejected.") }
        compose.onNodeWithTag("wallet-milestone:Rejected").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Test transaction rejected.").assertIsDisplayed()
        compose.onNodeWithText("Retry same transaction").assertDoesNotExist()
    }

    @Test
    fun olderConsolidationKeepsOutputsWhenItsInputsWerePruned() {
        val id = testHash("71")
        val summary = JSONObject("""
            {"before":2,"after":1,"outputs":[{"kind":"capacity","index":0,"capacity":"29999000000"}]}
        """.trimIndent())
        val saved = Receipt(id, Action.CKB_CONSOLIDATE, "owner", "29999000000", "1000000", "devnet",
            "", "[]", 22, submitted = true, accepted = true, ckbConfirmed = true, consolidation = summary.toString())
        compose.setContent {
            StemTheme {
                ReceiptDetails(Receipt.read(saved.encode()), Modifier.width(360.dp), false, null, null,
                    open = {}, retry = {}, verifyDelivery = { _, _ -> }, reviewPayout = { _, _, _ -> })
            }
        }
        compose.onNodeWithText("2 inputs → 1 output").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Input Cells").performScrollTo().performClick()
        compose.onNodeWithText("Input details are unavailable for this older receipt.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Output Cells").performScrollTo().performClick()
        compose.onNodeWithText("$id:0").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Copy output outpoint 1").assertIsDisplayed()
    }

    @Test
    fun trackedRowsStayAnchoredAcrossRepeatedHighFrequencyUpdates() {
        val first = Receipt("first", Action.WITHDRAW, "receiver", "10000000000", "1", "devnet",
            "signed", "[]", 22, submitted = true)
        val second = first.copy(id = "second", action = Action.MARKET_SWAP, recipient = "BASE / QUOTE", accepted = true)
        val entries = mutableStateOf(listOf(first, second))
        compose.setContent {
            MaterialTheme { ActivityFeed(entries.value, Modifier.width(360.dp), rememberLazyListState()) {} }
        }
        val a = compose.onNodeWithTag("receipt-first")
        val b = compose.onNodeWithTag("receipt-second")
        val firstBounds = a.fetchSemanticsNode().boundsInRoot
        val secondBounds = b.fetchSemanticsNode().boundsInRoot
        val tradeStage = compose.onNodeWithTag("receipt-stage-second", useUnmergedTree = true)
        val tradeStageBounds = tradeStage.fetchSemanticsNode().boundsInRoot

        val accepted = first.copy(accepted = true)
        val certified = accepted.copy(certified = 24)
        val checkpointed = certified.copy(checkpoint = 29)
        for (observed in listOf(accepted, certified, checkpointed, checkpointed.copy(settled = true))) {
            compose.runOnIdle {
                val burst = List(32) { event -> observed.copy(nextHeight = observed.nextHeight + event) }
                val rejectedTrade = second.copy(certified = 24, checkpoint = observed.checkpoint, marketOutcome = "rejected")
                entries.value = mergeReceiptUpdates(entries.value, burst + rejectedTrade)
            }
            a.assertIsDisplayed().assert(hasText(observed.phase.label))
            val tradePhase = if (observed.checkpoint == null) ReceiptPhase.CERTIFIED else ReceiptPhase.CHECKPOINTED
            b.assertIsDisplayed().assert(hasText(tradePhase.label) and hasText("Trade rejected"))
            assertEquals(firstBounds, a.fetchSemanticsNode().boundsInRoot)
            assertEquals(secondBounds, b.fetchSemanticsNode().boundsInRoot)
            assertEquals(tradeStageBounds, tradeStage.fetchSemanticsNode().boundsInRoot)
        }
    }

    @Test
    fun withdrawalDetailsStayAnchoredThroughCheckpointAndPayout() {
        val initial = Receipt("0x" + "12".repeat(32), Action.WITHDRAW, "receiver", "10000000000", "1", "devnet",
            "signed", "[]", 22, submitted = true)
        val receipt = mutableStateOf(initial)
        val payout = mutableStateOf<String?>(null)
        var opened: String? = null
        var retried: String? = null
        compose.setContent {
            StemTheme {
                ReceiptDetails(receipt.value, Modifier.width(360.dp), false, null, payout.value,
                    open = { opened = it }, retry = { retried = it }, verifyDelivery = { _, _ -> }, reviewPayout = { _, _, _ -> })
            }
        }
        val transaction = compose.onNodeWithText("Transaction ID").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Copy Transaction ID").assertIsEnabled()
        val certified = initial.copy(accepted = true, certified = 24, withdrawalTicket = "ticket").withoutRetryData()
        val checkpointed = certified.copy(checkpoint = 26)
        compose.runOnIdle { receipt.value = initial.copy(accepted = true) }
        compose.onNodeWithTag("wallet-milestone:Accepted")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "In progress"))
            .assertTextContains("Waiting for Stem to confirm")
        compose.onNodeWithText("Status history").performScrollTo().performClick()
        compose.onNodeWithTag("wallet-milestone:Certified").performScrollTo()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "In progress"))
        compose.onNodeWithText("Status history").performScrollTo().performClick()
        val retry = compose.onNodeWithText("Retry same transaction")
        retry.performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(initial.id, retried) }
        for ((observed, stage) in listOf(certified to "Certified", checkpointed to "Checkpointed")) {
            compose.runOnIdle { receipt.value = mergeReceiptUpdates(listOf(receipt.value), listOf(observed)).single() }
            val summary = compose.onNodeWithTag("wallet-milestone:$stage").performScrollTo()
            assertTrue(summary.fetchSemanticsNode().boundsInRoot.top < transaction.fetchSemanticsNode().boundsInRoot.top)
        }
        retry.assertDoesNotExist()

        val reference = compose.onNodeWithText("CKB payout transaction")
        val copyPayout = compose.onNodeWithContentDescription("Copy CKB payout transaction")
        reference.performScrollTo()
        val action = compose.onNodeWithTag("wallet-vault-payout-action").assertIsDisplayed()
        val actionBounds = action.fetchSemanticsNode().boundsInRoot
        val referenceBounds = reference.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        copyPayout.assertIsNotEnabled()
        compose.onNodeWithText("Pay out on CKB").assertIsEnabled()

        val payoutId = "0x" + "ab".repeat(32)
        compose.runOnIdle { payout.value = payoutId }
        compose.onNodeWithText("Track CKB payout").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(payoutId, opened) }
        assertEquals(actionBounds, action.fetchSemanticsNode().boundsInRoot)

        compose.runOnIdle { receipt.value = checkpointed.copy(settled = true) }
        compose.onNodeWithText("CKB payout settled").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("Settlement verified").assertIsDisplayed()
        assertEquals(actionBounds, action.fetchSemanticsNode().boundsInRoot)
        assertEquals(referenceBounds, reference.fetchSemanticsNode().boundsInRoot)

        compose.runOnIdle { receipt.value = receipt.value.copy(releaseHash = payoutId) }
        compose.onNodeWithText(payoutId).assertIsDisplayed()
        copyPayout.assertIsEnabled()
        assertEquals(actionBounds, action.fetchSemanticsNode().boundsInRoot)
        assertEquals(referenceBounds, reference.fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun largeTextFitsFullBalanceOnACompactScreen() {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 1.4f)) {
                StemTheme { Box(Modifier.width(300.dp)) { AnimatedBalance("1000000000012345678", compact = true) } }
            }
        }
        val balance = compose.onNodeWithTag("animated-balance-value")
        balance.assertIsDisplayed().assert(hasText("10,000,000,000.12345678 CKB"))
        val layout = mutableListOf<TextLayoutResult>()
        balance.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> read(layout) }
        val result = layout.single()
        assertTrue("Balance overflow at ${result.layoutInput.style.fontSize}: ${result.size}, ${result.lineCount} lines",
            !result.hasVisualOverflow)
    }

    @Test
    fun fasterBalanceEventsKeepGeometryAndAnimateToLatestValue() {
        val balance = mutableStateOf("100000000")
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme { Box(Modifier.width(360.dp)) { AnimatedBalance(balance.value) } }
        }
        compose.mainClock.advanceTimeByFrame()
        val value = compose.onNodeWithTag("animated-balance-value")
        val bounds = value.fetchSemanticsNode().boundsInRoot
        fun shown() = value.fetchSemanticsNode().config[SemanticsProperties.Text].single().text
            .removeSuffix(" CKB").replace(",", "").toBigDecimal()
        compose.runOnIdle { balance.value = "1000000000000" }
        compose.mainClock.advanceTimeBy(128)
        val moving = shown()
        assertTrue(moving > "1".toBigDecimal() && moving < "10000".toBigDecimal())
        var previous = moving
        repeat(12) { index ->
            val target = index + 10001L
            compose.runOnIdle { balance.value = (target * 100_000_000).toString() }
            compose.mainClock.advanceTimeBy(48)
            val current = shown()
            assertTrue(current >= previous && current <= target.toBigDecimal())
            previous = current
            assertEquals(bounds, value.fetchSemanticsNode().boundsInRoot)
        }
        compose.mainClock.advanceTimeBy(350)
        assertEquals("10012".toBigDecimal(), shown())
        value.assert(hasText("10,012 CKB"))
        assertEquals(bounds, value.fetchSemanticsNode().boundsInRoot)

        compose.runOnIdle { balance.value = "4400000000" }
        compose.mainClock.advanceTimeBy(112)
        val falling = shown()
        assertTrue(falling > "44".toBigDecimal() && falling < "10012".toBigDecimal())
        compose.runOnIdle { balance.value = "200000000" }
        compose.mainClock.advanceTimeBy(64)
        assertTrue(shown() in "2".toBigDecimal()..falling)
        compose.mainClock.advanceTimeBy(350)
        assertEquals("2".toBigDecimal(), shown())
        assertEquals(bounds, value.fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun orderBookPreservesViewportAndCanScrollPastSixOrders() {
        val initial = List(12) { index -> MarketOrder(index.toString(), (1200 - index).toString(), "2", false, false) }
        val depth = mutableStateOf(initial)
        compose.setContent {
            MaterialTheme { OrderBookSide(bids = true, depth.value, Modifier.width(180.dp), Color.Cyan) }
        }
        val book = compose.onNodeWithTag("market-depth-bids")
        val bounds = book.fetchSemanticsNode().boundsInRoot
        book.performScrollToIndex(11)
        val anchored = compose.onNodeWithText("1189")
        anchored.assertIsDisplayed()
        val rowBounds = anchored.fetchSemanticsNode().boundsInRoot
        repeat(12) { tick ->
            compose.runOnIdle {
                val best = MarketOrder("best-$tick", (1300 + tick).toString(), "1", false, false)
                depth.value = listOf(best) + initial.map { it.copy(size = (tick + 3).toString()) }
            }
            anchored.assertIsDisplayed()
            assertEquals(rowBounds, anchored.fetchSemanticsNode().boundsInRoot)
            assertEquals(bounds, book.fetchSemanticsNode().boundsInRoot)
        }
    }

    @Test
    fun cancelMenuKeepsOrderTargetsAnchoredThroughFills() {
        val first = MarketOrder("11", "100", "7", false, true)
        val second = MarketOrder("12", "99", "5", false, true)
        val incoming = MarketOrder("13", "101", "6", false, true)
        val orders = mutableStateOf(listOf(first, second))
        var selected: String? = null
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(320.dp)) { CancelOrderMenu(orders.value, true) { selected = it } }
            }
        }
        compose.onNodeWithText("Cancel open order").performClick()
        val firstRow = compose.onNodeWithTag("market-cancel-11")
        val secondRow = compose.onNodeWithTag("market-cancel-12")
        val firstBounds = firstRow.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val secondBounds = secondRow.assertIsDisplayed().fetchSemanticsNode().boundsInRoot

        compose.runOnIdle { orders.value = listOf(incoming, second.copy(size = "3")) }
        firstRow.assert(hasText("#11 · Closed")).assertIsNotEnabled()
        secondRow.assert(hasText("#12 · 3 @ 99")).assertIsEnabled()
        compose.onNodeWithTag("market-cancel-13").assertDoesNotExist()
        assertEquals(firstBounds, firstRow.fetchSemanticsNode().boundsInRoot)
        assertEquals(secondBounds, secondRow.fetchSemanticsNode().boundsInRoot)
        secondRow.performClick()
        compose.runOnIdle { assertEquals("12", selected) }

        compose.onNodeWithText("Cancel open order").performClick()
        compose.onNodeWithTag("market-cancel-13").assertIsEnabled()
        firstRow.assertDoesNotExist()
    }
}
