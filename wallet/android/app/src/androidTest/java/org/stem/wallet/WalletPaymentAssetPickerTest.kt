package org.stem.wallet

import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.LocaleList
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URI

class WalletPaymentAssetPickerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val test get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun searchesBothLedgersDisambiguatesTokensAndUsesOnlyUnreservedUnits() {
        val fixtureArgument = InstrumentationRegistry.getArguments().getString("stemPaymentAssetFixture")
        assumeTrue("Requires wallet_balance_fixture.py --payment-assets", fixtureArgument != null)
        val profile = testPaymentAssetProfile(checkNotNull(fixtureArgument))
        val directory = kotlin.io.path.createTempDirectory(test.targetContext.cacheDir.toPath(), "wallet-payment-assets").toFile()
        val app = isolatedApplication(test.targetContext, directory)
        val store = ViewModelStore()
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        val language = mutableStateOf("zh-Hans")
        val network = "${testHash("01")}/${testHash("04")}"
        val ckbReserved = outPoint(testHash("3e"))
        val stemReserved = outPoint(testHash("48"))
        fun reservation(id: String, action: Action, point: JSONObject) =
            Receipt(testHash(id), action, "fixture-payment", "10000000000", "100000", network, "",
                JSONArray(listOf(point)).toString(), 220)

