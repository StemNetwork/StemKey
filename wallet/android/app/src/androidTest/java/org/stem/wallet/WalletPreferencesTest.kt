package org.stem.wallet

import android.app.Activity
import android.app.Instrumentation
import android.app.LocaleConfig
import android.app.LocaleManager
import android.app.UiModeManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.LocaleList
import android.os.SystemClock
import android.view.WindowManager
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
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
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

class WalletPreferencesTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val test get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun traditionalChineseWorksFromAndroidSettingsAndKeepsTheWalletAndDraft() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stemLocaleFixture") == "true")
        val model = compose.runOnUiThread {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("en"))
            ViewModelProvider(compose.activity)[WalletModel::class.java].also { it.selectAppearance(WalletAppearance.DARK) }
        }
        try {
            awaitText("Unlock wallet")
            choose("traditional_chinese")
            awaitText("解鎖錢包")
            assertEquals("zh-Hant", compose.runOnUiThread { AppCompatDelegate.getApplicationLocales().toLanguageTags() })
            if (Build.VERSION.SDK_INT >= 33) {
                val config = LocaleConfig(test.targetContext)
                assertEquals(LocaleConfig.STATUS_SUCCESS, config.status)
                val advertised = checkNotNull(config.supportedLocales).toLanguageTags().split(',').toSet()
                assertEquals(setOf("en", "zh-Hans", "zh-Hant"), advertised)
                val locales = test.targetContext.getSystemService(LocaleManager::class.java)
                assertEquals("zh-Hant", locales.applicationLocales.toLanguageTags())
            }
            for (tag in listOf("zh-TW", "zh-HK", "zh-MO")) {
                val regional = Configuration(test.targetContext.resources.configuration).apply { setLocales(LocaleList.forLanguageTags(tag)) }
                assertEquals(tag, "使用系統語言", test.targetContext.createConfigurationContext(regional).getString(R.string.language_system))
            }
            capture("traditional-unlock-dark", light = false)
            fill("密碼", "Wrong fixture password")
            click("解鎖")
            awaitText("密碼錯誤或錢包檔案已損毀")
            fill("密碼", PASSWORD)
            click("解鎖")
            compose.waitUntil(20_000) { compose.runOnUiThread { model.unlocked && !model.busy } }
            val address = compose.runOnUiThread { checkNotNull(model.account).getString("ckb") }
            val existingDraftIds = compose.runOnUiThread { model.activePaymentDrafts().map { it.second.id }.toSet() }

            val payment = PaymentRequest.create(profile(), RecipientChain.CKB, recipient(), "125.5")
            compose.runOnUiThread { model.queuePaymentLink(payment.link()) }
            click("核對請求")
            awaitText("核對付款請求")
            compose.onNodeWithText("付款帳戶").assertIsDisplayed()
            compose.onNodeWithText("125.5 CKB").assertIsDisplayed()
            capture("traditional-request-dark", light = false)
            click("建立付款草稿")
            awaitText("在 CKB 轉帳")
            fill("金額（CKB）", "126.75")
            click("返回")
            val draftId = compose.runOnUiThread { model.activePaymentDrafts().single { it.second.id !in existingDraftIds }.second.id }

            tap("wallet-tab-settings")
            choose("chinese", scroll = true)
            awaitText("钱包安全")
            if (Build.VERSION.SDK_INT >= 33) {
                compose.activityRule.scenario.onActivity {
                    it.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags("zh-TW")
                }
            } else choose("traditional_chinese", scroll = true)
            awaitText("錢包安全")
            tap("wallet-language", scroll = true)
            compose.onNodeWithTag("wallet-language-traditional_chinese").assertIsSelected()
            capture("traditional-choices-dark", light = false)
            tap("wallet-language-traditional_chinese")
            choose("light", appearance = true, scroll = true)
            waitForSystemBarIcons(light = true)
            capture("traditional-settings-light", light = true)

            compose.activityRule.scenario.recreate()
            awaitText("錢包安全")
            assertEquals(address, compose.runOnUiThread { checkNotNull(model.account).getString("ckb") })
            tap("wallet-tab-assets")
            tap("wallet-payment-drafts", scroll = true)
            tap("wallet-draft-$draftId", scroll = true)
            awaitText("在 CKB 轉帳")
            compose.onNodeWithTag("wallet-field:金額（CKB）").assert(hasText("126.75"))
            compose.onNodeWithTag("wallet-field:CKB 收款地址").assert(hasText(payment.recipient))
            click("返回")
            compose.navigateUp("資產")

            val origin = "https://studio.example"
            val literal = "Check this exact message · 工作室  "
            val now = Instant.now().epochSecond
            val expires = now + 280
            val request = JSONObject().put("format", MESSAGE_REQUEST_FORMAT).put("chain", "ckb")
                .put("genesis", profile().getJSONObject("ckb").getString("genesis")).put("address", address).put("origin", origin)
                .put("nonce", "traditional-language-proof").put("issued_at", now - 10).put("expires_at", expires).put("message", literal)
            val wire = Base64.getUrlEncoder().withoutPadding().encodeToString(request.toString().toByteArray())
            compose.runOnUiThread { model.queueMessageLink("stemwallet://message/v1?data=$wire") }
            click("核對訊息")
            awaitText("核對訊息請求")
            compose.onNodeWithText("此網站由請求方提供，身分尚未驗證。").assertIsDisplayed()
            compose.onNodeWithText(literal).assertIsDisplayed()
            capture("traditional-message-light", light = true)
            val expiration = compose.runOnUiThread {
                DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withLocale(compose.activity.resources.configuration.locales[0])
                    .withZone(ZoneId.systemDefault()).format(Instant.ofEpochSecond(expires))
            }
            compose.onNodeWithText(expiration).performScrollTo().assertIsDisplayed()
            click("簽署訊息")
            awaitText("訊息已簽名")
            compose.onNodeWithText("複製證明 JSON").performScrollTo().assertIsDisplayed()
            click("完成")
            assertEquals(null, compose.runOnUiThread { model.pendingMessageLink })
        } finally {
            compose.runOnUiThread {
                model.selectAppearance(WalletAppearance.DARK)
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
            }
        }
    }

    @Test
    fun switchesTheWalletLanguageWithoutChangingAccountsOrPaymentData() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stemLocaleFixture") == "true")
        val model = compose.runOnUiThread {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("en"))
            ViewModelProvider(compose.activity)[WalletModel::class.java]
        }
        awaitText("Unlock wallet")
        choose("chinese")
        awaitText("解锁钱包")
        capture("unlock")
        fill("密码", "A synthetic test password")
        click("解锁")
        compose.waitUntil(20_000) { compose.runOnUiThread { model.error != null && !model.busy } }
        awaitText("密码错误或钱包文件已损坏")
        fill("密码", PASSWORD)
        click("解锁")
        compose.waitUntil(20_000) { compose.runOnUiThread { model.unlocked && !model.busy } }
        assertEquals("Workshop", compose.runOnUiThread { model.accounts.selected.name })
        awaitText("Workshop")
        compose.onNodeWithTag("wallet-balance-stem").assertIsDisplayed()
        compose.onNodeWithTag("wallet-balance-ckb").assertIsDisplayed()
        capture("assets")
        tap("wallet-account-picker")
        awaitText("当前账户")
        compose.onNodeWithTag("wallet-account-0").assert(hasText("Workshop") and hasText("当前账户")).assertIsDisplayed()
        compose.onNodeWithTag("wallet-account-1").assert(hasText("储蓄")).assertIsDisplayed()
        capture("accounts")
        tap("wallet-account-sheet-close")

        compose.chooseAssetNetwork("receive", "ckb")
        compose.onNodeWithTag("wallet-receive-ckb").assertIsSelected()
        val address = compose.runOnUiThread { checkNotNull(model.account).getString("ckb") }
        compose.onNodeWithText(address).assertIsDisplayed()
        capture("receive")
        compose.navigateUp("资产")

        val request = PaymentRequest.create(profile(), RecipientChain.CKB, recipient(), "125.5")
        compose.runOnUiThread { model.queuePaymentLink(request.link()) }
        click("核对请求")
        awaitText("核对付款请求")
        compose.onNodeWithText("125.5 CKB").assertIsDisplayed()
        compose.onNodeWithText(request.recipient).assertIsDisplayed()
        capture("payment-request")
        click("创建付款草稿")
        awaitText("在 CKB 转账")
        compose.onNodeWithTag("wallet-field:金额（CKB）").assert(hasText("125.5"))
        compose.onNodeWithTag("wallet-field:CKB 收款地址").assert(hasText(request.recipient))
        capture("send")
        click("返回")

        tap("wallet-tab-activity")
        awaitText("交易动态")
        val receipt = compose.onNodeWithTag("receipt-$RECEIPT_ID")
        compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("receipt-$RECEIPT_ID"))
            .fetchSemanticsNodes().isNotEmpty() }
        receipt.assert(hasText("500 CKB") and hasText("CKB 已确认"))
        receipt.performSemanticsAction(SemanticsActions.OnClick)
        awaitText("已在 CKB 上链")
        compose.onNodeWithText(RECEIPT_ID).assertIsDisplayed()
        capture("receipt")
        click("返回")

        tap("wallet-tab-settings")
        awaitText("钱包安全")
        capture("settings")
        tap("wallet-language", scroll = true)
        compose.onNodeWithTag("wallet-language-chinese").assertIsSelected()
        capture("languages")
        compose.onNodeWithTag("wallet-language-english").performSemanticsAction(SemanticsActions.OnClick)
        awaitText("Wallet security")
        tap("settings-network", scroll = true)
        click("Import network profile", scroll = true)
        fill("Paste network profile", "unfinished-network-draft")
        compose.navigateUp("More")
        choose("chinese", scroll = true)
        awaitText("钱包安全")
        tap("settings-network", scroll = true)
        compose.onNodeWithTag("wallet-field:粘贴网络配置").assert(hasText("unfinished-network-draft"))
        click("导入网络配置", scroll = true)
        assertEquals(address, compose.runOnUiThread { checkNotNull(model.account).getString("ckb") })
        assertEquals("zh-Hans", compose.runOnUiThread { AppCompatDelegate.getApplicationLocales().toLanguageTags() })
        compose.navigateUp("更多")
        compose.activityRule.scenario.recreate()
        awaitText("钱包安全")
        assertEquals(address, compose.runOnUiThread {
            val current = ViewModelProvider(compose.activity)[WalletModel::class.java]
            checkNotNull(current.account).getString("ckb")
        })
        choose("system", scroll = true)
        compose.waitUntil(10_000) { compose.runOnUiThread { AppCompatDelegate.getApplicationLocales().isEmpty } }
    }

    @Test
    fun appliesAllAppearanceModesAndKeepsTheWalletAndItsDraft() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stemLocaleFixture") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= 31)
        val manager = test.targetContext.getSystemService(UiModeManager::class.java)
        val model = compose.runOnUiThread {
            manager.setApplicationNightMode(UiModeManager.MODE_NIGHT_NO)
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("zh-Hans"))
            ViewModelProvider(compose.activity)[WalletModel::class.java].also { it.selectAppearance(WalletAppearance.DARK) }
        }
        try {
            awaitText("解锁钱包")
            fill("密码", PASSWORD)
            click("解锁")
            compose.waitUntil(20_000) { compose.runOnUiThread { model.unlocked && !model.busy } }
            val address = compose.runOnUiThread { checkNotNull(model.account).getString("ckb") }
            tap("wallet-tab-settings")
            awaitText("偏好设置")
            waitForSystemBarIcons(light = false)
            capture("appearance-dark-settings", light = false)
            tap("wallet-appearance", scroll = true)
            compose.onNodeWithTag("wallet-appearance-dark").assertIsSelected()
            capture("appearance-dark-options", light = false)
            tap("wallet-appearance-light")
            waitForSystemBarIcons(light = true)
            compose.onNodeWithTag("wallet-appearance").assert(hasText("浅色"))
            capture("appearance-light-settings", light = true)

            tap("settings-accounts", scroll = true)
            click("选择账户")
            awaitText("当前账户")
            compose.onNodeWithTag("wallet-account-0").assert(hasText("Workshop"))
            compose.onNode(hasText("钱包列表") and hasClickAction() and hasAnyAncestor(hasTestTag("wallet-accounts-sheet")))
                .performSemanticsAction(SemanticsActions.OnClick)
            awaitText("账户")
            click("账户")
            compose.navigateUp("更多")
            awaitText("偏好设置")
            tap("settings-network", scroll = true)
            click("导入网络配置", scroll = true)
            fill("粘贴网络配置", "appearance-network-draft")
            compose.navigateUp("更多")
            choose("dark", appearance = true, scroll = true)
            waitForSystemBarIcons(light = false)
            tap("settings-network", scroll = true)
            compose.onNodeWithTag("wallet-field:粘贴网络配置").assert(hasText("appearance-network-draft"))
            compose.navigateUp("更多")
            choose("system", appearance = true, scroll = true)
            waitForSystemBarIcons(light = true)
            compose.onNodeWithTag("wallet-appearance").assert(hasText("跟随系统"))
            compose.runOnUiThread { manager.setApplicationNightMode(UiModeManager.MODE_NIGHT_YES) }
            compose.waitUntil(10_000) { compose.runOnUiThread {
                compose.activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            } }
            waitForSystemBarIcons(light = false)
            tap("settings-network", scroll = true)
            compose.onNodeWithTag("wallet-field:粘贴网络配置").assert(hasText("appearance-network-draft"))
            compose.navigateUp("更多")

            choose("light", appearance = true, scroll = true)
            waitForSystemBarIcons(light = true)
            val prefs = test.targetContext.getSharedPreferences("wallet_display", android.content.Context.MODE_PRIVATE)
            assertEquals("light", prefs.getString("appearance", null))
            compose.activityRule.scenario.recreate()
            awaitText("偏好设置")
            waitForSystemBarIcons(light = true)
            assertEquals(address, compose.runOnUiThread { checkNotNull(model.account).getString("ckb") })
            tap("wallet-tab-assets")
            awaitText("CKB")
            capture("appearance-light-assets", light = true)
            compose.chooseAssetNetwork("receive", "ckb")
            compose.onNodeWithTag("wallet-receive-ckb").assertIsSelected()
            compose.onNodeWithText(address).assertIsDisplayed()
            capture("appearance-light-receive", light = true)
        } finally {
            compose.runOnUiThread {
                model.selectAppearance(WalletAppearance.DARK)
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
                manager.setApplicationNightMode(UiModeManager.MODE_NIGHT_AUTO)
            }
        }
    }

    @Test
    fun configuresNetworkScopedExplorersAndOpensTheExactPublicRecords() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stemLocaleFixture") == "true")
        val model = compose.runOnUiThread {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("zh-Hans"))
            ViewModelProvider(compose.activity)[WalletModel::class.java]
        }
        awaitText("解锁钱包")
        fill("密码", PASSWORD)
        click("解锁")
        compose.waitUntil(20_000) { compose.runOnUiThread { model.unlocked && !model.busy } }
        val config = compose.runOnUiThread { checkNotNull(model.profile) }
        val previous = compose.runOnUiThread { model.explorers(config) }
        val opened = CopyOnWriteArrayList<Intent>()
        val browser = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_VIEW) return null
                opened.add(Intent(intent))
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        test.addMonitor(browser)
        try {
            tap("wallet-tab-settings")
            tap("settings-network", scroll = true)
            click("区块浏览器", scroll = true)
            awaitText("Stem 浏览器地址")
            fill("CKB 浏览器地址", "https://ckb.example.test/workshop/")
            fill("Stem 浏览器地址", "http://stem.example.test")
            click("保存浏览器设置")
            awaitText("请输入 Stem 区块浏览器的 HTTPS 基础网址。")
            assertEquals(previous, compose.runOnUiThread { model.explorers() })
            fill("Stem 浏览器地址", "https://stem.example.test/workshop")
            click("保存浏览器设置")
            awaitText("Workshop devnet")
            click("区块浏览器", scroll = true)
            awaitText("Stem 浏览器地址")
            compose.onNodeWithTag("wallet-field:Stem 浏览器地址").assert(hasText("https://stem.example.test/workshop"))
            capture("explorer-settings")
            click("网络")
            compose.navigateUp("更多")

            val reloaded = ExplorerPreferences(test.targetContext)
            assertEquals("https://ckb.example.test/workshop", reloaded.forProfile(config).ckb.toString())
            assertEquals("https://stem.example.test/workshop", reloaded.forProfile(config).stem.toString())
            val other = JSONObject(config.toString())
            for (chain in RecipientChain.entries) other.getJSONObject(chain.profileKey).put("genesis", testHash("bc"))
            assertEquals(null, reloaded.forProfile(other).ckb)
            assertEquals(null, reloaded.forProfile(other).stem)

            val account = compose.runOnUiThread { checkNotNull(model.account) }
            tap("wallet-tab-assets")
            compose.chooseAssetNetwork("receive", "ckb")
            compose.onNodeWithTag("wallet-receive-ckb").assertIsSelected()
            capture("explorer-receive")
            click("在区块浏览器中查看", scroll = true)
            click("指定收款金额", scroll = true)
            fill("请求金额（CKB）", "125")
            click("创建付款请求")
            awaitText("125 CKB")
            compose.onNodeWithText("在区块浏览器中查看").assertDoesNotExist()
            compose.navigateUp("资产")
            compose.chooseAssetNetwork("receive", "stem")
            compose.onNodeWithTag("wallet-receive-stem").assertIsSelected()
            click("在区块浏览器中查看", scroll = true)
            compose.navigateUp("资产")
            tap("wallet-tab-activity")
            tap("receipt-$RECEIPT_ID", scroll = true)
            awaitText("已在 CKB 上链")
            capture("explorer-receipt")
            click("在区块浏览器中查看", scroll = true)
            click("返回")
            tap("receipt-$STEM_RECEIPT_ID", scroll = true)
            awaitText("Stem 已确认")
            capture("explorer-stem-receipt")
            click("在区块浏览器中查看", scroll = true)
            assertEquals(listOf(
                "https://ckb.example.test/workshop/address/${account.getString("ckb")}",
                "https://stem.example.test/workshop/addresses/${account.getString("stem")}",
                "https://ckb.example.test/workshop/transaction/$RECEIPT_ID",
                "https://stem.example.test/workshop/transactions/$STEM_RECEIPT_ID",
            ), opened.map { it.dataString })
            opened.forEach { assertEquals(setOf(Intent.CATEGORY_BROWSABLE), it.categories) }
            click("返回")
            tap("wallet-tab-settings")
            tap("settings-network", scroll = true)
            click("区块浏览器", scroll = true)
            fill("Stem 浏览器地址", "")
            click("保存浏览器设置")
            awaitText("Workshop devnet")
            compose.navigateUp("更多")
            assertEquals(null, ExplorerPreferences(test.targetContext).forProfile(config).stem)
            tap("wallet-tab-assets")
            compose.chooseAssetNetwork("receive", "stem")
            compose.onNodeWithTag("wallet-receive-stem").assertIsSelected()
            compose.onNodeWithText("在区块浏览器中查看").assertDoesNotExist()
        } finally {
            test.removeMonitor(browser)
            compose.runOnUiThread {
                model.saveExplorers(config, previous.ckb, previous.stem)
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
            }
        }
    }

    private fun waitForSystemBarIcons(light: Boolean) {
        compose.waitUntil(10_000) {
            compose.runOnUiThread {
                val window = compose.activity.window
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.isAppearanceLightStatusBars == light && controller.isAppearanceLightNavigationBars == light
            }
        }
    }

    private fun click(title: String, scroll: Boolean = false) {
        if (title == compose.activity.getString(R.string.explorers) &&
            compose.onAllNodes(hasText(title) and hasClickAction()).fetchSemanticsNodes().isEmpty()) {
            click(compose.activity.getString(R.string.node_advanced), scroll = true)
        }
        val node = compose.onNode(hasText(title) and hasClickAction())
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun tap(tag: String, scroll: Boolean = false) {
        if (tag in setOf("wallet-language", "wallet-appearance") &&
            compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isEmpty()) {
            click(compose.activity.getString(R.string.preferences), scroll = true)
        }
        val node = compose.onNodeWithTag(tag)
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun choose(option: String, scroll: Boolean = false, appearance: Boolean = false) {
        val control = if (appearance) "wallet-appearance" else "wallet-language"
        tap(control, scroll)
        compose.onNodeWithTag("$control-$option").performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun fill(label: String, value: String) =
        compose.onNodeWithTag("wallet-field:$label").performTextReplacement(value)

    private fun awaitText(text: String) = compose.waitUntil(15_000) {
        compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun capture(name: String, light: Boolean? = null) {
        if (InstrumentationRegistry.getArguments().getString("stemLocaleScreens") != "true") return
        compose.activityRule.scenario.onActivity {
            it.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        compose.waitForIdle()
        assertEquals(1f, compose.activity.resources.configuration.fontScale, 0f)
        val deadline = SystemClock.uptimeMillis() + 3_000
        do {
            val screenshot = checkNotNull(test.uiAutomation.takeScreenshot())
            try {
                assertEquals(1080, screenshot.width)
                assertEquals(2400, screenshot.height)
                val background = screenshot.getPixel(24, 400)
                val themed = if (light == null) true else {
                    val gestureHandle = screenshot.getPixel(screenshot.width / 2, screenshot.height - 32)
                    light == (Color.red(background) > 128) && light == (Color.red(gestureHandle) < 128)
                }
                if (background != Color.BLACK && themed) {
                    File(test.targetContext.filesDir, "locale100-$name.png").outputStream().use {
                        check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                    return
                }
            } finally { screenshot.recycle() }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Android did not expose the wallet window for the $name fixture screenshot")
    }

    companion object {
        private const val PASSWORD = "Synthetic language test password"
        private const val SCOPE = "0x0101010101010101010101010101010101010101010101010101010101010101/0x0404040404040404040404040404040404040404040404040404040404040404"
        private val RECEIPT_ID = testHash("42")
        private val STEM_RECEIPT_ID = testHash("43")
        private val phrase get() = ("abandon ".repeat(11) + "about").toByteArray()
        private fun profile() = testWalletProfile("Workshop devnet")
        private fun recipient(): String = NativeWallet.json("account", JSONObject().put("profile", profile()).put("account_index", 1),
            phrase).getString("ckb")

        @BeforeClass @JvmStatic fun prepareFixture() {
            if (InstrumentationRegistry.getArguments().getString("stemLocaleFixture") != "true") return
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            check(context.packageName in setOf("org.stem.wallet.dev.acceptance", "org.stem.wallet.dev.localeacceptance"))
            val wallet = WalletFiles(context)
            if (!wallet.exists()) wallet.create(phrase, PASSWORD)
            else check(wallet.unlock(PASSWORD).contentEquals(phrase))
            wallet.profile(profile())
            wallet.accounts(WalletAccounts.initial.rename(0, "Workshop").add("储蓄").select(0))
            val payment = Receipt(RECEIPT_ID, Action.CKB, recipient(), "50000000000", "100000", SCOPE,
                "", "[]", 10, submitted = true, accepted = true, ckbConfirmed = true)
            val stemRecipient = NativeWallet.json("account", JSONObject().put("profile", profile()).put("account_index", 1), phrase)
                .getString("stem")
            wallet.receipts(listOf(payment, payment.copy(id = STEM_RECEIPT_ID, action = Action.STEM, recipient = stemRecipient,
                ckbConfirmed = false, certified = 45)))
        }
    }
}
