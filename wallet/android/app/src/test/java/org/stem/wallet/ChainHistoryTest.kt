package org.stem.wallet

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class ChainHistoryTest {
    @Test
    fun focusedReceiptsUseExactAssetTypesAndDistinguishNetChangeFromGrossOutputs() {
        val first = ActivityAsset("first", "TKN", 2, false, JSONObject(), "first-stem")
        val second = first.copy(id = "second", stemType = "second-stem")
        val changeOnly = first.copy(id = "change", stemType = "change-stem")
        fun token(asset: ActivityAsset, units: Int) = JSONObject().put("kind", "token").put("id", asset.id)
            .put("amount", units.toString()).put("decimals", 2)
        val recipients = listOf(
            JSONObject().put("outputs", listOf(token(first, 200), token(second, 750)).asJson()),
            JSONObject().put("outputs", listOf(token(first, 25)).asJson()),
        )
        val receipt = Receipt("transfer", Action.CKB_BATCH, "recipient", "30000000000", "100000", "network", "", "[]", 20,
            batch = JSONObject().put("recipients", recipients.asJson()).put("token_change", listOf(token(changeOnly, 80)).asJson()).toString())
        assertEquals(RecordedAssetQuantity(225.toBigInteger(), 2), first.recordedQuantity(receipt))
        assertEquals(RecordedAssetQuantity(750.toBigInteger(), 2), second.recordedQuantity(receipt))
        assertTrue(changeOnly.receiptMatches(receipt))
        assertNull(changeOnly.recordedQuantity(receipt))

        fun option(asset: ActivityAsset) = PaymentAssetOption(PaymentAssetKind.TOKEN, asset.id, asset.label, null, decimals = 2)
        val accounting = PaymentAccounting(100000.toBigInteger(), 100000.toBigInteger(),
            listOf(ReviewedAssetDebit(option(first), 25.toBigInteger(), 2)),
            listOf(option(first), option(second)).associateBy { it.kind to it.id }, setOf("self"))
        val reviewed = receipt.copy(paymentAccounting = accounting)
        assertEquals(RecordedAssetQuantity((-25).toBigInteger(), 2, net = true), first.recordedQuantity(reviewed))
        assertEquals(RecordedAssetQuantity(BigInteger.ZERO, 2, net = true), second.recordedQuantity(reviewed))
        fun sent(asset: ActivityAsset) = activityItems(listOf(reviewed), emptyList(), ActivityChain.CKB,
            ActivityDirection.OUT, null, allAccounts = false, preferIndexed = true, asset = asset)
        assertEquals(1, sent(first).size)
        assertTrue(sent(second).isEmpty())
    }

    private val accountA = ActivitySubject(0, "Main", JSONObject())
    private val accountB = ActivitySubject(1, "Savings", JSONObject())
    private val anchor = ActivityAnchor(20)

    private fun effect(id: String, height: Long, spent: Long?, received: Long?) = ActivityEffect(
        id, height, height * 1000, spent?.toBigInteger(), received?.toBigInteger(), spent != 0L, received != 0L,
    )

    @Test
    fun allAccountsWaitForEffectsFromEachAccountAtTheSameHeight() {
        val history = ChainHistory(ActivityChain.STEM, anchor, listOf(accountA, accountB), mapOf(
            0 to ActivityPage(listOf(effect("incoming", 19, 0, 100), effect("transfer", 17, 101, 0)), 1, null),
            1 to ActivityPage(listOf(effect("other", 18, 0, 75)), 1, "page-one"),
        ))
        assertEquals(setOf("incoming"), history.rows().map { it.effect.id }.toSet())
        assertEquals(listOf(accountB), history.nextAccounts())

        val expanded = history.advance(mapOf(1 to ActivityPage(listOf(effect("transfer", 17, 0, 100)), 1, null)))
        val transfer = expanded.rows().single { it.effect.id == "transfer" }
        assertEquals(listOf("Main", "Savings"), transfer.accounts.map { it.account.name })
        assertEquals(listOf((-101).toBigInteger(), 100.toBigInteger()), transfer.accounts.map { it.effect.change })
        assertEquals((-1).toBigInteger(), transfer.effect.change)
        assertFalse(expanded.hasMore)

        val pending = Receipt("transfer", Action.STEM, "receiver", "100", "1", "devnet", "signed", "[]", 10, tracksCheckpoint = true)
        fun items(receipt: Receipt, allAccounts: Boolean, event: IndexedActivity = transfer) = activityItems(listOf(receipt), listOf(event), ActivityChain.STEM,
            ActivityDirection.ANY, null, allAccounts, preferIndexed = false)
        val before = items(pending, allAccounts = true)
        val confirmed = pending.copy(certified = 17)
        val after = items(confirmed, allAccounts = true)
        assertTrue(before.single() is ActivityListItem.Local)
        assertTrue(confirmed.pending)
        assertTrue(after.single() is ActivityListItem.Chain)
        assertTrue(items(confirmed.copy(action = Action.WITHDRAW), allAccounts = true).single() is ActivityListItem.Local)
        assertTrue(items(confirmed.copy(action = Action.MARKET_SWAP), allAccounts = true).single() is ActivityListItem.Local)
        val unresolved = transfer.copy(effect = transfer.effect.copy(spent = null))
        assertTrue(items(confirmed, allAccounts = true, event = unresolved).single() is ActivityListItem.Local)
        val zone = ZoneId.of("UTC")
        val previous = activityPlacements(before, zone, emptyMap())
        assertEquals(previous, activityPlacements(after, zone, previous))
        assertTrue(items(confirmed, allAccounts = false).single() is ActivityListItem.Local)
    }

    @Test
    fun confirmedSingleAccountActivityPrefersTheIndexedChangeAndKeepsRecoveryForPendingOrFailedReceipts() {
        val id = "0x" + "7a".repeat(32)
        val event = effect(id, 17, 101, 0)
        val ckb = IndexedActivity(ActivityChain.CKB, event, listOf(IndexedAccountEffect(accountA.displayAccount, event)))
        val stem = ckb.copy(chain = ActivityChain.STEM)
        val receipt = Receipt(id, Action.CKB, "receiver", "100", "1", "devnet", "signed", "[]", 16)
        fun rows(local: Receipt, row: IndexedActivity, asset: Boolean = false) =
            activityItems(listOf(local), listOf(row), null, ActivityDirection.ANY, null, allAccounts = false, preferIndexed = asset)
        val waiting = rows(receipt, ckb).single()
        val confirmedReceipt = receipt.copy(ckbConfirmed = true)
        val confirmed = rows(confirmedReceipt, ckb).single()
        assertTrue(waiting is ActivityListItem.Local)
        assertEquals(ActivityListItem.Chain(ckb, confirmedReceipt), confirmed)
        assertEquals(waiting.key, confirmed.key)
        assertTrue(ckb.matchesReceipt(receipt))
        assertFalse(stem.matchesReceipt(receipt))
        assertEquals(2, rows(receipt.copy(ckbConfirmed = true), stem).size)
        assertTrue(rows(receipt.copy(action = Action.DEPOSIT, ckbConfirmed = true), ckb, asset = true).single() is ActivityListItem.Local)
        assertTrue(rows(receipt.copy(rejected = "rejected"), ckb, asset = true).single() is ActivityListItem.Local)
        val market = receipt.copy(action = Action.MARKET_SWAP, certified = 17, marketOutcome = "rejected")
        assertTrue(rows(market, stem, asset = true).single() is ActivityListItem.Local)
        val certified = receipt.copy(action = Action.STEM, certified = 17)
        assertEquals(ActivityListItem.Chain(stem, certified), rows(certified, stem).single())
    }

    @Test
    fun emptyExhaustedPageReleasesThePreviouslyHeldBlock() {
        val history = ChainHistory(ActivityChain.CKB, anchor, listOf(accountA, accountB), mapOf(
            0 to ActivityPage(listOf(effect("unknown", 15, null, 12)), null, "page-one"),
            1 to ActivityPage(emptyList(), null, null),
        ))
        assertTrue(history.rows().isEmpty())
        val row = history.advance(mapOf(0 to ActivityPage(emptyList(), null, null))).rows().single()
        assertNull(row.effect.change)
        assertEquals(ActivityDirection.ANY, row.effect.direction)
        assertEquals(12.toBigInteger(), row.effect.received)
        assertTrue(row.effect.matchesDirection(ActivityDirection.IN))
        assertTrue(row.effect.matchesDirection(ActivityDirection.OUT))
        assertFalse(effect("incoming", 15, 0, null).matchesDirection(ActivityDirection.OUT))
        assertFalse(effect("zero", 15, 12, 12).matchesDirection(ActivityDirection.IN))
    }

    @Test
    fun filteredCandidatePageStillGatesTheOtherAccountsResults() {
        val history = ChainHistory(ActivityChain.CKB, anchor, listOf(accountA, accountB), mapOf(
            0 to ActivityPage(emptyList(), null, "prefix-page", lastScannedHeight = 18),
            1 to ActivityPage(listOf(effect("transfer", 17, 0, 1)), null, null),
        ))
        assertTrue(history.rows().isEmpty())
        assertEquals(listOf(accountA), history.nextAccounts())
        val matching = history.advance(mapOf(0 to ActivityPage(listOf(effect("transfer", 17, 1, 0)), null, null)))
        assertEquals(0.toBigInteger(), matching.rows().single().effect.change)
        assertFalse(matching.hasMore)
    }

    @Test
    fun olderPageMustKeepItsAnchorAndRetryReceivesTheLastValidCursor() = runBlocking {
        val browser = ActivityHistory()
        val chain = ActivityChain.CKB
        val key = false to chain
        val savedAnchor = ActivityAnchor(20, "saved-block")
        val pages = mapOf(0 to ActivityPage(listOf(effect("recent", 19, 0, 100)), 1, "next"))
        val saved = ChainHistory(chain, savedAnchor, listOf(accountA), pages)
        browser.load({ _, _, _ -> saved }, false, chain)
        browser.load({ _, _, _ -> ChainHistory(chain, ActivityAnchor(20, "different-block"), listOf(accountA), pages) },
            false, chain, older = true)
        assertEquals(ActivityLoadFailure("Activity coverage changed. Refresh to continue.", older = true), browser.errors[key])
        assertEquals(saved, browser.history[key])
        browser.retry({ _, _, previous ->
            assertEquals(saved, previous)
            checkNotNull(previous).advance(mapOf(0 to ActivityPage(listOf(effect("older", 9, 15, 0)), 1, null)))
        }, false, chain)
        assertEquals(listOf("recent", "older"), browser.history[key]?.rows()?.map { it.effect.id })
        assertNull(browser.errors[key])
    }

    @Test(expected = IllegalStateException::class)
    fun aPageCannotRepeatATransaction() {
        val effect = effect("same", 12, 0, 12)
        val history = ChainHistory(ActivityChain.CKB, anchor, listOf(accountA), mapOf(0 to ActivityPage(listOf(effect), null, "page-one")))
        history.advance(mapOf(0 to ActivityPage(listOf(effect), null, "page-two")))
    }

    @Test
    fun tokenActivityRetainsUnsignedPrecisionAndNeverInventsUnknownAmounts() {
        val maxUnits = "340282366920938463463374607431768211455".toBigInteger()
        assertEquals(maxUnits, activityTokenUnits("0x" + "ff".repeat(16)))
        assertEquals(258.toBigInteger(), activityTokenUnits("0x0201" + "00".repeat(14)))
        assertNull(activityTokenUnits("0x" + "ff".repeat(17)))
        val entry = JSONObject().put("id", "0x" + "22".repeat(32)).put("height", 9).put("timestamp_ms", 9000)
            .put("spent", JSONObject.NULL).put("received", maxUnits.toString()).put("has_input", true).put("has_output", true)
        val result = JSONObject().put("through", anchor.height).put("first", 8).put("entries", JSONArray(listOf(entry)))
        val effect = readStemActivity(result, anchor, null, asset = true).entries.single()
        assertNull(effect.change)
        assertEquals(maxUnits, effect.received)
        assertEquals(ActivityDirection.ANY, effect.direction)
    }

    @Test
    fun contentHistoryPagesPastTheExactCursorWithoutCountingTitleTransfers() {
        fun id(hex: String) = "0x" + hex.repeat(32)
        val content = CollectibleContent(id("01"), id("02"))
        val update = effect(id("22"), 9, 1, 1)
        val olderSameBlock = effect(id("33"), 9, 1, 1)
        val issuance = effect(id("44"), 2, 0, 1)
        val cursor = "fffffffffffffff6" + "22".repeat(32)
        val firstPage = ActivityPage(listOf(update), 1, cursor)
        val first = CollectibleContentHistory.read(content, anchor, null, firstPage)
        val older = ActivityPage(listOf(olderSameBlock, issuance), 1, null)
        assertEquals(listOf(update, olderSameBlock, issuance), CollectibleContentHistory.read(content, anchor, first, older).page.entries)
        assertThrows(IllegalStateException::class.java) { CollectibleContentHistory.read(content, anchor, first, older.copy(firstHeight = 2)) }
        assertThrows(IllegalStateException::class.java) { CollectibleContentHistory.read(content, anchor, first, older.copy(entries = listOf(update))) }
        assertThrows(IllegalStateException::class.java) { CollectibleContentHistory.read(content, anchor, null, firstPage.copy(next = "f".repeat(80))) }
        val titleOnlyTransfer = effect(id("55"), 8, 1, 0)
        assertThrows(IllegalStateException::class.java) {
            CollectibleContentHistory.read(content, anchor, null, ActivityPage(listOf(titleOnlyTransfer), 1, null))
        }
    }

    @Test
    fun keepsLocalReceiptTimeAcrossStatusUpdatesAndUsesTheWalletsLocalDay() {
        val firstSeen = Instant.parse("2026-11-28T17:00:00Z").toEpochMilli()
        val pending = Receipt("payment", Action.CKB, "", "100", "1", "network", "", "[]", 10, recordedAtMs = firstSeen)
        val confirmed = pending.merge(pending.copy(ckbConfirmed = true, recordedAtMs = firstSeen + 1000L))
        assertEquals(firstSeen, Receipt.read(confirmed.encode()).recordedAtMs)
        val noDate = confirmed.copy(id = "legacy", recordedAtMs = null)
        assertNull(Receipt.read(noDate.encode()).recordedAtMs)
        val entries = listOf(confirmed, pending.copy(id = "pending"), noDate).map { ActivityListItem.Local(it) }
        val sections = activitySections(entries, activityPlacements(entries, ZoneId.of("Asia/Shanghai"), emptyMap()))
        assertEquals(listOf(ActivitySection(true, null), ActivitySection(false, LocalDate.of(2026, 11, 29)), ActivitySection(false, null)),
            sections.keys.toList())
    }

    @Test
    fun matchesSimilarAssetNamesWithoutMergingIdentitiesAndRetainsKnownSentAssets() {
        fun id(hex: String) = "0x" + hex.repeat(32)
        val a = ActivityAsset(id("11"), "WKS", 6, false, JSONObject(), id("22"), title = "Workshop")
        val b = a.copy(id = id("33"), stemType = id("44"))
        assertEquals(listOf(a, b), matchActivityAssets(listOf(a, b, a), "workshop"))
        assertEquals(listOf(b), matchActivityAssets(listOf(a, b), b.stemType.removePrefix("0x").uppercase()))
        assertEquals(listOf(a), matchActivityAssets(listOf(a, b), a.id.uppercase()))
        val moved = Receipt(id("55"), Action.STEM_TOKEN_SEND, "", "0", "1", "network", "", "[]", 10,
            token = TokenTransfer(id("66"), "OLD", 6, "10", "0"))
        val native = ActivityAsset.previouslyUsed(moved).single()
        assertEquals(6, native.decimals)
        assertEquals(ActivityChain.STEM, native.fixedChain)
        assertTrue(native.receiptMatches(moved))
        assertFalse(a.copy(id = native.id).receiptMatches(moved))
        val fromSpace = moved.copy(action = Action.STEM_SPACE_PAYMENT, token = null,
            spaceAsset = JSONObject().put("kind", "capped").put("id", native.id).toString())
        assertTrue(native.receiptMatches(fromSpace))
    }

    @Test
    fun localNativeBatchCanBeFoundBySpecificTokenOrCollectible() {
        val token = ActivityAsset.unidentifiedStem("0x${"37".repeat(32)}", collectible = false)
        val collectible = ActivityAsset.unidentifiedStem("0x${"38".repeat(32)}", collectible = true)
        val batch = """{"recipients":[{"outputs":[{"kind":"collectible","id":"${collectible.id}","label":"Paper Fold"}]}],
            "token_change":[{"kind":"capped","id":"${token.id}","label":"ARCH","name":"Archive Credit","decimals":4}]}"""
        val receipt = Receipt("payment", Action.STEM_BATCH, "receiver", "130", "1", "devnet", "signed", "[]", 10, batch = batch)
        assertTrue(collectible.receiptMatches(receipt))
        assertTrue(token.receiptMatches(receipt))
        assertFalse(token.copy(collectible = true).receiptMatches(receipt))
        val historical = ActivityAsset.previouslyUsed(Receipt.read(receipt.encode()))
        assertEquals(collectible.id, matchActivityAssets(historical, "paper fold").single().id)
        val archived = matchActivityAssets(historical, "archive credit").single()
        assertEquals(token.id, archived.id)
        assertEquals("ARCH", archived.label)
        assertEquals(4, archived.decimals)
        assertFalse(archived.rawUnits)
    }

    @Test
    fun replacementReadWaitsForTheCancelledReadToReleaseItsScope() = runBlocking {
        val browser = ActivityHistory()
        val started = CompletableDeferred<Unit>()
        val cleanup = CompletableDeferred<Unit>()
        val chain = ActivityChain.STEM
        val key = false to chain
        val original = launch {
            browser.load({ _, _, _ ->
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { cleanup.await() }
                }
            }, false, chain)
        }
        started.await()
        original.cancel()
        val history = ChainHistory(chain, anchor, emptyList(), emptyMap())
        val replacement = launch { browser.load({ _, _, _ -> history }, false, chain) }
        yield()
        val beforeCleanup = browser.history[key]
        cleanup.complete(Unit)
        replacement.join()
        assertNull(beforeCleanup)
        assertEquals(history, browser.history[key])
        assertFalse(key in browser.loading)
    }
}