        try {
            WalletFiles(app).apply {
                create(phrase, PASSWORD)
                profile(profile)
                receipts(listOf(reservation("41", Action.CKB, ckbReserved), reservation("42", Action.STEM, stemReserved)))
                val scope = PaymentDraftScope(network, 0, RecipientChain.CKB, null, null,
                    PaymentDraftSlot("test-draft", PaymentDraftOrigin.RECEIPT))
                paymentDrafts(mapOf(scope to SavedPaymentDraft("test-draft", PaymentDraft(amount = DecimalInput("175")))))
            }
            fun ckbAddress(index: Int) = NativeWallet.json("account", JSONObject().put("profile", profile).put("account_index", index), phrase)
                .getString("ckb")
            val address = ckbAddress(1)
            val secondAddress = ckbAddress(2)
            val model = compose.runOnUiThread {
                val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                testWalletModel(app, store).also { it.start() }
            }
            compose.setContent {
                val configuration = Configuration(compose.activity.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(language.value))
                }
                val resources = compose.activity.createConfigurationContext(configuration).resources
                val useDark = language.value == "zh-Hans"
                SideEffect {
                    val window = compose.activity.window
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !useDark
                        isAppearanceLightNavigationBars = !useDark
                    }
                }
                CompositionLocalProvider(LocalConfiguration provides configuration, LocalResources provides resources) {
                    StemTheme(dark = useDark) { Wallet(model) }
                }
            }
            field("密码", PASSWORD)
            click("解锁")
            await { compose.runOnUiThread { model.unlocked && !model.busy && model.ckbBalance != null && model.stemBalance != null } }
            compose.onNodeWithTag("wallet-send").assertIsDisplayed()
            compose.onNodeWithTag("wallet-receive").assertIsDisplayed()
            compose.onNodeWithTag("wallet-pending-activity").assertIsDisplayed()
            compose.onNodeWithTag("wallet-payment-drafts").assertIsDisplayed()
            compose.onNodeWithText("代币与藏品").assertIsDisplayed()
            capture("overview-dense-dark-zh")
            val (first, second) = compose.runOnUiThread { model.tokens }
            val firstTag = "payment-asset-${first.id}"
            val secondTag = "payment-asset-${second.id}"
            openSend(RecipientChain.CKB)
            field("CKB 收款地址", address)
            field("金额（CKB）", "200.5")
            click("添加资产", scroll = true)
            awaitTag(firstTag)
            compose.onNodeWithTag(firstTag).assertTextContains("可用 · 12.5 TKN")
            compose.onNodeWithTag(secondTag).assertTextContains("可用 · 26 TKN")
            capture("picker-zh")
            compose.onNodeWithTag("payment-asset-hash-${first.id}").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText(first.id).assertIsDisplayed()
            click("返回资产列表")
            click("关闭")
            compose.onNodeWithTag("batch-recipient-1").assertDoesNotExist()
            compose.onNodeWithTag("wallet-field:CKB 收款地址").assertTextContains(address)
            compose.onNodeWithTag("wallet-field:金额（CKB）").assertTextContains("200.5")

            click("添加资产", scroll = true)
            awaitTag(firstTag)
            val chineseSearch = "搜索名称或 Type 哈希"
            field(chineseSearch, "unlisted")
            compose.onNodeWithText("没有匹配的资产。").assertIsDisplayed()
            compose.onNodeWithContentDescription("清除搜索").assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithContentDescription("清除搜索").assertDoesNotExist()
            compose.onNodeWithTag(secondTag).assertExists()
            field(chineseSearch, " tKn ")
            compose.onNodeWithTag(secondTag).assertExists()
            compose.onNodeWithTag("wallet-field:$chineseSearch").performImeAction()
            capture("search-ckb-zh")
            field(chineseSearch, first.id.removePrefix("0x").uppercase())
            compose.onNodeWithTag(secondTag).assertDoesNotExist()
            compose.onNodeWithTag("wallet-field:$chineseSearch").performImeAction()
            compose.onNodeWithTag(firstTag).performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithTag("batch-recipient-1").assertExists()
            awaitText("使用可用余额")
            click("使用可用余额", scroll = true)
            compose.onNodeWithTag("wallet-field:金额（TKN）").assertTextContains("12.5")
            capture("selected-zh")
            click("核对交易")
            await { compose.runOnUiThread { model.plan != null || model.error != null } }
            assertNull(compose.runOnUiThread { model.error })
            val plan = compose.runOnUiThread { checkNotNull(model.plan) }
            val outputs = plan.review.getJSONObject("batch").getJSONArray("recipients").getJSONObject(0).getJSONArray("outputs").objects()
            val sent = outputs.single { it.getString("kind") == "token" }
            assertEquals(first.id, sent.getString("id"))
            assertEquals("1250", sent.getString("amount"))
            val inputs = plan.review.getJSONArray("inputs").objects().map { it.outPointBytes() }
            assertEquals(listOf(outPoint(testHash("3d")).outPointBytes()), inputs.filter { it in setOf(
                outPoint(testHash("3d")).outPointBytes(), ckbReserved.outPointBytes(), outPoint(testHash("3f")).outPointBytes()) })
            click("编辑交易", scroll = true)
            field("金额（TKN）", "1.25")
            click("最大", scroll = true)
            awaitText("1682.999 CKB")
            compose.onNodeWithText("已计入网络手续费 · 0.001 CKB").assertExists()
            compose.onNodeWithText("退回本账户的容量 · 142 CKB").assertExists()
            compose.onNodeWithText("退回本账户的代币找零 · 11.25 TKN").assertExists()
            compose.runOnUiThread { language.value = "en" }
            compose.onNodeWithTag("payment-maximum-preview").performScrollTo().assertIsDisplayed()
            capture("maximum-mixed-light-en")
            try {
                setFixtureCkbDelta(profile, 0, state = "unavailable")
                click("Review transaction")
                awaitText("Couldn’t calculate the maximum.")
                compose.onNodeWithTag("payment-maximum-amount").assertDoesNotExist()
                compose.onNodeWithText("Review transaction").assertIsNotEnabled()
                assertNull(compose.runOnUiThread { model.plan })
                setFixtureCkbDelta(profile, 0)
                click("Recalculate maximum", scroll = true)
                awaitText("1682.999 CKB")
                setFixtureCkbDelta(profile, 7)
                click("Review transaction")
                awaitText("Maximum amount · from 1682.999 CKB to 1689.999 CKB")
                val differences = compose.onNodeWithTag("payment-maximum-differences")
                differences.assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
                compose.onNodeWithTag("payment-maximum-amount").assertTextContains("1689.999 CKB")
                assertNull(compose.runOnUiThread { model.plan })
                compose.runOnUiThread { language.value = "zh-Hans" }
                differences.assertIsDisplayed()
                capture("maximum-changed-dark-zh")
                setFixturePayment(profile, "test_payment_token_delta", listOf(200))
                compose.onNodeWithText("修改手续费").performScrollTo()
                click("核对更新后的金额")
                awaitText("TKN 找零由 11.25 TKN 变为 13.25 TKN")
                differences.assertTextContains("TKN 找零由 11.25 TKN 变为 13.25 TKN")
                compose.onNodeWithText("最大金额由 1682.999 CKB 变为 1689.999 CKB").assertDoesNotExist()
                compose.onNodeWithTag("payment-maximum-amount").assertTextContains("1689.999 CKB")
                assertNull(compose.runOnUiThread { model.plan })
                compose.runOnUiThread { language.value = "en" }
                differences.assertIsDisplayed()
                capture("maximum-change-only-light-en")
                click("Review updated amount")
                await { compose.runOnUiThread { model.plan != null || model.error != null } }
                val maximum = compose.runOnUiThread { checkNotNull(model.plan) { model.error.orEmpty() } }
                assertEquals(Action.CKB_BATCH, maximum.action)
                assertEquals("168999900000", maximum.review.getString("amount"))
                assertEquals("14200000000", maximum.review.getString("change"))
                assertEquals("100000", maximum.review.getString("fee"))
                val recipient = maximum.review.getJSONObject("batch").getJSONArray("recipients").getJSONObject(0)
                assertEquals("125", recipient.getJSONArray("outputs").getJSONObject(0).getString("amount"))
                assertEquals("1325", maximum.review.getJSONObject("batch").getJSONArray("token_change").getJSONObject(0).getString("amount"))
            } finally {
                setFixtureCkbDelta(profile, 0)
                setFixturePayment(profile, "test_payment_token_delta", listOf(0))
                compose.runOnUiThread { language.value = "zh-Hans" }
            }
            click("编辑交易", scroll = true)
            click("输入金额", scroll = true)
            compose.onNodeWithTag("wallet-field:金额（CKB）").assertTextContains("200.5")
            awaitText("使用可用余额")
            click("使用可用余额", scroll = true)
            click("选择 Cell", scroll = true)
            click("排除所选 Cell")
            awaitText("已排除 0 / 64")
            val spendableCell = "funding-cell:${outPoint(testHash("3d")).outPointBytes()}"
            compose.onNodeWithTag("funding-cell-list").performScrollToNode(hasTestTag(spendableCell))
            compose.onNodeWithTag(spendableCell).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
            click("应用选择")
            awaitText("可用 · 0 TKN")
            compose.onNodeWithText("核对交易").assertIsNotEnabled()
            compose.onNodeWithTag("wallet-field:金额（TKN）").assertTextContains("12.5")
            capture("funding-excluded-dark-zh")
            compose.onNodeWithTag("batch-fix-funding").assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
            click("改用自动选择")
            awaitText("可用 · 12.5 TKN")
            compose.onNodeWithTag("batch-fix-funding").assertDoesNotExist()
            click("添加收款人", scroll = true)
            fun inRow(index: Int) = hasAnyAncestor(hasTestTag("batch-recipient-$index"))
            val firstAmount = compose.onNode(hasTestTag("wallet-field:金额（TKN）") and inRow(1))
            firstAmount.performScrollTo().performTextReplacement("8")
            firstAmount.performImeAction()
            val secondRecipient = compose.onNode(hasTestTag("wallet-field:CKB 收款地址") and inRow(2))
            secondRecipient.performScrollTo().performTextReplacement(secondAddress)
            compose.onNodeWithTag("batch-add-asset-2").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            awaitTag(firstTag)
            compose.onNodeWithTag(firstTag).performSemanticsAction(SemanticsActions.OnClick)
            awaitText("此收款人可用 · 4.5 TKN")
            val secondAmount = compose.onNode(hasTestTag("wallet-field:金额（TKN）") and inRow(2))
            secondAmount.performScrollTo().performTextReplacement("7")
            secondAmount.performImeAction()
            compose.onNodeWithText("核对交易").assertIsNotEnabled()
            compose.onNode(hasText("金额超过可用数量。") and inRow(2)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("wallet-up-link").performScrollTo()
            secondAmount.assertIsNotDisplayed()
            val fixAmount = compose.onNodeWithTag("batch-fix-amount")
            fixAmount.assertIsDisplayed().assertTextContains("收款人 2 · 最多 4.5 TKN")
            capture("batch-limit-dark-zh")
            fixAmount.performSemanticsAction(SemanticsActions.OnClick)
            secondAmount.assertIsDisplayed()
            compose.runOnUiThread { language.value = "en" }
            compose.onNode(hasText("Use remaining") and inRow(2)).performScrollTo()
                .performSemanticsAction(SemanticsActions.OnClick)
            compose.onNode(hasTestTag("wallet-field:Amount in TKN") and inRow(2)).assertTextContains("4.5")
            compose.onNodeWithText("Review transaction").assertIsEnabled()
            fixAmount.assertDoesNotExist()
            capture("batch-remaining-light-en")
            click("Review transaction")
            await { compose.runOnUiThread { model.plan != null || model.error != null } }
            val splitPlan = compose.runOnUiThread { checkNotNull(model.plan) { model.error.orEmpty() } }
            val split = splitPlan.review.getJSONObject("batch").getJSONArray("recipients").objects()
            assertEquals(listOf(address, secondAddress), split.map { it.getString("recipient") })
            assertEquals(listOf("800", "450"), split.map { row ->
                row.getJSONArray("outputs").objects().single { it.getString("kind") == "token" && it.getString("id") == first.id }
                    .getString("amount")
            })
            compose.runOnUiThread { language.value = "zh-Hans" }
            click("编辑交易", scroll = true)
            click("返回", scroll = true)

            compose.runOnUiThread { language.value = "en" }
            openSend(RecipientChain.STEM)
            click("Add asset", scroll = true)
            awaitTag(firstTag)
            compose.onNodeWithTag(firstTag).assertTextContains("Available · 34.25 TKN")
            compose.onNodeWithTag(secondTag).assertTextContains("Available · 15 TKN")
            field("Search by name or Type hash", first.wrappedTypeHash.removePrefix("0x").uppercase())
            compose.onNodeWithTag(secondTag).assertDoesNotExist()
            compose.onNodeWithTag("wallet-field:Search by name or Type hash").performImeAction()
            capture("search-stem-en")
            click("Close")
            click("Back", scroll = true)

            val homeToken = "wallet-library-token-${first.id}"
            compose.onNodeWithTag(homeToken).performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("wallet-balance-ckb").assertExists()
            compose.onNodeWithTag("wallet-balance-stem").assertExists()
            capture("assets-inline-en")
            click("Search", scroll = true)
            field("Asset name or ID", first.wrappedTypeHash)
            compose.onNodeWithTag("wallet-field:Asset name or ID").performImeAction()
            compose.onNodeWithTag("wallet-library-token-${second.id}").assertDoesNotExist()
            compose.onNodeWithTag(homeToken).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            val sendToken = hasText("Send") and hasClickAction() and hasAnyAncestor(hasTestTag("wallet-token-ckb"))
            await { compose.runOnUiThread { model.plan == null } && runCatching {
                compose.onNode(sendToken).assertIsEnabled()
            }.isSuccess }
            compose.onNodeWithTag("wallet-token-stem").assertIsDisplayed()
            compose.onNodeWithTag("wallet-token-ckb").assertIsDisplayed()
            compose.onNodeWithText("View activity").assertIsDisplayed()
            compose.onNode(sendToken).assert(
                SemanticsMatcher("send action identifies its network") { it.config[SemanticsActions.OnClick].label == "Send on CKB" })
            capture("dual-chain-light-en")
            compose.runOnUiThread { language.value = "zh-Hans" }
            capture("dual-chain-dark-zh")
            compose.runOnUiThread { language.value = "en" }
            compose.onNode(sendToken).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            awaitText("Use available")
            click("Use available", scroll = true)
            compose.onNodeWithTag("wallet-field:Amount in TKN").assertTextContains("12.5")
            field("CKB recipient", address)
            field("Amount in TKN", "12.51")
            compose.onNodeWithText("Amount exceeds the available quantity.").assertExists()
            compose.onNodeWithText("Review transaction").assertIsNotEnabled()
            field("Amount in TKN", "1.25")
            click("Max CKB", scroll = true)
            awaitText("1682.999 CKB")
            compose.onNodeWithTag("wallet-field:Amount in TKN").assertTextContains("1.25")
            compose.onNodeWithTag("wallet-field:CKB recipient").assertTextContains(address)
        } finally {
            compose.runOnUiThread { store.clear() }
            phrase.fill(0)
            directory.deleteRecursively()
        }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(20_000, condition)

    private fun awaitTag(tag: String) = await { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }

    private fun awaitText(text: String) = await { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }

    private fun openSend(chain: RecipientChain) {
        compose.chooseAssetNetwork("send", chain.profileKey)
    }

    private fun field(label: String, value: String) =
        compose.onNodeWithTag("wallet-field:$label").performTextReplacement(value)

    private fun click(text: String, scroll: Boolean = false) {
        val node = compose.onNode(hasText(text) and hasClickAction())
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun setFixtureCkbDelta(profile: JSONObject, delta: Int, state: String = "ready") {
        setFixturePayment(profile, "test_account_recheck", listOf(delta, 0, state))
    }

    private fun setFixturePayment(profile: JSONObject, method: String, params: List<Any>) {
        val rpc = URI(profile.getJSONObject("ckb").getString("rpc"))
        val request = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method)
            .put("params", JSONArray(params))
        val connection = rpc.toURL().openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 4_000
            connection.readTimeout = 4_000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.outputStream.use { it.write(request.toString().toByteArray()) }
            assertEquals(true, JSONObject(connection.inputStream.bufferedReader().use { it.readText() }).getBoolean("result"))
        } finally {
            connection.disconnect()
        }
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("stemPaymentAssetScreens") != "true") return
        compose.waitForIdle()
        compose.waitUntil(5_000) {
            compose.runOnUiThread {
                ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == false
            }
        }
        SystemClock.sleep(200)
        val bitmap = checkNotNull(test.uiAutomation.takeScreenshot())
        try {
            assertEquals(1080, bitmap.width)
            assertEquals(2400, bitmap.height)
            assertEquals(1f, compose.activity.resources.configuration.fontScale)
            File(test.targetContext.filesDir, "payment-asset-$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        const val PASSWORD = "asset-payment-test"
    }
}
