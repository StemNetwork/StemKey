package org.stem.wallet

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.LocaleList
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class WalletCollectibleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun holderAndEditorStayIndependentThroughTransferUpdateAndRetirement() {
        val encoded = InstrumentationRegistry.getArguments().getString("stemCollectibleProfile").orEmpty()
        assumeTrue(encoded.isNotBlank())
        val profile = JSONObject(Base64.decode(encoded, Base64.URL_SAFE).toString(Charsets.UTF_8))
        val endpoint = profile.getJSONObject("stem")
        check(profile.has("collectible") && (endpoint.optString("host") == "10.0.2.2" ||
            endpoint.optString("https_rpc").startsWith("https://")))
        val context = instrumentation.targetContext
        val directory = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "native-collectible").toFile()
        val app = isolatedApplication(context, directory)
        var store = ViewModelStore()
        val picker = TestDocumentPicker()
        val language = mutableStateOf("en-US")
        val dark = mutableStateOf(true)
        val fontScale = mutableStateOf<Float?>(null)
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        val password = "Synthetic collectible wallet password"
        try {
            WalletFiles(app).apply {
                create(phrase, password)
                profile(profile)
                accounts(WalletAccounts.initial.rename(0, "Studio creator").add("Collector").select(0))
            }
            fun address(index: Int) = NativeWallet.json("account", JSONObject().put("profile", profile).put("account_index", index), phrase).getString("stem")
            val creator = address(0)
            val recipient = address(1)
            var model = compose.runOnUiThread {
                val transparent = SystemBarStyle.dark(Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = transparent, navigationBarStyle = transparent)
                testWalletModel(app, store).also(WalletModel::start)
            }
            val activeModel = mutableStateOf(model)
            compose.setContent {
                val darkMode = dark.value
                SideEffect {
                    val window = compose.activity.window
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !darkMode
                        isAppearanceLightNavigationBars = !darkMode
                    }
                }
                val configuration = Configuration(compose.activity.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(language.value))
                }
                val resources = compose.activity.createConfigurationContext(configuration).resources
                val density = LocalDensity.current
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker, LocalConfiguration provides configuration,
                    LocalResources provides resources, LocalDensity provides Density(density.density, fontScale.value ?: density.fontScale)) {
                    StemTheme(darkMode) { key(activeModel.value) { Wallet(activeModel.value) } }
                }
            }
            field("Password", password)
            click("Unlock")
            val withCkb = !profile.getJSONObject("ckb").getString("rpc").endsWith(":1")
            await(model) { it.unlocked && !it.busy && it.stemBalance != null && (!withCkb || it.ckbBalance != null) }
            val funding = if (endpoint.has("https_rpc")) "7" else "25"
            compose.runOnUiThread { model.review(Action.STEM, recipient, funding, "0.01") }
            submit(model, Action.STEM)
            click("Back")

            click("Collectibles", scroll = true)
            click("Stem collectibles", scroll = true)
            click("Create collectible")
            val image = writeSporeTestCover(File(directory, "artwork.png"))
            compose.runOnUiThread { picker.result = Uri.fromFile(image) }
            click("Choose artwork")
            waitFor(hasTestTag("wallet-native-collectible-artwork"))
            field("Name", "Northern Light")
            compose.onNodeWithTag("wallet-collectible-editable").performScrollTo().performClick().assertIsOn()
            field("Description", "An evening study in cobalt and mint.")
            click("Links & properties", scroll = true)
            field("Artwork link", "https://example.org/studio/original")
            click("Add property", scroll = true)
            field("Property 1 name", "Palette")
            field("Property 1 value", "Cobalt")
            click("Add property", scroll = true)
            field("Property 2 name", "Study")
            field("Property 2 value", "No. 5")
            hideKeyboard()
            compose.onNodeWithText("Stem collectibles").performScrollTo()
            capture("create")
            click("Review creation")
            await(model) { !it.busy && it.plan?.action == Action.STEM_COLLECTIBLE_CREATE }
            compose.onNodeWithText("The creating account can edit the work even after ownership is transferred.")
                .performScrollTo().assertIsDisplayed()
            capture("review")
            val reviewed = compose.runOnUiThread { checkNotNull(model.plan).review }
            val reviewedArtwork = NativeCollectible.read(reviewed.getJSONObject("collectible"))
            val seed = checkNotNull(reviewedArtwork.seed)
            val contentType = checkNotNull(reviewedArtwork.contentTypeHash)
            assertEquals(AssetSeed.read(reviewed.getJSONArray("inputs").getJSONObject(0)), seed)
            assertFalse(contentType == reviewedArtwork.id)
            click("Content, rules & identity", scroll = true)
            compose.onNodeWithContentDescription("Copy Content Cell Type hash").performScrollTo().assertIsDisplayed()
            val created = submit(model, Action.STEM_COLLECTIBLE_CREATE)
            val initial = JSONObject(checkNotNull(created.collectible))
            assertEquals(seed, NativeCollectible.read(initial).seed)
            assertEquals(contentType, initial.getString("content_type_hash"))
            val id = initial.getString("id")
            assertTrue(initial.getInt("image_size") > 0)
            click("Content, rules & identity", scroll = true)
            compose.onNodeWithText(seed.reference).performScrollTo().assertIsDisplayed()
            click("Back", scroll = true)

            click("Assets", scroll = true)
            compose.onNodeWithTag("asset-create-action").performScrollTo().performClick()
            compose.onNodeWithText("Collectible").assertIsSelected()
            if (profile.has("capped_token")) compose.onNodeWithText("Fungible token").assertIsDisplayed()
            else compose.onNodeWithText("Fungible token").assertDoesNotExist()
            compose.onNodeWithTag("wallet-collectible-editable").performScrollTo().assertIsOff()
            field("Name", "Paper Study")
            click("Review creation")
            await(model) { !it.busy && it.plan?.action == Action.STEM_COLLECTIBLE_CREATE }
            compose.onNodeWithText("The work’s content is fixed once issued.").performScrollTo().assertIsDisplayed()
            val second = JSONObject(checkNotNull(submit(model, Action.STEM_COLLECTIBLE_CREATE).collectible))
            assertFalse(second.getBoolean("editable"))
            click("Assets", scroll = true)
            compose.onNodeWithTag("asset-filter-collectibles").assertIsSelected()
            waitFor(hasTestTag("wallet-library-native-${second.getString("id")}"))
            click("Stem collectibles", scroll = true)
            val firstTile = compose.onNodeWithTag("wallet-native-collectible-$id")
            val secondTile = compose.onNodeWithTag("wallet-native-collectible-${second.getString("id")}")
            waitFor(hasText("Paper Study"))
            val firstBounds = firstTile.getUnclippedBoundsInRoot()
            val secondBounds = secondTile.getUnclippedBoundsInRoot()
            assertEquals(firstBounds.top, secondBounds.top)
            assertTrue(firstBounds.right < secondBounds.left)
            capture("gallery")
            compose.runOnUiThread { language.value = "zh-Hans"; dark.value = false }
            waitFor(hasText("Stem 收藏品"))
            firstTile.assertIsDisplayed().assertTextContains("内容可编辑")
            secondTile.assertIsDisplayed().assertTextContains("内容固定")
            capture("gallery-zh")
            click("搜索")
            field("收藏品名称或 Type 哈希", id)
            firstTile.assertIsDisplayed()
            secondTile.assertDoesNotExist()
            click("关闭搜索")
            hideKeyboard()
            compose.runOnUiThread { language.value = "en-US"; dark.value = true }
            waitFor(hasText("Stem collectibles"))

            fun open() {
                waitFor(hasTestTag("wallet-native-collectible-$id"))
                compose.onNodeWithTag("wallet-native-collectible-$id").performScrollTo().performClick()
            }
            fun restartCreator(staged: (() -> Unit)? = null) {
                compose.runOnUiThread { model.lock(); store.clear() }
                staged?.invoke()
                compose.runOnUiThread {
                    store = ViewModelStore()
                    model = testWalletModel(app, store).also(WalletModel::start)
                    activeModel.value = model
                }
                field("Password", password)
                click("Unlock")
                await(model) { it.unlocked && !it.busy && it.accounts.selectedIndex == 0 && it.stemBalance != null }
                click("Collectibles", scroll = true)
                click("Stem collectibles", scroll = true)
                click("Created")
                open()
                click("Edit artwork content")
            }
            fun switch(index: Int) {
                compose.runOnUiThread { model.selectAccount(index) }
                await(model) { !it.busy && it.accounts.selectedIndex == index }
            }
            fun sendTo(address: String, useRecipientBook: Boolean = false): Receipt {
                waitFor(hasText("Send collectible") and hasClickAction() and isEnabled())
                click("Send collectible")
                waitFor(hasTestTag("wallet-native-collectible-editor"))
                if (useRecipientBook) {
                    field("Stem recipient", "wrong-network-address")
                    click("Review transfer")
                    compose.onNodeWithText("Enter a valid Stem address for this network.").assertIsDisplayed()
                    assertTrue(compose.runOnUiThread { model.plan == null })
                    hideKeyboard()
                    click("Recipients")
                    waitFor(hasText("Collector"))
                    click("Collector")
                    compose.onNodeWithTag("wallet-field:Stem recipient").assertTextContains(address)
                    capture("send")
                    compose.runOnUiThread { language.value = "zh-Hans"; dark.value = false }
                    waitFor(hasText("转移收藏品"))
                    field("Stem 收款地址", "")
                    hideKeyboard()
                    val qrAddress = File(directory, "recipient-qr.png")
                    val bitmap = WalletQr.bitmap(address)
                    try { qrAddress.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
                    finally { bitmap.recycle() }
                    click("扫描二维码")
                    compose.onNodeWithText("用摄像头扫描，或选择含有收款地址的图片。").assertIsDisplayed()
                    capture("scan-zh")
                    compose.runOnUiThread { picker.result = Uri.fromFile(qrAddress) }
                    click("选择二维码图片")
                    waitFor(hasText(address))
                    compose.onNodeWithTag("wallet-field:Stem 收款地址").assertTextContains(address)
                    capture("send-zh")
                    compose.runOnUiThread { language.value = "en-US"; dark.value = true }
                    waitFor(hasText("Review transfer"))
                } else field("Stem recipient", address)
                click("Review transfer")
                val receipt = submit(model, Action.STEM_COLLECTIBLE_SEND)
                checkNotNull(receipt.paymentDraftId).let { draftId ->
                    compose.waitUntil(15_000) { WalletFiles(app).paymentDrafts().values.none { it.id == draftId } }
                }
                click("Back")
                return receipt
            }
            open()
            click("View activity", scroll = true)
            val creationRow = "chain-STEM-${created.id}"
            compose.waitUntil(20_000) {
                runCatching { compose.onNodeWithTag("wallet-activity").performScrollToNode(hasTestTag(creationRow)) }.isSuccess
            }
            compose.onNodeWithTag(creationRow).performClick()
            val contentCell = hasText("Artwork content Cell created") and
                hasAnyAncestor(hasTestTag("activity-type-0-$contentType"))
            waitFor(contentCell)
            compose.onNode(contentCell).performScrollTo().assertIsDisplayed()
            capture("content-cell-activity")
            compose.navigateUp("Activity", scroll = true)
            compose.navigateUp("Asset", scroll = true)
            click("View artwork", scroll = true)
            waitFor(hasText("Zoom in"))
            capture("artwork")
            click("Close artwork")
            val localCover = File(directory, "local-cover.png")
            val orange = Bitmap.createBitmap(120, 100, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(240, 140, 80)) }
            try { localCover.outputStream().use { check(orange.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
            finally { orange.recycle() }
            compose.runOnUiThread { picker.result = Uri.fromFile(localCover) }
            click("Artwork options", scroll = true)
            click("Choose local cover", scroll = true)
            await(model) { !it.busy && it.assetCover(ShowcaseKind.NATIVE_COLLECTIBLE, id) != null }
            click("View artwork", scroll = true)
            val inViewer = hasAnyAncestor(hasTestTag("wallet-artwork-viewer"))
            val picture = hasContentDescription("Artwork for Northern Light") and inViewer
            fun centerPixel(): androidx.compose.ui.graphics.Color {
                waitFor(picture)
                val image = compose.onNode(picture).captureToImage()
                return image.toPixelMap()[image.width / 2, image.height / 2]
            }
            compose.onNode(hasText("Local cover") and inViewer).assertIsSelected()
            val localPixel = centerPixel()
            assertTrue(localPixel.red > .85f && localPixel.blue < .5f)
            click("On-chain artwork")
            compose.onNode(hasText("On-chain artwork") and inViewer).assertIsSelected()
            assertTrue(centerPixel().blue > .75f)
            click("Close artwork")
            val sent = sendTo(recipient, useRecipientBook = true)
            assertEquals(initial.getString("state_hash"), JSONObject(checkNotNull(sent.collectible)).getString("state_hash"))

            switch(1)
            open()
            compose.onNodeWithText("Edit artwork content").assertDoesNotExist()
            compose.onNodeWithText("Creator's account").performScrollTo().assertIsDisplayed()
            waitFor(hasTestTag("wallet-native-collectible-artwork"))
            capture("recipient")
            click("View activity", scroll = true)
            val received = "chain-STEM-${sent.id}"
            waitFor(hasTestTag(received))
            compose.onNodeWithTag(received).assertTextContains("+1 collectible")
            click("Asset")
            click("Stem collectibles", scroll = true)

            switch(0)
            click("Created")
            open()
            compose.onNodeWithText("Send collectible").assertDoesNotExist()
            click("Edit artwork content")
            click("Review changes")
            await(model) { !it.busy && it.error == "Change at least one collectible field" }
            assertEquals(null, compose.runOnUiThread { model.plan })
            compose.runOnUiThread { language.value = "zh-Hans" }
            compose.onNodeWithText("请至少修改一项收藏品内容").performScrollTo().assertIsDisplayed()
            compose.runOnUiThread { language.value = "en-US" }
            field("Name", "Northern Light II")
            field("Description", "Updated by the creator after the title moved.")
            click("Links & properties", scroll = true)
            field("Artwork link", "https://example.org/studio/revised")
            field("Related link", "https://example.org/studio/notes")
            field("Property 1 value", "Mint")
            click("Remove property 2", scroll = true)
            hideKeyboard()
            val editScope = compose.runOnUiThread { checkNotNull(model.collectibleEditScope(NativeCollectible.read(initial))) }
            val originalDraft = compose.runOnUiThread { checkNotNull(model.collectibleEdit(editScope)) }
            restartCreator()
            compose.onNodeWithTag("wallet-field:Name").performScrollTo().assertTextContains("Northern Light II")
            compose.onNodeWithTag("wallet-field:Description").performScrollTo()
                .assertTextContains("Updated by the creator after the title moved.")
            assertEquals(originalDraft, compose.runOnUiThread { model.collectibleEdit(editScope) })
            assertFalse(File(directory, "wallet-collectible-edits-v1").readBytes().toString(Charsets.UTF_8)
                .contains("Updated by the creator after the title moved."))
            capture("draft-restored")
            click("Review changes")
            await(model) { !it.busy && it.plan?.action == Action.STEM_COLLECTIBLE_EDIT }
            val changes = hasAnyAncestor(hasTestTag("wallet-collectible-changes"))
            fun expectChange(value: String) {
                compose.onNode(hasText(value) and changes).performScrollTo().assertIsDisplayed()
            }
            for (value in listOf("Northern Light", "Northern Light II", "An evening study in cobalt and mint.",
                "Updated by the creator after the title moved.", "https://example.org/studio/original",
                "https://example.org/studio/revised", "https://example.org/studio/notes", "Palette", "Cobalt", "Mint", "No. 5")) {
                expectChange(if (value == "Palette") "Property · Palette" else value)
            }
            compose.onNodeWithText("Embedded artwork replaced").assertDoesNotExist()
            compose.onNodeWithText("Content changes").performScrollTo().assertIsDisplayed()
            capture("edit-review")
            compose.runOnUiThread { language.value = "zh-Hans"; dark.value = false }
            compose.onNodeWithText("内容变更").performScrollTo().assertIsDisplayed()
            compose.onAllNodes(hasText("修改前") and changes).onFirst().assertExists()
            compose.onAllNodes(hasText("修改后") and changes).onFirst().assertExists()
            capture("edit-review-zh")
            compose.runOnUiThread { fontScale.value = 1.5f }
            val oldName = compose.onNode(hasText("Northern Light") and changes).getUnclippedBoundsInRoot()
            val newName = compose.onNode(hasText("Northern Light II") and changes).getUnclippedBoundsInRoot()
            assertTrue(newName.top >= oldName.bottom)
            compose.runOnUiThread { language.value = "en-US"; dark.value = true; fontScale.value = null }
            val editReceipt = submit(model, Action.STEM_COLLECTIBLE_EDIT)
            assertEquals(originalDraft.id, editReceipt.collectibleEditDraftId)
            assertEquals(null, compose.runOnUiThread { model.collectibleEdit(editScope) })
            val updated = JSONObject(checkNotNull(editReceipt.collectible))
            assertEquals("1", updated.getString("revision"))
            assertEquals(seed, NativeCollectible.read(updated).seed)
            assertEquals(contentType, updated.getString("content_type_hash"))
            assertEquals(initial.getInt("image_size"), updated.getInt("image_size"))
            assertEquals(initial.getString("state_hash"), updated.getJSONObject("previous").getString("state_hash"))
            assertFalse(updated.getBoolean("image_changed"))
            click("Content changes", scroll = true)
            expectChange("Mint")
            expectChange("Cobalt")
            capture("edit-receipt")
            click("Back", scroll = true)

            restartCreator {
                WalletFiles(app).collectibleEdits(mapOf(editScope to originalDraft.copy(id = java.util.UUID.randomUUID().toString())))
            }
            compose.onNodeWithText("The artwork content changed on-chain. This draft uses an earlier revision.")
                .performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Review changes").assertDoesNotExist()
            compose.onNodeWithText("Discard draft").assertIsDisplayed()
            capture("draft-conflict")
            click("Discard draft")
            click("Discard")
            assertEquals(null, compose.runOnUiThread { model.collectibleEdit(editScope) })
            val replacement = File(directory, "artwork-replacement.png")
            val solid = Bitmap.createBitmap(128, 96, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(50, 160, 133)) }
            try { replacement.outputStream().use { check(solid.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
            finally { solid.recycle() }
            compose.runOnUiThread { picker.result = Uri.fromFile(replacement) }
            click("Choose artwork")
            waitFor(hasText("Choose artwork") and isEnabled())
            click("Review changes")
            await(model) { !it.busy && (it.plan?.action == Action.STEM_COLLECTIBLE_EDIT || it.error != null) }
            compose.runOnUiThread { check(model.plan?.action == Action.STEM_COLLECTIBLE_EDIT) { model.error.orEmpty() } }
            expectChange("Embedded artwork replaced")
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag("wallet-native-collectible-artwork") and changes).fetchSemanticsNodes().size == 2
            }
            capture("artwork-revision")
            val redrawReceipt = submit(model, Action.STEM_COLLECTIBLE_EDIT)
            val redrawn = JSONObject(checkNotNull(redrawReceipt.collectible))
            assertEquals("2", redrawn.getString("revision"))
            assertTrue(redrawn.getBoolean("image_changed"))
            assertEquals(updated.getString("state_hash"), redrawn.getJSONObject("previous").getString("state_hash"))
            assertFalse(redrawn.getJSONObject("previous").has("image"))
            click("Back")

            switch(1)
            open()
            compose.onNodeWithText("Northern Light II").assertIsDisplayed()
            compose.onNodeWithText("Updated by the creator after the title moved.").performScrollTo().assertIsDisplayed()
            fun verifyContentHistory() {
                val list = compose.onNodeWithTag("wallet-collectible-content-history")
                list.assertIsDisplayed()
                val newest = "collectible-content-${redrawReceipt.id}"
                val previous = "collectible-content-${editReceipt.id}"
                val issuance = "collectible-content-${created.id}"
                waitFor(hasTestTag(newest))
                val newestRow = compose.onNodeWithTag(newest)
                val previousRow = compose.onNodeWithTag(previous)
                newestRow.assertIsDisplayed()
                previousRow.assertIsDisplayed()
                assertTrue(newestRow.getUnclippedBoundsInRoot().top < previousRow.getUnclippedBoundsInRoot().top)
                compose.onNodeWithTag(issuance).assertIsDisplayed()
                compose.onNodeWithTag("collectible-content-${sent.id}").assertDoesNotExist()
            }
            click("Content history", scroll = true)
            verifyContentHistory()
            val latestChange = hasText("Artwork content updated") and hasClickAction() and
                hasAnyAncestor(hasTestTag("collectible-content-${redrawReceipt.id}"))
            compose.onNode(latestChange).performClick()
            compose.onNodeWithText(redrawReceipt.id).assertIsDisplayed()
            capture("holder-content-history-en")
            compose.runOnUiThread { language.value = "zh-Hans"; dark.value = false }
            compose.onNodeWithText("内容历史").assertIsDisplayed()
            compose.onNodeWithText("作品已发行").assertIsDisplayed()
            capture("holder-content-history-zh")
            compose.runOnUiThread { language.value = "en-US"; dark.value = true }
            compose.navigateUp("Asset")

            compose.runOnUiThread { model.addWatchedAccount("Artwork observer", RecipientChain.STEM, recipient) }
            await(model) { !it.busy && it.watchedAccounts.any { entry -> entry.name == "Artwork observer" } }
            compose.runOnUiThread {
                model.openWatchedAccount(model.watchedAccounts.single { it.name == "Artwork observer" }.key)
            }
            await(model) { !it.busy && it.watchSession?.entry?.name == "Artwork observer" }
            waitFor(hasText("Northern Light II") and hasClickAction())
            click("Northern Light II", scroll = true)
            click("Content history", scroll = true)
            verifyContentHistory()
            capture("watch-content-history-en")
            compose.navigateUp("Assets")
            compose.runOnUiThread { model.stopWatching() }
            await(model) { !it.busy && it.watchSession == null }
            compose.onNodeWithTag("wallet-native-collectible-detail").assertIsDisplayed()
            sendTo(creator)
            switch(0)
            open()
            click("Manage collectible", scroll = true)
            waitFor(hasText("Burn collectible") and hasClickAction() and isEnabled())
            click("Burn collectible", scroll = true)
            click("Review burn")
            val retired = JSONObject(checkNotNull(submit(model, Action.STEM_COLLECTIBLE_BURN).collectible))
            assertTrue(retired.getBoolean("retired") && retired.getString("released").toBigInteger().signum() > 0)
            assertEquals("2", retired.getString("revision"))
            assertEquals(redrawn.getInt("image_size"), retired.getInt("image_size"))
            click("Back")
            open()
            waitFor(hasText("Retired · Stem"))
            compose.onNodeWithText("Retired · Stem").assertIsDisplayed()
            compose.onNodeWithText("Send collectible").assertDoesNotExist()
            compose.onNodeWithText("Edit artwork content").assertDoesNotExist()
            waitFor(hasTestTag("wallet-native-collectible-artwork"))
            capture("retired")
        } finally {
            phrase.fill(0)
            compose.runOnUiThread { store.clear() }
            directory.deleteRecursively()
        }
    }

    private fun submit(model: WalletModel, action: Action): Receipt {
        await(model) { !it.busy && it.plan?.action == action }
        val id = compose.runOnUiThread { checkNotNull(model.plan).review.getString("id") }
        click("Sign and submit")
        await(model) { !it.busy && it.selectedReceipt == id && it.receipt(id)?.certified != null }
        return compose.runOnUiThread { checkNotNull(model.receipt(id)) }
    }

    private fun await(model: WalletModel, predicate: (WalletModel) -> Boolean) = compose.waitUntil(45_000) { compose.runOnUiThread { predicate(model) } }
    private fun waitFor(matcher: SemanticsMatcher) {
        try {
            compose.waitUntil(20_000) {
                compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() ||
                    compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (failure: Throwable) {
            val labels = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
                .fetchSemanticsNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
            capture("failure")
            throw AssertionError("Waiting for $matcher. Visible labels: ${labels.joinToString(" | ")}", failure)
        }
    }
    private fun field(label: String, text: String) = compose.onNodeWithTag("wallet-field:$label").performScrollTo().performTextReplacement(text)
    private fun click(label: String, scroll: Boolean = false) {
        val node = compose.onNode(hasText(label) and hasClickAction())
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performClick()
    }

    private fun hideKeyboard() {
        val window = compose.activity.window
        val decor = window.decorView
        val ime = WindowInsetsCompat.Type.ime()
        compose.runOnUiThread { WindowCompat.getInsetsController(window, decor).hide(ime) }
        compose.waitUntil(5_000) { compose.runOnUiThread { ViewCompat.getRootWindowInsets(decor)?.isVisible(ime) != true } }
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("stemCollectibleScreens") != "true") return
        compose.waitForIdle()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            assertEquals(1080, bitmap.width)
            assertEquals(2400, bitmap.height)
            assertEquals(1f, compose.activity.resources.configuration.fontScale)
            File(instrumentation.targetContext.filesDir, "collectible100-$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }
}
