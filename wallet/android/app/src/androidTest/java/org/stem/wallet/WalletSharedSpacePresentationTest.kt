package org.stem.wallet

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.LocaleList
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.io.File

class WalletSharedSpacePresentationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private enum class Screen { DETAIL, DRAFT, REVIEW }

    @Test
    fun agendaKeepsOnePrimaryProposalAndOpensThePendingReceiptFromTheInbox() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "shared-space-agenda").toFile()
        val app = isolatedApplication(context, root)
        val store = ViewModelStore()
        val profile = testWalletProfile("Workshop network")
        val signer = ("abandon ".repeat(11) + "about").toByteArray()
        val coSigner = "legal winner thank year wave sausage worth useful legal winner thank yellow".toByteArray()
        val password = "Synthetic shared space fixture"
        val name = "Letterpress vault"
        val net = "${testHash("01")}/${testHash("04")}"
        fun proposal(title: String, amount: String) = testOfflineVaultProposal(profile, name, title, signer, coSigner, amount).second
        fun approve(draft: SpaceProposal) = SpaceProposal.read(NativeWallet.json("space_approve",
            JSONObject().put("profile", profile).put("packet", JSONObject(draft.packet)), coSigner))
        fun receipt(item: SpaceProposal, confirmed: Boolean) = Receipt(item.txId, Action.CKB_SPACE_PAYMENT,
            item.summary.getString("recipient"), item.summary.getString("amount"), item.summary.getString("fee"), net, "", "[]", 0,
            submitted = true, accepted = true, ckbConfirmed = confirmed, spaceProposal = item.id)
        val waiting = proposal("Paper supplies", "155")
        val ready = approve(proposal("Studio equipment", "156"))
        val pending = approve(proposal("Press repair", "157"))
        val confirmed = approve(proposal("Delivery deposit", "158"))
        val saved = WalletFiles(app)
        saved.create(signer, password)
        saved.profile(profile)
        saved.spaces(listOf(waiting, ready, pending, confirmed).fold(SpaceBook(), SpaceBook::withProposal))
        saved.receipts(listOf(receipt(pending, false), receipt(confirmed, true)))
        val model = compose.runOnUiThread { testWalletModel(app, store) }
        val language = mutableStateOf("en")
        try {
            compose.setContent {
                val dark = language.value == "zh-Hans"
                val config = Configuration(compose.activity.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(language.value))
                }
                val resources = compose.activity.createConfigurationContext(config).resources
                SideEffect {
                    val bars = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                }
                CompositionLocalProvider(LocalConfiguration provides config, LocalResources provides resources) {
                    StemTheme(dark = dark) { Wallet(model) }
                }
            }
            fun click(label: String) = compose.onNode(hasText(label) and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
            fun open(item: SpaceProposal) = compose.onNodeWithTag("space-proposal-${item.id}").performScrollTo()
                .performSemanticsAction(SemanticsActions.OnClick)
            fun capture(name: String) {
                if (InstrumentationRegistry.getArguments().getString("stemSpaceAgendaScreens") != "true") return
                compose.waitForIdle()
                SystemClock.sleep(300)
                assertEquals(1f, compose.activity.resources.configuration.fontScale)
                val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                try {
                    assertEquals(1080, bitmap.width)
                    assertEquals(2400, bitmap.height)
                    File(context.filesDir, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally { bitmap.recycle() }
            }

            compose.onNodeWithTag("wallet-field:Password").performTextReplacement(password)
            click("Unlock")
            compose.waitUntil(15_000) { compose.runOnUiThread { model.unlocked && !model.busy } }
            compose.onNodeWithTag("wallet-tab-settings").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithTag("wallet-open-spaces").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText(ready.title).assertIsDisplayed()
            compose.onAllNodes(hasText("Review proposal") and hasClickAction()).assertCountEquals(1)
            compose.onNodeWithTag("space-proposal-${ready.id}").assertTextContains("Review proposal")
            compose.onNodeWithText(confirmed.title).assertDoesNotExist()
            capture("space-agenda-light-en")
            open(waiting)
            compose.waitUntil(15_000) { compose.runOnUiThread { model.spaceReview?.id == waiting.id && !model.busy } }
            compose.onNodeWithText(waiting.title).assertIsDisplayed()
            click("Back")
            click("Approval inbox · 1")
            compose.onNodeWithText("Waiting for confirmation").assertIsDisplayed()
            compose.onNodeWithTag("space-proposal-${pending.id}").assertTextContains("Accepted", substring = true)
            compose.onNodeWithText(confirmed.title).assertDoesNotExist()
            open(pending)
            assertEquals(pending.txId, compose.runOnUiThread { model.displayedReceipt()?.id })
            compose.navigateUp("Approval inbox")
            compose.runOnUiThread { language.value = "zh-Hans" }
            compose.onNodeWithText("等待链上确认").assertIsDisplayed()
            capture("space-inbox-dark-hans")
            compose.runOnUiThread { language.value = "en" }
            compose.navigateUp("Spaces")
            compose.onNodeWithTag("shared-space-${confirmed.space.id}").performScrollTo()
                .performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithTag("space-proposal-${confirmed.id}").performScrollTo()
                .assertTextContains("CKB confirmed", substring = true).assertIsDisplayed()
        } finally {
            compose.runOnUiThread { store.clear() }
            root.deleteRecursively()
        }
    }

    @Test
    fun spaceDetailAndProposalActionsUseTheSameLocaleAtPhoneWidth() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "shared-space-presentation").toFile()
        val store = ViewModelStore()
        val profile = testWalletProfile("Workshop network")
        val (space, proposal) = testOfflineVaultProposal(profile, "Letterpress vault", "Studio equipment",
            ("abandon ".repeat(11) + "about").toByteArray(),
            "legal winner thank year wave sausage worth useful legal winner thank yellow".toByteArray())
        val app = isolatedApplication(context, root)
        val model = compose.runOnUiThread { testWalletModel(app, store) }
        val clock = SpaceProposalClock()
        val language = mutableStateOf("en")
        val page = mutableStateOf(Screen.DETAIL)
        try {
            compose.setContent {
                val config = Configuration(compose.activity.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(language.value))
                }
                val resources = compose.activity.createConfigurationContext(config).resources
                CompositionLocalProvider(LocalConfiguration provides config, LocalResources provides resources) {
                    StemTheme(dark = language.value == "zh-Hans") {
                        Surface(Modifier.fillMaxSize()) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                                val width = Modifier.widthIn(max = 360.dp).fillMaxWidth()
                                when (page.value) {
                                    Screen.DETAIL -> SpaceDetail(model, clock, space, width, {}, {}, {}, {}, {}, {}, {}, {})
                                    Screen.DRAFT -> DraftSpaceProposal(model, space, width) {}
                                    Screen.REVIEW -> ReviewSpaceProposal(model, clock, proposal, width, {}, {}, {})
                                }
                            }
                        }
                    }
                }
            }
            fun go(screen: Screen, locale: String) = compose.runOnUiThread {
                page.value = screen
                language.value = locale
            }
            compose.onNodeWithText("CKB · 2 of 2 approvals").assertIsDisplayed()
            compose.onNodeWithText("Fund vault").assertIsDisplayed()
            compose.onNodeWithText("New proposal").assertIsDisplayed()
            go(Screen.DETAIL, "zh-Hans")
            compose.onNodeWithText("CKB · 2 人中需 2 人批准").assertIsDisplayed()
            compose.onNodeWithText("向金库转账").assertIsDisplayed()
            compose.onNodeWithText("新建提案").assertIsDisplayed()
            go(Screen.DRAFT, "zh-Hans")
            compose.onNodeWithText("新建提案").assertIsDisplayed()
            compose.onNodeWithTag("wallet-field:提案标题").assertIsDisplayed()
            compose.onNodeWithText("核对提案").assertIsDisplayed()
            go(Screen.REVIEW, "zh-Hans")
            compose.onNodeWithText("审批").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("保存提案").assertIsDisplayed()
            go(Screen.REVIEW, "zh-Hant")
            compose.onNodeWithText("儲存提案").assertIsDisplayed()
            go(Screen.REVIEW, "en")
            compose.onNodeWithText("Save proposal").assertIsDisplayed()
        } finally {
            compose.runOnUiThread { store.clear() }
            root.deleteRecursively()
        }
    }
}
