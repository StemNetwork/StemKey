package org.stem.wallet

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.view.WindowManager
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.core.os.LocaleListCompat
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URI

class WalletBalanceDetailsTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val test get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun showsEachChainsConfirmedCapacityAndRetainsTheLastCheckedSnapshot() {
        assumeTrue(fixturePort("stemBalanceCkbPort") != null)
        setFixtureMode(failCkb = false, legacyStem = false)
        try {
            compose.activityRule.scenario.onActivity {
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("zh-Hans"))
            }
            await("解锁钱包")
            compose.onNodeWithTag("wallet-field:密码").performTextReplacement(PASSWORD)
            click("解锁")
            await("CKB")
            await("区块 220")
            await("区块 84")
            if (screensEnabled()) {
                compose.activityRule.scenario.onActivity { it.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
            }
            capture("assets")

            openDetails("ckb")
            await("2,125 CKB")
            assertAmounts("1,200 CKB", "375 CKB", "450 CKB", "100 CKB")
            compose.onNodeWithText("核对区块 220").assertIsDisplayed()
            capture("ckb")
            setFixtureMode(failCkb = true, legacyStem = false)
            click("刷新", inSheet = "ckb")
            await("刷新失败，正在显示上次核对的余额。")
            assertAmounts("2,125 CKB", "1,200 CKB")
            capture("ckb-stale")
            setFixtureMode(failCkb = false, legacyStem = false)
            click("管理 Cell", inSheet = "ckb")
            await("Combine Cells")
            compose.onNode(hasText("CKB") and hasClickAction()).assertIsSelected()
            await("1200 CKB")
            val immature = outPoint(testHash("17")).outPointBytes()
            compose.onNodeWithTag("funding-cell:$immature").assertDoesNotExist()
            compose.navigateUp("Assets")

            openDetails("stem")
            await("1,350 CKB")
            assertAmounts("780 CKB", "120 CKB", "450 CKB")
            compose.onNodeWithText("核对区块 84").assertIsDisplayed()
            capture("stem")
            click("完成", inSheet = "stem")

            setFixtureMode(failCkb = false, legacyStem = true)
            openDetails("stem")
            await("已确认普通 Cell 容量")
            assertAmounts("900 CKB", "780 CKB", "120 CKB")
            compose.onNodeWithText("当前 Stem 节点只提供普通 Cell 余额。资产和数据 Cell 未计入。").assertIsDisplayed()
            compose.onNodeWithText("资产或数据 Cell 占用").assertDoesNotExist()
            capture("stem-legacy")
        } finally {
            setFixtureMode(failCkb = false, legacyStem = false)
            compose.activityRule.scenario.onActivity {
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
            }
        }
    }

    private fun assertAmounts(vararg amounts: String) {
        amounts.forEach { compose.onNodeWithText(it).assertIsDisplayed() }
    }

    private fun openDetails(chain: String) {
        compose.onNodeWithTag("wallet-balance-details-$chain").performScrollTo().assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun click(text: String, inSheet: String? = null) {
        val base = hasText(text) and hasClickAction()
        val scope = inSheet?.let { base and hasAnyAncestor(hasTestTag("balance-details-$it")) } ?: base
        compose.onNode(scope).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun await(text: String) = compose.waitUntil(conditionDescription = text, timeoutMillis = 25_000) {
        compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun screensEnabled() = InstrumentationRegistry.getArguments().getString("stemBalanceScreens") == "true"

    private fun capture(name: String) {
        if (!screensEnabled()) return
        compose.waitForIdle()
        assertEquals(1f, compose.activity.resources.configuration.fontScale, 0f)
        val deadline = SystemClock.uptimeMillis() + 3_000
        do {
            val screenshot = checkNotNull(test.uiAutomation.takeScreenshot())
            try {
                assertEquals(1080, screenshot.width)
                assertEquals(2400, screenshot.height)
                if (screenshot.getPixel(24, 400) != Color.BLACK) {
                    File(test.targetContext.filesDir, "balance100-$name.png").outputStream().use {
                        check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                    return
                }
            } finally { screenshot.recycle() }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("The wallet window was hidden for the $name fixture")
    }

    private fun setFixtureMode(failCkb: Boolean, legacyStem: Boolean) {
        val request = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "test_balance_mode")
            .put("params", JSONArray(listOf(failCkb, legacyStem)))
        val connection = URI("http://10.0.2.2:${checkNotNull(fixturePort("stemBalanceCkbPort"))}").toURL()
            .openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 4_000
            connection.readTimeout = 4_000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.outputStream.use { it.write(request.toString().toByteArray()) }
            check(JSONObject(connection.inputStream.bufferedReader().use { it.readText() }).getBoolean("result"))
        } finally { connection.disconnect() }
    }

    companion object {
        private const val PASSWORD = "Synthetic balance test password"
        private fun fixturePort(key: String) = InstrumentationRegistry.getArguments().getString(key)?.toIntOrNull()

        @BeforeClass @JvmStatic fun prepareFixture() {
            val ckbPort = fixturePort("stemBalanceCkbPort") ?: return
            val stemPort = checkNotNull(fixturePort("stemBalanceStemPort"))
            check(ckbPort in 1..65535 && stemPort in 1..65535)
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            check(context.packageName == "org.stem.wallet.dev.balanceacceptance")
            val profile = testWalletProfile("Workshop devnet")
            profile.getJSONObject("ckb").put("rpc", "http://10.0.2.2:$ckbPort")
            profile.getJSONObject("stem").put("host", "10.0.2.2").put("port", stemPort)
            val phrase = ("abandon ".repeat(11) + "about").toByteArray()
            val wallet = WalletFiles(context)
            if (!wallet.exists()) wallet.create(phrase, PASSWORD)
            else check(wallet.unlock(PASSWORD).contentEquals(phrase))
            val owner = NativeWallet.json("account", profile, phrase)
            check(owner.getString("args") == "0x196f6c1f21f7dbf0df814539b840059facbafc24")
            wallet.profile(profile)
            wallet.accounts(WalletAccounts.initial.rename(0, "Workshop"))
            val scope = "${testHash("01")}/${testHash("04")}"
            val ckb = Receipt(testHash("51"), Action.CKB, owner.getString("ckb"), "37000000000", "100000",
                scope, "", JSONArray(listOf(outPoint(testHash("16")))).toString(), 221, submitted = true)
            val stem = ckb.copy(id = testHash("52"), action = Action.STEM, recipient = owner.getString("stem"),
                amount = "11000000000", inputs = JSONArray(listOf(outPoint(testHash("20")))).toString(), nextHeight = 85)
            wallet.receipts(listOf(ckb, stem))
        }
    }
}
