package org.stem.wallet

import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.LocaleList
import android.os.Process
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class WalletPaymentDraftRestartTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val test get() = InstrumentationRegistry.getInstrumentation()
    private val language = mutableStateOf("en")

    @Test
    fun restoresPaymentDraftsAcrossProcessesAndSuppressesADraftWithASignedReceipt() {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("stemDraftRestartPhase")
        val fixture = args.getString("stemPaymentAssetFixture")
        assumeTrue("Run prepare, resume and finalized in separate processes using the payment asset fixture", phase != null && fixture != null)
        val run = checkNotNull(args.getString("stemDraftRun"))
        require(run.matches(Regex("[a-zA-Z0-9-]{1,48}")))
        val root = File(test.targetContext.filesDir, "payment-restart-$run")
        val app = isolatedApplication(test.targetContext, root)
        val savedProcess = File(root, "process")
        val sealedDrafts = File(root, "wallet-payment-drafts-v1")
        val staleCopy = File(root, "sealed-before-confirm")
        val profile = testPaymentAssetProfile(checkNotNull(fixture))
        val store = ViewModelStore()
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        fun address(index: Int) = NativeWallet.json("account", JSONObject().put("profile", profile).put("account_index", index), phrase)
            .getString("ckb")
        try {
            val recipient = address(1)
            when (phase) {
                "prepare" -> {
                    require(!savedProcess.exists())
                    savedProcess.writeText(Process.myPid().toString())
                    WalletFiles(app).apply {
                        create(phrase, PASSWORD)
                        profile(profile)
                        accounts(WalletAccounts.initial.add("Reserve").select(0))
                    }
                    language.value = "fr-FR"
                }
                "resume" -> {
                    assertNotEquals(savedProcess.readText().toInt(), Process.myPid())
                    savedProcess.writeText(Process.myPid().toString())
                    assertTrue(sealedDrafts.isFile)
                    assertTrue(!sealedDrafts.readBytes().toString(Charsets.UTF_8).contains(recipient))
                    sealedDrafts.copyTo(staleCopy, overwrite = true)
                }
                "finalized" -> {
                    assertNotEquals(savedProcess.readText().toInt(), Process.myPid())
                    // Reproduce interruption after the receipt became durable but before the draft write completed.
                    staleCopy.copyTo(sealedDrafts, overwrite = true)
                }
                else -> error("Unknown payment draft phase")
            }
            val model = compose.runOnUiThread {
                val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                testWalletModel(app, store).also { it.start() }
            }
            compose.setContent {
                val config = Configuration(compose.activity.resources.configuration).apply { setLocales(LocaleList.forLanguageTags(language.value)) }
                val resources = compose.activity.createConfigurationContext(config).resources
                CompositionLocalProvider(LocalConfiguration provides config, LocalResources provides resources) {
                    StemTheme { Wallet(model) }
                }
            }
            unlock(model)
            val primary = compose.runOnUiThread { model.paymentDraftScope(RecipientChain.CKB) }
            when (phase) {
                "prepare" -> {
                    sendCkb()
                    field("CKB recipient").performTextReplacement(recipient)
                    field("Amount in CKB").performTextReplacement("200,500")
                    tag("send-add-recipient", scroll = true)
                    field("CKB recipient", 2).performScrollTo().performTextReplacement(address(0))
                    field("Amount in CKB", 2).performScrollTo().performTextReplacement("180,50")
                    val token = compose.runOnUiThread { model.tokens.first() }
                    tag("batch-add-asset-1", scroll = true)
                    await { compose.onAllNodes(hasTestTag("payment-asset-${token.id}")).fetchSemanticsNodes().isNotEmpty() }
                    tag("payment-asset-${token.id}")
                    field("Amount in TKN", 1).performScrollTo().performTextReplacement("1,20")
                    click("Change fee", scroll = true)
                    field("Fee in CKB").performTextReplacement("0,00120001")
                    click("Back", scroll = true)
                    selectAccount(model, 1)
                    sendCkb()
                    field("CKB recipient").performTextReplacement(address(0))
                    field("Amount in CKB").performTextReplacement("128,50000001")
                    click("Back", scroll = true)
                    selectAccount(model, 0)
                    val originalWallet = compose.runOnUiThread { checkNotNull(model.walletLibrary.active) }
                    compose.runOnUiThread {
                        model.beginWalletAdd()
                        model.create("legal winner thank year wave sausage worth useful legal winner thank yellow",
                            PASSWORD, PASSWORD, name = "Travel")
                    }
                    await { compose.runOnUiThread { model.unlocked && !model.busy && model.walletLibrary.active != originalWallet } }
                    assertNull(compose.runOnUiThread { model.paymentDraft(primary) })
                    compose.runOnUiThread { model.selectWallet(originalWallet) }
                    await { compose.runOnUiThread { !model.unlocked && !model.busy && model.walletLibrary.active == originalWallet } }
                    unlock(model)
                    assertEquals("0,00120001", compose.runOnUiThread { model.paymentDraft(primary)?.form?.fee?.text })
                    assertEquals("fr-FR", compose.runOnUiThread { model.paymentDraft(primary)?.form?.fee?.inputLocale })
                    assertTrue(sealedDrafts.isFile)
                }
                "resume" -> {
                    val token = compose.runOnUiThread { model.tokens.first() }
                    val recovered = compose.runOnUiThread { checkNotNull(model.paymentDraft(primary)) }
                    assertEquals(token.id, recovered.form.recipients?.first()?.assets?.single()?.id)
                    assertNull(compose.runOnUiThread { model.paymentDraft(primary.copy(chain = RecipientChain.STEM)) })
                    assertNull(compose.runOnUiThread { model.paymentDraft(primary.copy(asset = token.id)) })
                    assertNull(compose.runOnUiThread { model.paymentDraft(primary.copy(network = "different-genesis")) })
                    sendCkb()
                    field("CKB recipient", 1).assertTextContains(recipient)
                    field("Amount in CKB", 1).assertIsDisplayed().assertTextContains("200.500")
                    field("Amount in TKN", 1).assertTextContains("1.20")
                    capture("restored-en")
                    compose.runOnUiThread { language.value = "zh-Hans" }
                    field("金额（CKB）", 1).assertTextContains("200.500")
                    field("金额（TKN）", 1).assertTextContains("1.20")
                    capture("restored-zh")
                    click("核对交易")
                    await { compose.runOnUiThread { model.plan != null || model.error != null } }
                    val plan = compose.runOnUiThread { checkNotNull(model.plan) { model.error.orEmpty() } }
                    assertEquals(recovered.id, plan.paymentDraftId)
                    assertEquals("120001", plan.review.getString("fee"))
                    click("签名并提交")
                    await { compose.runOnUiThread { !model.busy } }
                    val receipt = compose.runOnUiThread {
                        checkNotNull(model.receipts.firstOrNull { it.paymentDraftId == recovered.id }) { model.error.orEmpty() }
                    }
                    assertEquals(Action.CKB_BATCH, receipt.action)
                    assertNull(compose.runOnUiThread { model.paymentDraft(primary) })
                }
                "finalized" -> {
                    assertNull(compose.runOnUiThread { model.paymentDraft(primary) })
                    sendCkb()
                    field("Amount in CKB").assertIsDisplayed().assertTextContains("", substring = false)
                    compose.onNode(hasText("Review transaction") and hasClickAction()).assertIsNotEnabled()
                    click("Back", scroll = true)
                    selectAccount(model, 1)
                    sendCkb()
                    field("Amount in CKB").assertTextContains("128.50000001")
                    tag("payment-discard-draft", scroll = true)
                    compose.onNodeWithTag("payment-confirm-discard").assertIsDisplayed()
                    capture("discard-en")
                    tag("payment-confirm-discard")
                    compose.onNode(hasText("Review transaction") and hasClickAction()).assertIsNotEnabled()
                    compose.runOnUiThread { model.lock() }
                    unlock(model)
                    assertNull(compose.runOnUiThread { model.paymentDraft(model.paymentDraftScope(RecipientChain.CKB)) })
                }
            }
        } finally {
            compose.runOnUiThread { store.clear() }
            phrase.fill(0)
        }
    }

    private fun unlock(model: WalletModel) {
        field("Password").performTextReplacement(PASSWORD)
        click("Unlock")
        await { compose.runOnUiThread { model.unlocked && !model.busy && model.ckbBalance != null } }
    }

    private fun selectAccount(model: WalletModel, index: Int) {
        compose.runOnUiThread { model.selectAccount(index) }
        await { compose.runOnUiThread { model.accounts.selectedIndex == index && !model.busy && model.ckbBalance != null } }
    }

    private fun sendCkb() = compose.chooseAssetNetwork("send", "ckb")

    private fun field(label: String, row: Int? = null) = compose.onNode(hasTestTag("wallet-field:$label").let { matcher ->
        if (row == null) matcher else matcher and hasAnyAncestor(hasTestTag("batch-recipient-$row"))
    })

    private fun click(label: String, scroll: Boolean = false) {
        val node = compose.onNode(hasText(label) and hasClickAction())
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun tag(tag: String, scroll: Boolean = false) {
        val node = compose.onNodeWithTag(tag)
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(25_000, condition)

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("stemDraftScreens") != "true") return
        compose.waitForIdle()
        compose.waitUntil(5_000) {
            compose.runOnUiThread {
                ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == false
            }
        }
        SystemClock.sleep(250)
        val bitmap = checkNotNull(test.uiAutomation.takeScreenshot())
        try {
            assertEquals(1080, bitmap.width)
            assertEquals(2400, bitmap.height)
            assertEquals(1f, compose.activity.resources.configuration.fontScale)
            File(test.targetContext.filesDir, "draft-$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    private companion object {
        const val PASSWORD = "wallet-draft-restart-fixture"
    }
}
