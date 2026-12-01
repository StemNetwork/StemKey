package org.stem.wallet

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.awaitCancellation
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URI
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

class WalletActivityHistoryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val test get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun allAccountsShowsBothSidesOfAnIndexedTransferAndRetainsItsWalletReceipt() {
        val arguments = InstrumentationRegistry.getArguments()
        val ckbPort = arguments.getString("stemRecheckCkbPort")?.toIntOrNull()
        val stemPort = arguments.getString("stemRecheckStemPort")?.toIntOrNull()
        assumeTrue("Requires the loopback balance fixture", ckbPort != null && stemPort != null)
        val landscape = arguments.getString("stemLinkedActivityLandscape") == "true"
        val orientation = compose.runOnUiThread { compose.activity.requestedOrientation }
        val rpc = URI("http://10.0.2.2:$ckbPort")
        val assetFixture = arguments.getString("stemTransactionAssetFixture")
        val profile = (assetFixture?.let(::testPaymentAssetProfile) ?: testWalletProfile("Workshop devnet")).apply {
            getJSONObject("ckb").put("rpc", rpc.toString())
            getJSONObject("stem").put("host", "10.0.2.2").put("port", checkNotNull(stemPort))
        }
        val context = test.targetContext
        val directory = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "wallet-account-movements").toFile()
        val app = isolatedApplication(context, directory)
        val store = ViewModelStore()
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        val language = mutableStateOf("en")
        fun account(index: Int) = NativeWallet.json("account", JSONObject().put("profile", profile).put("account_index", index), phrase)
        fun body(outputs: List<JSONObject>, units: List<Long>, input: String? = null): JSONObject {
            val source = input?.let { JSONObject().put("previous_output", outPoint(it)).put("since", "0x0") }
            return JSONObject().put("version", "0x0").put("cell_deps", JSONArray()).put("header_deps", JSONArray())
                .put("inputs", JSONArray(listOfNotNull(source))).put("outputs", JSONArray(outputs))
                .put("outputs_data", JSONArray(units.map { "0x${leHex(it, 8)}${"00".repeat(8)}" })).put("witnesses", JSONArray())
        }
        fun hash(tx: JSONObject) = NativeWallet.run("ckb_transaction_hash", tx).toString()
        fun output(lock: JSONObject, shannons: Long) = JSONObject().put("lock", lock).put("type", JSONObject.NULL)
            .put("capacity", "0x${shannons.toString(16)}")
        fun entry(id: String, vararg touched: Pair<String, String>) = JSONObject().put("id", id)
            .put("cells", JSONArray(touched.map { (direction, index) -> JSONArray(listOf(direction, index)) }))
        try {
            if (landscape) {
                compose.runOnUiThread { compose.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                compose.waitUntil(15_000) { compose.activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
            }
            val token = Ledgers(profile).tokens.firstOrNull()
            val type = token?.l1Type ?: JSONObject().put("code_hash", testHash("67")).put("hash_type", "data").put("args", "0x")
            val typeId = NativeWallet.run("ckb_script_hash", type).toString()
            val first = account(0).getJSONObject("ckb_lock")
            val second = account(1)
            val secondLock = second.getJSONObject("ckb_lock")
            val origin = body(listOf(output(first, 25_000_000_000).put("type", type)), listOf(1000))
            val originId = hash(origin)
            val payment = body(listOf(output(first, 11_999_900_000).put("type", type), output(secondLock, 13_000_000_000).put("type", type)),
                listOf(350, 650), originId)
            val paymentId = hash(payment)
            val accounts = JSONObject()
                .put(first.getString("args"), JSONArray(listOf(entry(paymentId, "input" to "0x0", "output" to "0x0"))))
                .put(secondLock.getString("args"), JSONArray(listOf(entry(paymentId, "output" to "0x1"))))
            val transactions = JSONObject().put(originId, origin).put(paymentId, payment)
            fixtureRpc(rpc, "test_activity_feed", JSONArray(listOf(JSONObject().put("accounts", accounts).put("transactions", transactions))))
            val receipt = Receipt(paymentId, Action.CKB, second.getString("ckb"), "13000000000", "100000",
                "${testHash("01")}/${testHash("04")}", "", "[]", 220, submitted = true, accepted = true, ckbConfirmed = true,
                recordedAtMs = 1_795_651_200_000L)
            val archived = token?.let {
                receipt.copy(id = testHash("94"), accountIndex = 1, recipient = account(0).getString("ckb"),
                    token = TokenTransfer(it.id, it.symbol, it.decimals, "125", "0"), recordedAtMs = 1_795_564_800_000L)
            }
            WalletFiles(app).apply {
                create(phrase, PASSWORD)
                profile(profile)
                accounts(WalletAccounts.initial.add("Savings").select(0))
                receipts(listOfNotNull(receipt, archived))
            }
            val model = compose.runOnUiThread {
                edgeToEdge(dark = false)
                testWalletModel(app, store).also(WalletModel::start)
            }
            compose.setContent { Localized(language.value, dark = language.value != "en") { Wallet(model) } }
            field("Password", PASSWORD)
            click("Unlock")
            compose.waitUntil(15_000) { compose.runOnUiThread { model.unlocked && !model.busy } }
            compose.onNodeWithTag("wallet-tab-activity").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithTag("activity-search-panel").assertDoesNotExist()
            compose.onNodeWithTag("activity-filter-ckb").assertDoesNotExist()
            compose.onNodeWithTag("activity-direction-any").assertDoesNotExist()
            compose.onNodeWithTag("activity-search-toggle").assertTextContains("Search & filters")
            val indexedTag = "chain-CKB-$paymentId"
            val sendingAsset = "activity-type-0-$typeId"
            val receivingAsset = "activity-type-1-$typeId"
            compose.chooseActivityFilter("activity-filter-ckb")
            compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("activity-recheck-account") and isEnabled()).fetchSemanticsNodes().size == 1 }
            if (!landscape) capture("browse-light-en", "stemActivityFilterScreens")
            compose.onNodeWithTag("receipt-$paymentId").assertDoesNotExist()
            compose.onNodeWithTag(indexedTag).assertTextContains("-130.001 CKB").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText("Net capacity").assertIsDisplayed()
            compose.onNode(hasText("-130.001 CKB") and hasAnyAncestor(hasTestTag("activity-net-change"))).assertIsDisplayed()
            compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag(sendingAsset)).fetchSemanticsNodes().size == 1 }
            if (!landscape) capture("single-account-chain-light-en", "stemActivityAccountChangesScreens")
            compose.onNodeWithText("View wallet receipt").assertIsDisplayed()
            click("View wallet receipt")
            assertEquals(paymentId, compose.runOnUiThread { model.displayedReceipt()?.id })
            compose.onNodeWithText("Payment amount").assertIsDisplayed()
            compose.onNodeWithText("Network fee").assertIsDisplayed()
            if (landscape) {
                compose.onNodeWithTag("activity-two-pane").assertIsDisplayed()
                val returnToChain = hasText("On-chain activity") and hasClickAction() and hasAnyAncestor(hasTestTag("activity-detail-pane"))
                compose.onNode(returnToChain).assertIsDisplayed()
                compose.onNodeWithTag(indexedTag).assertIsSelected()
                capture("single-account-wallet-receipt-wide-en", "stemActivityAccountChangesScreens", landscape = true)
                compose.onNode(returnToChain).performSemanticsAction(SemanticsActions.OnClick)
                compose.onNodeWithTag(indexedTag).assertIsSelected()
                assertNull(compose.runOnUiThread { model.displayedReceipt() })
                compose.onNodeWithText("Checking assets in this transaction…").assertDoesNotExist()
                return
            }
            compose.onNodeWithContentDescription("Back to On-chain activity").assertIsDisplayed()
            capture("single-account-wallet-receipt-light-en", "stemActivityAccountChangesScreens")
            compose.navigateUp("On-chain activity", scroll = true)
            compose.onNodeWithText("View wallet receipt").assertIsDisplayed()
            compose.onNodeWithText("Checking assets in this transaction…").assertDoesNotExist()
            compose.onNodeWithText("-130.001 CKB").performScrollTo().assertIsDisplayed()
            compose.navigateUp("Activity", scroll = true)
            compose.chooseActivityFilter("activity-scope-all")
            compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag(indexedTag)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("receipt-$paymentId").assertDoesNotExist()
            compose.onNodeWithTag("activity-search-toggle").assertTextContains("CKB · All accounts", substring = true)
            compose.runOnUiThread { language.value = "zh-Hans"; edgeToEdge() }
            compose.setActivityFiltersVisible(true)
            capture("filters-dark-zh", "stemActivityFilterScreens")
            compose.setActivityFiltersVisible(false)
            compose.runOnUiThread { language.value = "en"; edgeToEdge(dark = false) }
            compose.onNodeWithTag(indexedTag).assertTextContains("-0.001 CKB").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText("Across your accounts").assertIsDisplayed()
            compose.onNodeWithText("Combined net capacity").assertIsDisplayed()
            compose.onNodeWithText("Account changes").assertIsDisplayed()
            compose.onNode(hasText("Account 1") and hasAnyAncestor(hasTestTag("activity-account-change-0"))).assertIsDisplayed()
            compose.onNodeWithText("-130.001 CKB").assertIsDisplayed()
            compose.onNodeWithText("+130 CKB").assertIsDisplayed()
            compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag(receivingAsset)).fetchSemanticsNodes().size == 1 }
            val sent = if (token != null) "-6.5 TKN" else "Unknown asset · 1 input · 1 output Cells"
            val received = if (token != null) "+6.5 TKN" else "Unknown asset · 0 input · 1 output Cells"
            compose.onNode(hasText(sent) and hasAnyAncestor(hasTestTag(sendingAsset))).performScrollTo().assertIsDisplayed()
            compose.onNode(hasText(received) and hasAnyAncestor(hasTestTag(receivingAsset))).performScrollTo().assertIsDisplayed()
            capture("account-changes-light-en", "stemActivityAccountChangesScreens")
            compose.onNodeWithText("View wallet receipt").performScrollTo()
            capture("wallet-receipt-entry-light-en", "stemActivityAccountChangesScreens")
            click("View wallet receipt")
            assertEquals(paymentId, compose.runOnUiThread { model.displayedReceipt()?.id })
            val back = compose.onNodeWithTag("wallet-up-link").assertTextContains("On-chain activity")
            assertEquals("Back", back.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
            back.performSemanticsAction(SemanticsActions.OnClick)
            assertNull(compose.runOnUiThread { model.displayedReceipt() })
            compose.onNodeWithText("View wallet receipt").assertIsDisplayed()
            compose.onNodeWithText("Account changes").performScrollTo().assertIsDisplayed()
            compose.runOnUiThread {
                language.value = "zh-Hans"
                edgeToEdge()
            }
            compose.onNodeWithText("各账户净变动").assertIsDisplayed()
            compose.onNodeWithText("涉及多个账户").assertIsDisplayed()
            compose.onNodeWithText("合计净容量变化").assertIsDisplayed()
            compose.onNodeWithContentDescription("返回交易动态").assertIsDisplayed()
            compose.onNode(hasText("账户 1") and hasAnyAncestor(hasTestTag("activity-account-change-0"))).assertIsDisplayed()
            compose.onNodeWithText("-130.001 CKB").assertIsDisplayed()
            capture("account-changes-dark-zh", "stemActivityAccountChangesScreens")
            if (token != null) {
                compose.runOnUiThread { language.value = "en"; edgeToEdge(dark = false) }
                val sourceAsset = hasText(sent) and hasClickAction() and hasAnyAncestor(hasTestTag(sendingAsset))
                compose.onNode(sourceAsset).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
                compose.onNodeWithTag("activity-type-history-0-$typeId").performScrollTo()
                    .performSemanticsAction(SemanticsActions.OnClick)
                val assetTimeline = compose.onNodeWithTag("wallet-activity")
                val archivedId = checkNotNull(archived).id
                val archivedTag = "receipt-$archivedId"
                compose.waitUntil(15_000) { runCatching { assetTimeline.performScrollToNode(hasTestTag(indexedTag)) }.isSuccess }
                assetTimeline.performScrollToNode(hasTestTag("activity-search-toggle"))
                compose.onNodeWithTag("activity-search-toggle").assertTextContains("CKB · All accounts", substring = true)
                compose.onNodeWithText("TKN activity").assertIsDisplayed()
                assetTimeline.performScrollToNode(hasTestTag(archivedTag))
                compose.onNodeWithTag(archivedTag).assertTextContains("1.25 TKN").assertTextContains("Savings")
                capture("linked-asset-history-light-en", "stemActivityAccountChangesScreens")
                compose.onNodeWithTag(archivedTag).performSemanticsAction(SemanticsActions.OnClick)
                compose.onNodeWithText(archivedId).performScrollTo().assertIsDisplayed()
                compose.navigateUp("Activity", scroll = true)
                compose.onNodeWithTag(archivedTag).assertIsDisplayed()
                assetTimeline.performScrollToNode(hasTestTag(indexedTag))
                compose.onNodeWithTag(indexedTag).performSemanticsAction(SemanticsActions.OnClick)
                click("View wallet receipt")
                compose.onNodeWithContentDescription("Back to On-chain activity").assertIsDisplayed()
                compose.runOnUiThread { language.value = "zh-Hans"; edgeToEdge() }
                capture("linked-indexed-receipt-dark-zh", "stemActivityAccountChangesScreens")
                compose.runOnUiThread { language.value = "en"; edgeToEdge(dark = false) }
                compose.navigateUp("On-chain activity", scroll = true)
                compose.onNodeWithText("View wallet receipt").assertIsDisplayed()
                compose.navigateUp("Activity", scroll = true)
                assetTimeline.performScrollToNode(hasTestTag("wallet-up-link"))
                compose.navigateUp("Transaction")
                compose.onNodeWithTag("activity-type-history-0-$typeId").assertIsDisplayed()
                compose.onNodeWithContentDescription("Back to Activity").assertIsDisplayed()
                compose.navigateUp("Activity", scroll = true)
                val timeline = compose.onNodeWithTag("wallet-activity")
                compose.setActivityFiltersVisible(true)
                timeline.performScrollToNode(hasTestTag("wallet-field:Find activity"))
                field("Find activity", token.symbol)
                val option = "activity-asset-option-${token.id}"
                timeline.performScrollToNode(hasTestTag(option))
                compose.onNodeWithTag(option).performSemanticsAction(SemanticsActions.OnClick)
                compose.waitUntil(15_000) { runCatching { timeline.performScrollToNode(hasTestTag(indexedTag)) }.isSuccess }
                compose.onNodeWithTag(indexedTag).performSemanticsAction(SemanticsActions.OnClick)
                val typed = hasAnyAncestor(hasTestTag("activity-net-change")) and hasText("0 TKN")
                val capacity = hasAnyAncestor(hasTestTag("activity-net-capacity")) and hasText("-0.001 CKB")
                compose.onNode(typed).assertIsDisplayed()
                compose.waitUntil(15_000) { compose.onAllNodes(capacity).fetchSemanticsNodes().size == 1 }
                compose.onNode(capacity).assertIsDisplayed()
                compose.onNodeWithTag(sendingAsset).assertDoesNotExist()
                compose.onNodeWithTag(receivingAsset).assertDoesNotExist()
                capture("account-asset-capacity-light-en", "stemActivityAccountChangesScreens")
                compose.onNodeWithText(typeId).performScrollTo().assertIsDisplayed()
            }
        } finally {
            compose.runOnUiThread { store.clear() }
            fixtureRpc(rpc, "test_activity_feed", JSONArray(listOf(JSONObject.NULL)))
            phrase.fill(0)
            directory.deleteRecursively()
            if (landscape) compose.runOnUiThread { compose.activity.requestedOrientation = orientation }
        }
    }

    @Test
    fun rechecksAccountBalancesWithActivityAndKeepsLastValidSnapshots() {
        val arguments = InstrumentationRegistry.getArguments()
        val ckbPort = arguments.getString("stemRecheckCkbPort")?.toIntOrNull()
        assumeTrue("Requires the account recheck loopback fixture", ckbPort != null)
        val fixtureHost = arguments.getString("stemRecheckHost") ?: "127.0.0.1"
        val rpc = URI("http://$fixtureHost:${checkNotNull(ckbPort)}")
        val stemPort = checkNotNull(arguments.getString("stemRecheckStemPort")?.toIntOrNull())
        val profile = testWalletProfile("Workshop devnet").apply {
            getJSONObject("ckb").put("rpc", rpc.toString())
            getJSONObject("stem").put("host", fixtureHost).put("port", stemPort)
        }
        val root = kotlin.io.path.createTempDirectory(test.targetContext.cacheDir.toPath(), "wallet-account-recheck").toFile()
        val app = isolatedApplication(test.targetContext, root)
        val store = ViewModelStore()
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        val owner = NativeWallet.json("account", profile, phrase)
        val wallet = WalletFiles(app)
        val saved = Receipt(testHash("73"), Action.CKB, owner.getString("ckb"), "5000000000", "100000",
            "${testHash("01")}/${testHash("04")}", "", "[]", 220, submitted = true, accepted = true, ckbConfirmed = true,
            recordedAtMs = 1_795_737_600_000)
        val watched = WatchAccount.create("Read-only workshop", RecipientChain.CKB, owner.getString("ckb"), profile)
        try {
            setAccountFixture(rpc, 0, 0)
            wallet.create(phrase, PASSWORD)
            wallet.profile(profile)
            wallet.accounts(WalletAccounts.initial.rename(0, "Workshop"))
            wallet.receipts(listOf(saved))
            wallet.watchedAccounts(listOf(watched))
            val model = compose.runOnUiThread {
                edgeToEdge()
                testWalletModel(app, store).also(WalletModel::start)
            }
            val language = mutableStateOf("zh-Hans")
            compose.setContent { Localized(language.value) { Wallet(model) } }
            field("密码", PASSWORD)
            click("解锁")
            compose.waitUntil(15_000) { compose.runOnUiThread { !model.busy && model.ckbBalance != null && model.stemBalance != null } }
            val before = compose.runOnUiThread { checkNotNull(model.ckbBalance) to checkNotNull(model.stemBalance) }
            val scope = compose.runOnUiThread { model.paymentDraftScope(RecipientChain.CKB) }
            val draft = PaymentDraft(recipient = owner.getString("ckb"), amount = DecimalInput("123.45"))
            compose.runOnUiThread { model.savePaymentDraft(scope, draft) }
            compose.onNodeWithTag("wallet-tab-activity").performSemanticsAction(SemanticsActions.OnClick)
            compose.chooseActivityFilter("activity-filter-ckb")
            fun expectNode(tag: String) = compose.waitUntil(15_000) {
                compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
            }
            fun expectStatus(message: String) = compose.waitUntil(15_000) {
                compose.onAllNodes(hasTestTag("activity-account-recheck-status") and hasText(message)).fetchSemanticsNodes().isNotEmpty()
            }
            fun recheck() = compose.onNodeWithTag("activity-recheck-account").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
            val olderId = "chain-CKB-${testHash("74")}"
            val freshId = "chain-CKB-${testHash("75")}"
            expectNode(olderId)
            setAccountFixture(rpc, 25, 30)
            recheck()
            expectStatus("余额和交易动态已检查。")
            expectNode(freshId)
            compose.onNodeWithTag("receipt-${saved.id}").assertIsDisplayed()
            capture("account-recheck-zh", "stemAccountRecheckScreens")
            val latest = compose.runOnUiThread { checkNotNull(model.ckbBalance) to checkNotNull(model.stemBalance) }
            assertEquals(before.first.height to before.second.height, latest.first.height to latest.second.height)
            assertEquals(before.first.shannons.toBigInteger() + BigInteger("2500000000"), latest.first.shannons.toBigInteger())
            assertEquals(before.second.shannons.toBigInteger() + BigInteger("3000000000"), latest.second.shannons.toBigInteger())

            setAccountFixture(rpc, 900, 30, "older")
            compose.runOnUiThread { language.value = "en" }
            recheck()
            expectStatus("Some account data could not be rechecked. Showing the last known data.")
            expectNode(freshId)
            compose.onNodeWithTag("chain-CKB-${testHash("76")}").assertDoesNotExist()
            compose.onNodeWithTag("receipt-${saved.id}").assertIsDisplayed()
            assertEquals(latest.first, compose.runOnUiThread { model.ckbBalance })
            assertEquals(saved, wallet.receipts().single())
            assertEquals(draft, compose.runOnUiThread { model.paymentDraft(scope)?.form })
            capture("account-stale-en", "stemAccountRecheckScreens")

            setAccountFixture(rpc, 25, 30)
            compose.runOnUiThread { model.openWatchedAccount(watched.key) }
            expectNode("read-only-wallet")
            compose.waitUntil(15_000) { compose.onAllNodes(hasText("Block 220")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("wallet-tab-activity").performSemanticsAction(SemanticsActions.OnClick)
            expectNode(freshId)
            recheck()
            expectStatus("Balance and activity rechecked.")
            setAccountFixture(rpc, 900, 30, "older")
            recheck()
            expectStatus("Couldn’t recheck this account. Showing the last known data.")
            expectNode(freshId)
            compose.onNodeWithTag("chain-CKB-${testHash("76")}").assertDoesNotExist()
            capture("account-watch-stale-en", "stemAccountRecheckScreens")
            compose.onNodeWithTag("wallet-tab-assets").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText("Block 220").assertIsDisplayed()

            setAccountFixture(rpc, 0, 0, "unavailable")
            compose.onNodeWithTag("wallet-tab-activity").performSemanticsAction(SemanticsActions.OnClick)
            recheck()
            expectStatus("Couldn’t recheck this account. Showing the last known data.")
            expectNode(freshId)
            compose.onNodeWithTag("wallet-tab-assets").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText("Block 220").assertIsDisplayed()
        } finally {
            compose.runOnUiThread { store.clear() }
            setAccountFixture(rpc, 0, 0)
            phrase.fill(0)
            root.deleteRecursively()
        }
    }

    private fun setAccountFixture(rpc: URI, ckb: Int, stem: Int, state: String = "ready") {
        fixtureRpc(rpc, "test_account_recheck", JSONArray(listOf(ckb, stem, state)))
    }

    private fun fixtureRpc(rpc: URI, method: String, params: JSONArray) {
        val request = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method).put("params", params)
        val connection = rpc.toURL().openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 4_000
            connection.readTimeout = 4_000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.outputStream.use { it.write(request.toString().toByteArray()) }
            check(JSONObject(connection.inputStream.bufferedReader().use { it.readText() }).getBoolean("result"))
        } finally {
            connection.disconnect()
        }
    }

    @Test
    fun allAccountsGroupsAndOpensStoredReceiptsWithLocalizedDates() {
        val context = test.targetContext
        val directory = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "wallet-history").toFile()
        val app = isolatedApplication(context, directory)
        val store = ViewModelStore()
        val profile = testWalletProfile("Nervos · Stem")
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        val network = "${testHash("01")}/${testHash("04")}"
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val older = today.minusDays(6)
        fun time(day: LocalDate) = day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        fun receipt(byte: String, account: Int, date: Long?, confirmed: Boolean) =
            Receipt(testHash(byte), Action.CKB, "synthetic-fixture-recipient", "12550000000", "100000",
                network, if (confirmed) "" else "synthetic-fixture-transaction", "[]", 1, submitted = true,
                accepted = true, ckbConfirmed = confirmed, accountIndex = account, recordedAtMs = date)

        val pending = receipt("41", 0, time(today.minusDays(1)), false)
        val confirmed = receipt("42", 0, time(today), true)
        val otherPending = receipt("43", 1, time(today), false)
        val otherConfirmed = receipt("44", 1, time(older), true)
        val legacy = receipt("45", 0, null, true)
        try {
            WalletFiles(app).apply {
                create(phrase, PASSWORD)
                profile(profile)
                accounts(WalletAccounts.initial.rename(0, "日常").add("储蓄").select(0))
                receipts(listOf(otherPending, pending, confirmed, otherConfirmed, legacy))
            }
            val model = compose.runOnUiThread {
                edgeToEdge()
                testWalletModel(app, store)
            }
            val language = mutableStateOf("zh-Hans")
            compose.setContent { Localized(language.value) { Wallet(model) } }
            field("密码", PASSWORD)
            click("解锁")
            compose.waitUntil(15_000) { compose.runOnUiThread { model.unlocked && !model.busy } }
            compose.onNodeWithTag("wallet-tab-activity").performSemanticsAction(SemanticsActions.OnClick)
            val timeline = compose.onNodeWithTag("wallet-activity")
            compose.onNodeWithText("待处理交易").assertIsDisplayed()
            compose.onNodeWithText("今天").assertIsDisplayed()
            compose.onNodeWithTag("receipt-${otherPending.id}").assertDoesNotExist()
            timeline.performScrollToNode(hasText("日期未知"))
            compose.onNodeWithText("日期未知").assertIsDisplayed()
            compose.chooseActivityFilter("activity-scope-all")
            compose.onNodeWithTag("receipt-${otherPending.id}").assertTextContains("储蓄")
            capture("timeline-zh")
            val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
            val chineseDate = date.withLocale(Locale.forLanguageTag("zh-Hans")).format(older)
            timeline.performScrollToNode(hasText(chineseDate))
            compose.onNodeWithText(chineseDate).assertIsDisplayed()
            timeline.performScrollToNode(hasTestTag("receipt-${otherPending.id}"))
            compose.onNodeWithTag("receipt-${otherPending.id}").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText("储蓄").assertIsDisplayed()
            compose.onNodeWithText("重试同一笔交易").assertDoesNotExist()
            assertNull(compose.runOnUiThread { model.receipt(otherPending.id) })
            assertEquals(otherPending.id, compose.runOnUiThread { model.displayedReceipt()?.id })
            assertEquals(0, compose.runOnUiThread { model.accounts.selectedIndex })
            compose.onNodeWithText(otherPending.id).performScrollTo().assertIsDisplayed()
            click("返回")
            compose.runOnUiThread { language.value = "en" }
            timeline.performScrollToNode(hasText("Pending transactions"))
            compose.onNodeWithText("Pending transactions").assertIsDisplayed()
            capture("timeline-en")
            val englishDate = date.withLocale(Locale.ENGLISH).format(older)
            timeline.performScrollToNode(hasText(englishDate))
            compose.onNodeWithText(englishDate).assertIsDisplayed()
        } finally {
            compose.runOnUiThread { store.clear() }
            phrase.fill(0)
            directory.deleteRecursively()
        }
    }

    @Test
    fun transactionSearchCanPauseAndFindAnOlderCanonicalId() {
        val state = ActivityBrowser()
        val olderLoads = AtomicInteger()
        val subject = ActivitySubject(0, "日常", JSONObject())
        val chain = ActivityChain.CKB
        val requested = testHash("aa")
        val yesterday = LocalDate.now().minusDays(1).atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        fun transaction(id: String, height: Long) = ActivityEffect(id, height,
            if (id == requested) yesterday else System.currentTimeMillis(), BigInteger.ZERO, BigInteger.valueOf(12550000000), false, true)
        var opened: IndexedActivity? = null
        compose.runOnUiThread { edgeToEdge() }
        compose.setContent {
            Localized("zh-Hans") {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    AccountActivity(state, Modifier.fillMaxSize().safeDrawingPadding(), rememberLazyListState(),
                        connected = true, multipleAccounts = false,
                        local = emptyList(), fixedChain = chain,
                        loader = { _, _, previous, _ ->
                            if (previous == null) ChainHistory(chain, ActivityAnchor(20), listOf(subject),
                                mapOf(0 to ActivityPage(listOf(transaction(testHash("bb"), 19)), 1, "next")))
                            else {
                                if (olderLoads.incrementAndGet() == 1) awaitCancellation()
                                previous.advance(mapOf(0 to ActivityPage(listOf(transaction(requested, 8)), 1, "another-page")))
                            }
                        }, openIndexed = { opened = it })
                }
            }
        }
        compose.onNodeWithTag("chain-CKB-${testHash("bb")}").assertIsDisplayed()
        compose.setActivityFiltersVisible(true)
        field("查找交易", requested + "x".repeat(160))
        compose.onNodeWithText("请输入不超过 160 个字符。").assertIsDisplayed()
        compose.onNodeWithTag("activity-search-transaction").assertDoesNotExist()
        assertEquals(0, olderLoads.get())
        field("查找交易", requested.removePrefix("0x").uppercase(Locale.ROOT))
        compose.onNodeWithTag("activity-search-transaction").assertIsDisplayed()
        assertNull(compose.runOnUiThread { state.transactionId })
        assertEquals(0, olderLoads.get())
        compose.onNodeWithTag("activity-search-transaction").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitUntil(10_000) { olderLoads.get() == 1 }
        click("暂停搜索")
        compose.onNodeWithText("搜索已暂停，仍有更早的区块可查。").assertIsDisplayed()
        capture("search-paused-zh")
        click("继续搜索")
        compose.waitUntil(10_000) { compose.runOnUiThread { state.generalHistory.history[false to chain]?.rows()?.any { it.effect.id == requested } == true } }
        val match = compose.onNodeWithTag("chain-CKB-$requested")
        match.assertIsDisplayed().assertTextContains("+125.5 CKB")
        compose.onNodeWithText("昨天").assertIsDisplayed()
        assertEquals(2, olderLoads.get())
        capture("older-match-zh")
        capture("transaction-filter-dark-zh", "stemUnifiedActivityScreens")
        compose.setActivityFiltersVisible(true)
        field("查找交易", testHash("bb"))
        compose.setActivityFiltersVisible(false)
        assertEquals(requested, compose.runOnUiThread { state.transactionId })
        match.performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(requested, opened?.effect?.id)
        compose.onNodeWithTag("activity-clear-transaction").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag("chain-CKB-${testHash("bb")}").assertIsDisplayed()
    }

    @Test
    fun directionAloneFindsAllOlderOutgoingPagesAndCanPause() {
        val state = ActivityBrowser()
        val olderLoads = AtomicInteger()
        val subject = ActivitySubject(0, "Workshop", JSONObject())
        val chain = ActivityChain.CKB
        val incoming = testHash("ba")
        val recentSent = testHash("bb")
        val oldestSent = testHash("bc")
        val clock = System.currentTimeMillis()
        fun transaction(id: String, height: Long, outgoing: Boolean) = ActivityEffect(id, height, clock,
            if (outgoing) BigInteger("12300000000") else BigInteger.ZERO,
            if (outgoing) BigInteger.ZERO else BigInteger("10000000000"), outgoing, !outgoing)
        compose.runOnUiThread { edgeToEdge(dark = false) }
        compose.setContent {
            Localized("en", dark = false) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    AccountActivity(state, Modifier.fillMaxSize().safeDrawingPadding(), rememberLazyListState(),
                        connected = true, multipleAccounts = false, local = emptyList(), fixedChain = chain,
                        loader = { _, _, previous, _ ->
                            if (previous == null) ChainHistory(chain, ActivityAnchor(20), listOf(subject),
                                mapOf(0 to ActivityPage(listOf(transaction(incoming, 19, false)), 1, "page-one")))
                            else when (olderLoads.incrementAndGet()) {
                                1 -> awaitCancellation()
                                2 -> previous.advance(mapOf(0 to ActivityPage(listOf(transaction(recentSent, 10, true)), 1, "page-two")))
                                3 -> previous.advance(mapOf(0 to ActivityPage(listOf(transaction(oldestSent, 4, true)), 1, null)))
                                else -> error("The finished direction search read past the final page")
                            }
                        }, openIndexed = {})
                }
            }
        }
        compose.onNodeWithTag("chain-CKB-$incoming").assertIsDisplayed()
        compose.chooseActivityFilter("activity-direction-out")
        compose.waitUntil(10_000) { olderLoads.get() == 1 }
        click("Pause search")
        compose.onNodeWithText("No matches in the loaded blocks.").assertIsDisplayed()
        capture("direction-paused-en", "stemHistoryContinuationScreens")
        click("Resume search")
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("chain-CKB-$oldestSent")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("chain-CKB-$recentSent").assertTextContains("-123 CKB")
        compose.onNodeWithTag("chain-CKB-$oldestSent").assertTextContains("-123 CKB")
        compose.onNodeWithTag("chain-CKB-$incoming").assertDoesNotExist()
        assertEquals(3, olderLoads.get())
        capture("direction-complete-en", "stemHistoryContinuationScreens")
        compose.chooseActivityFilter("activity-direction-in")
        compose.onNodeWithTag("chain-CKB-$incoming").assertIsDisplayed()
        compose.onNodeWithTag("chain-CKB-$oldestSent").assertDoesNotExist()
        assertEquals(3, olderLoads.get())
    }

    @Test
    fun retriesOnlyTheFailedOlderPageAndKeepsUnresolvedDirectionsVisible() {
        val state = ActivityBrowser()
        val language = mutableStateOf("en")
        val ckbHeads = AtomicInteger()
        val stemHeads = AtomicInteger()
        val attempts = mutableListOf<String?>()
        val subject = ActivitySubject(0, "Workshop", JSONObject())
        val unknownId = testHash("d1")
        val cachedId = testHash("d2")
        val finalId = testHash("d3")
        val incomingId = testHash("d4")
        val now = System.currentTimeMillis()
        val unknown = ActivityEffect(unknownId, 19, now, null, BigInteger("10000000000"), true, true)
        val outgoing = ActivityEffect(cachedId, 12, now, BigInteger("12300000000"), BigInteger.ZERO, true, false)
        val incoming = ActivityEffect(incomingId, 20, now, BigInteger.ZERO, BigInteger("9600000000"), false, true)
        compose.runOnUiThread { edgeToEdge(dark = false) }
        compose.setContent {
            Localized(language.value, dark = language.value != "en") {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    AccountActivity(state, Modifier.fillMaxSize().safeDrawingPadding(), rememberLazyListState(),
                        connected = true, multipleAccounts = false, local = emptyList(),
                        loader = { chain, _, previous, _ ->
                            if (previous == null) {
                                val rows = if (chain == ActivityChain.CKB) {
                                    ckbHeads.incrementAndGet()
                                    ActivityPage(listOf(unknown), 1, "newest")
                                } else {
                                    stemHeads.incrementAndGet()
                                    ActivityPage(listOf(incoming), 1, null)
                                }
                                ChainHistory(chain, ActivityAnchor(21), listOf(subject), mapOf(0 to rows))
                            } else {
                                check(chain == ActivityChain.CKB)
                                attempts.add(previous.pages.getValue(0).next)
                                when (attempts.size) {
                                    1 -> previous.advance(mapOf(0 to ActivityPage(listOf(outgoing), 1, "middle")))
                                    2 -> error("Activity is temporarily unavailable.")
                                    3 -> {
                                        val earliest = outgoing.copy(id = finalId, height = 8, spent = BigInteger("9400000000"))
                                        previous.advance(mapOf(0 to ActivityPage(listOf(earliest), 1, null)))
                                    }
                                    else -> error("Read past the last page")
                                }
                            }
                        }, openIndexed = {})
                }
            }
        }
        compose.chooseActivityFilter("activity-direction-out")
        val retry = compose.onNodeWithTag("activity-retry-ckb")
        retry.assertIsDisplayed().assertTextContains("Retry older CKB activity")
        compose.onNodeWithText("Showing the last loaded activity.").assertIsDisplayed()
        compose.onNodeWithText("Transactions with an unknown direction are included.").assertIsDisplayed()
        compose.onNodeWithTag("chain-CKB-$unknownId").assertTextContains("Amount unavailable")
        compose.onNodeWithTag("chain-CKB-$cachedId").assertTextContains("-123 CKB")
        capture("older-page-failed-light-en", "stemActivityRetryScreens")
        compose.runOnUiThread {
            language.value = "zh-Hans"
            edgeToEdge()
        }
        retry.assertTextContains("重试查询更早的 CKB 交易").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag("chain-CKB-$finalId").assertIsDisplayed().assertTextContains("-94 CKB")
        compose.onNodeWithTag("chain-CKB-$cachedId").assertIsDisplayed()
        compose.onNodeWithText("结果中保留了收发方向尚未确定的交易。").assertIsDisplayed()
        retry.assertDoesNotExist()
        capture("older-page-recovered-dark-zh", "stemActivityRetryScreens")
        assertEquals(listOf("newest", "middle", "middle"), compose.runOnUiThread { attempts.toList() })
        assertEquals(1, ckbHeads.get())
        assertEquals(1, stemHeads.get())
        compose.runOnUiThread { language.value = "en" }
        compose.chooseActivityFilter("activity-direction-in")
        compose.onNodeWithTag("chain-CKB-$unknownId").assertIsDisplayed()
        compose.onNodeWithTag("chain-STEM-$incomingId").assertIsDisplayed()
        compose.onNodeWithTag("chain-CKB-$cachedId").assertDoesNotExist()
    }

    @Test
    fun findsAssetsFromArchivedBatchesOnlyWithinTheSelectedAccountScope() {
        val arguments = InstrumentationRegistry.getArguments()
        val ckbPort = arguments.getString("stemRecheckCkbPort")?.toIntOrNull()
        val stemPort = arguments.getString("stemRecheckStemPort")?.toIntOrNull()
        assumeTrue("Requires the loopback balance fixture", ckbPort != null && stemPort != null)
        val profile = testWalletProfile("Workshop devnet").apply {
            getJSONObject("ckb").put("rpc", "http://10.0.2.2:$ckbPort")
            getJSONObject("stem").put("host", "10.0.2.2").put("port", checkNotNull(stemPort))
        }
        val context = test.targetContext
        val directory = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "wallet-archived-assets").toFile()
        val app = isolatedApplication(context, directory)
        val store = ViewModelStore()
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        val archivedToken = testHash("b7")
        val archivedCollectible = testHash("b8")
        fun receipt(index: Int, output: JSONObject): Receipt {
            val capacity = "14200000000"
            val recipient = NativeWallet.json("account", JSONObject().put("profile", profile).put("account_index", 2), phrase)
                .getString("stem")
            val row = JSONObject().put("recipient", recipient).put("capacity", capacity)
                .put("outputs", JSONArray(listOf(output.put("capacity", capacity))))
            val batch = JSONObject().put("recipients", JSONArray(listOf(row))).put("token_change", JSONArray())
            return Receipt(if (index == 0) testHash("b9") else testHash("ba"), Action.STEM_BATCH, recipient, capacity, "100000",
                "${testHash("01")}/${testHash("04")}", "", "[]", 20, submitted = true, accepted = true, certified = 21,
                batch = batch.toString(), accountIndex = index, recordedAtMs = System.currentTimeMillis())
        }
        val token = receipt(0, JSONObject().put("id", archivedToken).put("kind", "capped").put("label", "ARCH")
            .put("name", "Archive Credit").put("symbol", "ARCH").put("amount", "12500").put("decimals", 4))
        val collectible = receipt(1, JSONObject().put("id", archivedCollectible).put("kind", "collectible").put("label", "Archive Fold"))
        lateinit var hideKeyboard: () -> Unit
        try {
            WalletFiles(app).apply {
                create(phrase, PASSWORD)
                profile(profile)
                accounts(WalletAccounts.initial.add("Savings").select(0))
                receipts(listOf(token, collectible))
            }
            val model = compose.runOnUiThread {
                edgeToEdge()
                testWalletModel(app, store).also(WalletModel::start)
            }
            compose.setContent {
                Localized("zh-Hans") {
                    val keyboard = LocalSoftwareKeyboardController.current
                    SideEffect { hideKeyboard = { keyboard?.hide() } }
                    Wallet(model)
                }
            }
            field("密码", PASSWORD)
            click("解锁")
            compose.waitUntil(15_000) { compose.runOnUiThread { model.unlocked && !model.busy } }
            compose.onNodeWithTag("wallet-tab-activity").performSemanticsAction(SemanticsActions.OnClick)
            compose.setActivityFiltersVisible(true)
            field("查找交易", "archive")
            compose.runOnUiThread { hideKeyboard() }
            compose.onNodeWithTag("activity-asset-option-$archivedToken").assertTextContains("Archive Credit · ARCH")
            compose.onNodeWithTag("activity-asset-option-$archivedCollectible").assertDoesNotExist()
            compose.chooseActivityFilter("activity-scope-all", keepOpen = true)
            val timeline = compose.onNodeWithTag("wallet-activity")
            timeline.performScrollToNode(hasTestTag("activity-asset-option-$archivedCollectible"))
            compose.onNodeWithTag("activity-asset-option-$archivedCollectible").assertTextContains("Archive Fold")
            capture("archived-assets-zh", "stemHistoryContinuationScreens")
            capture("wallet-search-dark-zh", "stemUnifiedActivityScreens")
            compose.onNodeWithTag("activity-asset-option-$archivedToken").performSemanticsAction(SemanticsActions.OnClick)
            timeline.performScrollToNode(hasTestTag("receipt-${token.id}"))
            compose.onNodeWithTag("receipt-${token.id}").assertIsDisplayed()
            compose.onNodeWithTag("receipt-${collectible.id}").assertDoesNotExist()
            compose.onNode(hasText("Archive Credit") and hasAnyAncestor(hasTestTag("activity-active-asset"))).assertIsDisplayed()
        } finally {
            compose.runOnUiThread { store.clear() }
            phrase.fill(0)
            directory.deleteRecursively()
        }
    }

    @Test
    fun assetSearchSeparatesSameNamedAssetsAndUsesAssetUnitsOnBothRoutes() {
        val state = ActivityBrowser()
        val language = mutableStateOf("zh-Hans")
        val detail = mutableStateOf<IndexedActivity?>(null)
        val earlierCkbLoads = AtomicInteger()
        val subject = ActivitySubject(0, "Workshop", JSONObject())
        val alpha = ActivityAsset(testHash("12"), "OPAL", 2, false, JSONObject(), testHash("45"))
        val beta = alpha.copy(id = testHash("23"), stemType = testHash("56"))
        val unlisted = testHash("34")
        val ordinary = testHash("61")
        val filtered = testHash("62")
        val historical = testHash("63")
        val catalog = ActivityAssetSearch(listOf(alpha, beta), nativeTokens = true, nativeCollectibles = true) {
            ActivityAssetResults(emptyList(), incomplete = false)
        }
        lateinit var hideKeyboard: () -> Unit
        compose.runOnUiThread { edgeToEdge() }
        compose.setContent {
            Localized(language.value, dark = language.value != "en") {
                val keyboard = LocalSoftwareKeyboardController.current
                SideEffect { hideKeyboard = { keyboard?.hide() } }
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    val body = Modifier.fillMaxSize().safeDrawingPadding()
                    val scroll = rememberLazyListState()
                    val opened = detail.value
                    if (opened != null) IndexedActivityDetail(opened, body, state.assetFilter?.asset) { detail.value = null }
                    else AccountActivity(state, body, scroll, connected = true, multipleAccounts = false,
                        local = emptyList(), assetSearch = catalog,
                        loader = { chain, _, previous, asset ->
                            check(previous == null)
                            val anchor = ActivityAnchor(20)
                            val rows = when {
                                asset == null && chain == ActivityChain.CKB -> {
                                    earlierCkbLoads.incrementAndGet()
                                    listOf(effect(ordinary, 10000000000))
                                }
                                asset?.id == beta.id && chain == ActivityChain.CKB -> listOf(effect(filtered, 725))
                                asset?.id == unlisted -> {
                                    check(chain == ActivityChain.STEM && asset.unitSelector == 1 && asset.rawUnits)
                                    listOf(effect(historical, 99))
                                }
                                else -> emptyList()
                            }
                            ChainHistory(chain, anchor, listOf(subject), mapOf(0 to ActivityPage(rows, 1, null)))
                        }, openIndexed = { detail.value = it })
                }
            }
        }
        val timeline = compose.onNodeWithTag("wallet-activity")
        compose.onNodeWithTag("chain-CKB-$ordinary").assertIsDisplayed().assertTextContains("+100 CKB")
        compose.setActivityFiltersVisible(true)
        field("查找交易", "opal")
        compose.waitUntil(5_000) { compose.runOnUiThread { state.searchText == "opal" } }
        compose.runOnUiThread { hideKeyboard() }
        compose.onNodeWithTag("activity-asset-option-${alpha.id}").assertIsDisplayed()
        compose.onNodeWithTag("activity-asset-option-${beta.id}").assertIsDisplayed()
        capture("asset-matches-zh", "stemAssetSearchScreens")
        capture("asset-name-dark-zh", "stemUnifiedActivityScreens")
        compose.onNodeWithContentDescription("清除搜索").assertIsDisplayed()
        compose.onNodeWithTag("activity-asset-option-${beta.id}").performSemanticsAction(SemanticsActions.OnClick)
        val result = compose.onNodeWithTag("chain-CKB-$filtered")
        result.assertIsDisplayed().assertTextContains("+7.25 OPAL")
        compose.onNodeWithTag("chain-CKB-$ordinary").assertDoesNotExist()
        compose.onNodeWithTag("activity-active-asset").assertIsDisplayed()
        capture("asset-timeline-zh", "stemAssetSearchScreens")
        compose.runOnUiThread { language.value = "en"; edgeToEdge(dark = false) }
        result.assertIsDisplayed().assertTextContains("+7.25 OPAL")
        capture("asset-timeline-en", "stemAssetSearchScreens")
        result.performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText("Net change").assertIsDisplayed()
        compose.onNodeWithText(beta.id).performScrollTo().assertIsDisplayed()
        capture("asset-detail-en", "stemAssetSearchScreens")
        click("Activity")
        result.assertIsDisplayed()

        compose.setActivityFiltersVisible(true)
        field("Find activity", beta.id)
        compose.runOnUiThread { hideKeyboard() }
        compose.onNodeWithTag("activity-search-transaction").assertIsDisplayed()
            .assertTextContains("${beta.id.take(14)}…${beta.id.takeLast(8)}")
        compose.onNodeWithTag("activity-asset-option-${beta.id}").assertIsDisplayed()
        capture("hash-options-en", "stemUnifiedActivityScreens")
        val clear = compose.onNodeWithContentDescription("Clear search")
        val searchField = compose.onNodeWithTag("wallet-field:Find activity")
        searchField.performSemanticsAction(SemanticsActions.RequestFocus)
        clear.performSemanticsAction(SemanticsActions.OnClick)
        assertEquals("", compose.runOnUiThread { state.searchText })
        assertEquals(beta, compose.runOnUiThread { state.assetFilter?.asset })
        compose.onNodeWithTag("activity-search-panel").assertIsDisplayed()
        searchField.assertIsFocused()
        clear.assertDoesNotExist()
        result.assertIsDisplayed()
        field("Find activity", unlisted)
        compose.waitUntil(5_000) { compose.runOnUiThread { state.searchText == unlisted } }
        compose.runOnUiThread { hideKeyboard() }
        assertEquals(unlisted, compose.runOnUiThread { state.searchText })
        timeline.performScrollToNode(hasText("Search as Stem token") and hasClickAction())
        click("Search as Stem token")
        compose.onNodeWithTag("chain-STEM-$historical").assertIsDisplayed().assertTextContains("+99 raw units")
        compose.onNodeWithTag("activity-filter-ckb").assertDoesNotExist()
        compose.runOnUiThread { language.value = "zh-Hans" }
        compose.onNodeWithTag("chain-STEM-$historical").assertTextContains("+99 原始单位")
        capture("asset-unknown-zh", "stemAssetSearchScreens")
        click("清除资产筛选")
        compose.onNodeWithTag("chain-CKB-$ordinary").assertIsDisplayed()
        assertEquals(1, earlierCkbLoads.get())
    }

    private fun effect(id: String, received: Long) = ActivityEffect(id, 9, System.currentTimeMillis(),
        BigInteger.ZERO, BigInteger.valueOf(received), false, true)

    @Composable
    private fun Localized(language: String, dark: Boolean = true, content: @Composable () -> Unit) {
        val config = Configuration(compose.activity.resources.configuration).apply { setLocales(LocaleList.forLanguageTags(language)) }
        val resources = compose.activity.createConfigurationContext(config).resources
        CompositionLocalProvider(LocalConfiguration provides config, LocalResources provides resources) { StemTheme(dark, content) }
    }

    private fun edgeToEdge(dark: Boolean = true) {
        val clear = android.graphics.Color.TRANSPARENT
        val bars = if (dark) SystemBarStyle.dark(clear) else SystemBarStyle.light(clear, clear)
        compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
    }

    private fun field(label: String, value: String) = compose.onNodeWithTag("wallet-field:$label").performTextReplacement(value)
    private fun click(text: String) = compose.onNode(hasText(text) and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)

    private fun capture(name: String, argument: String = "stemActivityScreens", landscape: Boolean = false) {
        if (InstrumentationRegistry.getArguments().getString(argument) != "true") return
        compose.waitForIdle()
        android.os.SystemClock.sleep(250)
        val screenshot = checkNotNull(test.uiAutomation.takeScreenshot())
        try {
            assertEquals(if (landscape) 2400 else 1080, screenshot.width)
            assertEquals(if (landscape) 1080 else 2400, screenshot.height)
            assertEquals(1f, compose.activity.resources.configuration.fontScale)
            File(test.targetContext.filesDir, "activity-$name.png").outputStream().use {
                check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { screenshot.recycle() }
    }

    private companion object {
        const val PASSWORD = "Synthetic wallet history"
    }
}
