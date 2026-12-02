package org.stem.wallet

import android.graphics.Bitmap
import android.content.res.Configuration
import android.net.Uri
import android.os.LocaleList
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

class WalletBackupFlowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun lockedRestoreReturnsToItsEntryAndCreatesASeparateWallet() {
        val context = instrumentation.targetContext
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "locked-restore").toFile()
        val app = isolatedApplication(context, root)
        val store = ViewModelStore()
        val language = mutableStateOf("en")
        try {
            val original = WalletFiles(app).apply { create(PHRASE, PASSWORD) }
            val originalLocation = WalletLibraryStore(app).activeLocation()
            val originalVault = File(originalLocation.directory, "wallet-v1")
            val initialVault = originalVault.readBytes()
            val model = compose.runOnUiThread { testWalletModel(app, store) }
            compose.setContent {
                val dark = language.value == "zh-Hant"
                val config = Configuration(compose.activity.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(language.value))
                }
                SideEffect {
                    val clear = android.graphics.Color.TRANSPARENT
                    val bars = if (dark) SystemBarStyle.dark(clear) else SystemBarStyle.light(clear, clear)
                    compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                }
                CompositionLocalProvider(LocalConfiguration provides config,
                    LocalResources provides compose.activity.createConfigurationContext(config).resources) {
                    StemTheme(dark = dark) { Wallet(model) }
                }
            }
            expect { model.exists && !model.unlocked && !model.busy }
            compose.onNodeWithText("Unlock wallet").assertIsDisplayed()
            capture("locked-restore-entry-light-en", originalSize = true)
            field("Password", PASSWORD)
            click("Restore wallet")
            expect { model.restoringWallet && !model.unlocked }
            compose.onNodeWithText("The restored wallet is added separately on this device.").assertIsDisplayed()
            listOf("Restore from backup file", "Use recovery phrase", "Restore from Google Drive",
                "Receive wallet from another device").forEach { compose.onNodeWithText(it).assertIsDisplayed() }
            compose.runOnUiThread { language.value = "zh-Hant" }
            compose.onNodeWithText("還原的錢包會獨立加入此裝置。").assertIsDisplayed()
            capture("locked-restore-methods-dark-hant", originalSize = true)
            compose.runOnUiThread { language.value = "en" }

            click("Restore from backup file")
            compose.onNodeWithText("Choose backup file").assertIsDisplayed()
            systemBack()
            compose.onNodeWithText("Use recovery phrase").assertIsDisplayed()
            click("Restore from Google Drive")
            compose.onNodeWithText("Connect Google Drive").assertIsDisplayed()
            systemBack()
            compose.onNodeWithText("Use recovery phrase").assertIsDisplayed()
            click("Receive wallet from another device")
            compose.onNodeWithText("Create receiving code").assertIsDisplayed()
            systemBack()
            click("Use recovery phrase")
            field("Recovery phrase", "abandon ".repeat(12).trim())
            field("Wallet name", "Recovered wallet")
            field("Password · 12 characters minimum", NEW_PASSWORD)
            field("Confirm password", NEW_PASSWORD)
            compose.onNode(hasText("Restore wallet") and hasClickAction()).assertIsNotEnabled()
            click("Back", scroll = true)
            compose.onNodeWithText("Use recovery phrase").assertIsDisplayed()
            systemBack()
            compose.onNodeWithText("Unlock wallet").assertIsDisplayed()
            compose.onNode(hasText("Unlock") and hasClickAction()).assertIsNotEnabled()
            assertArrayEquals(initialVault, originalVault.readBytes())

            click("Restore wallet")
            click("Use recovery phrase")
            val words = NativeWallet.run("mnemonic") as String
            field("Recovery phrase", words)
            field("Wallet name", "Recovered wallet")
            field("Password · 12 characters minimum", NEW_PASSWORD)
            field("Confirm password", NEW_PASSWORD)
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasText("Restore wallet") and hasClickAction() and isEnabled())
                    .fetchSemanticsNodes().size == 1
            }
            click("Restore wallet")
            expect { model.unlocked && !model.busy && model.walletLibrary.wallets.size == 2 }
            val recovered = WalletLibraryStore(app).load()
            assertEquals("Recovered wallet", recovered.library.current?.name)
            assertArrayEquals(words.toByteArray(), recovered.files.unlock(NEW_PASSWORD))
            assertArrayEquals(initialVault, originalVault.readBytes())
            assertArrayEquals(PHRASE, original.unlock(PASSWORD))
        } finally {
            compose.runOnUiThread { store.clear() }
            root.deleteRecursively()
        }
    }

    @Test
    fun settingsAndBackupsKeepTheirScrollPositionOnReturn() {
        val context = instrumentation.targetContext
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "settings-return").toFile()
        val app = isolatedApplication(context, root)
        val store = ViewModelStore()
        fun position(tag: String): Float {
            val scroll = hasAnyAncestor(hasTestTag(tag)) and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
            return compose.onNode(scroll, useUnmergedTree = true).fetchSemanticsNode()
                .config[SemanticsProperties.VerticalScrollAxisRange].value()
        }
        fun scrollTo(label: String) = compose.onNode(hasText(label) and hasClickAction()).performScrollTo()
        fun tab(label: String) = compose.onNodeWithTag("wallet-tab-$label").performSemanticsAction(SemanticsActions.OnClick)
        try {
            WalletFiles(app).create(PHRASE, PASSWORD)
            val model = compose.runOnUiThread { testWalletModel(app, store) }
            compose.setContent { Box(Modifier.height(500.dp)) { StemTheme { Wallet(model) } } }
            field("Password", PASSWORD)
            click("Unlock")
            expect { model.unlocked && !model.busy }
            tab("settings")
            scrollTo("Network")
            val settings = position("settings-page")
            assertTrue(settings > 0f)
            click("Network")
            compose.onNodeWithText("Import network profile").assertExists()
            systemBack()
            assertEquals(settings, position("settings-page"), 1f)
            tab("assets")
            tab("settings")
            assertEquals(settings, position("settings-page"), 1f)

            click("Backups & recovery", scroll = true)
            scrollTo("Check Google Drive backup")
            val backups = position("backup-home")
            assertTrue(backups > 0f)
            click("Check Google Drive backup")
            compose.onNodeWithText("Connect Google Drive").assertExists()
            systemBack()
            assertEquals(backups, position("backup-home"), 1f)
            systemBack()
            compose.onNodeWithTag("settings-page").assertIsDisplayed()
            click("Backups & recovery", scroll = true)
            assertEquals(backups, position("backup-home"), 1f)
        } finally {
            compose.runOnUiThread { store.clear() }
            root.deleteRecursively()
        }
    }

    @Test
    fun recoveryReminderTracksSavedCoverageInBothLanguages() {
        val context = instrumentation.targetContext
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "recovery-reminder").toFile()
        val app = isolatedApplication(context, root)
        val store = ViewModelStore()
        val reopenedStore = ViewModelStore()
        val picker = TestDocumentPicker()
        val language = mutableStateOf("zh-Hans")
        val file = File(root, "coverage.stembak")
        try {
            WalletFiles(app).create(PHRASE, PASSWORD)
            lateinit var model: WalletModel
            lateinit var reopened: WalletModel
            compose.runOnUiThread {
                val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                model = testWalletModel(app, store)
            }
            val active = mutableStateOf(model)
            compose.setContent {
                val languageConfig = Configuration(compose.activity.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(language.value))
                }
                val localized = compose.activity.createConfigurationContext(languageConfig).resources
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker,
                    LocalConfiguration provides languageConfig, LocalResources provides localized) {
                    StemTheme { key(active.value) { Wallet(active.value) } }
                }
            }
            field("密码", PASSWORD)
            click("解锁")
            expect { model.unlocked && !model.busy }
            compose.onNodeWithText("账户 1").assertIsDisplayed()
            compose.onNodeWithText("尚未记录加密备份").assertIsDisplayed()
            capture("recovery-missing-zh", originalSize = true)
            click("备份钱包")
            compose.onNodeWithTag("wallet-recovery-status").assertIsDisplayed()
            click("资产")
            compose.onNodeWithTag("wallet-recovery-reminder").assertIsDisplayed()
            click("备份钱包")
            click("创建加密备份")
            picker.result = Uri.fromFile(root)
            field("钱包密码", PASSWORD)
            click("选择保存位置")
            expect { picker.launches == 1 && !model.busy && model.error != null }
            compose.onNodeWithText("无法保存加密备份。请选择其他位置后重试。").performScrollTo().assertIsDisplayed()
            assertNull(WalletFiles(app).recoveryCopy())
            picker.result = Uri.fromFile(file)
            field("钱包密码", PASSWORD)
            click("选择保存位置")
            expect { model.backupSaved && model.recoveryChanges?.isEmpty() == true }
            val copy = checkNotNull(WalletFiles(app).recoveryCopy())
            assertEquals(BackupCopyMethod.FILE, copy.method)
            click("完成")
            compose.onNodeWithText("恢复备份已是最新").assertIsDisplayed()
            capture("recovery-current-zh", originalSize = true)
            click("资产")
            compose.onNodeWithTag("wallet-recovery-reminder").assertDoesNotExist()
            compose.runOnUiThread { model.renameAccount(0, "储蓄") }
            expect { model.recoveryChanges == listOf(BackupSection.ACCOUNTS) }
            compose.onNodeWithText("更新恢复备份").assertIsDisplayed()
            capture("recovery-outdated-assets-zh", originalSize = true)
            click("备份钱包")
            val formatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
                .withZone(ZoneId.systemDefault())
            compose.onNodeWithText(formatter.withLocale(LocaleList.forLanguageTags("zh-Hans")[0]).format(copy.savedAt)).assertIsDisplayed()
            compose.onNodeWithText("自备份以来的变更").assertIsDisplayed()
            compose.onNodeWithText("账户").assertIsDisplayed()
            capture("recovery-outdated-zh", originalSize = true)
            compose.runOnUiThread { language.value = "en" }
            compose.onNodeWithText("Update your recovery copy").assertIsDisplayed()
            compose.onNodeWithText("Changed since this backup").assertIsDisplayed()
            compose.onNodeWithText("Accounts").assertIsDisplayed()
            compose.onNodeWithText(formatter.withLocale(java.util.Locale.ENGLISH).format(copy.savedAt)).assertIsDisplayed()
            capture("recovery-outdated-en", originalSize = true)

            compose.runOnUiThread {
                reopened = testWalletModel(app, reopenedStore)
                active.value = reopened
            }
            field("Password", PASSWORD)
            click("Unlock")
            expect { reopened.unlocked && reopened.recoveryChanges == listOf(BackupSection.ACCOUNTS) }
            compose.onNodeWithTag("wallet-recovery-reminder").assertIsDisplayed()
        } finally {
            compose.runOnUiThread {
                store.clear()
                reopenedStore.clear()
            }
            root.deleteRecursively()
        }
    }

    @Test
    fun encryptedFileMovesAReviewedWalletToIndependentStorage() {
        val context = instrumentation.targetContext
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "portable-wallet").toFile()
        val source = isolatedApplication(context, File(root, "source"))
        val destination = isolatedApplication(context, File(root, "destination"))
        val sourceStore = ViewModelStore()
        val destinationStore = ViewModelStore()
        val file = File(root, "wallet.stembak")
        val profile = testWalletProfile("Backup test network")
        val accounts = WalletAccounts.initial.rename(0, "Everyday").add("Savings")
        val nativeAddress = NativeWallet.json("account", profile, PHRASE).getString("ckb")
        val contacts = listOf(SavedRecipient("${testHash("01")}/${testHash("04")}", RecipientChain.CKB, nativeAddress, "My desk"))
        val watched = listOf(WatchAccount.create("Treasury monitor", RecipientChain.CKB, nativeAddress, profile))
        val spaceBody = JSONObject().put("profile", profile).put("definition", JSONObject().put("format", SPACE_FORMAT)
            .put("genesis", testHash("01")).put("name", "Private reserve").put("members", JSONArray(listOf(nativeAddress)))
            .put("threshold", 1).put("unlock_at", 0))
        val spaces = listOf(SharedSpace.read(NativeWallet.json("space_policy", spaceBody)))
        val picker = TestDocumentPicker()
        try {
            val network = "${testHash("01")}/${testHash("04")}"
            val artwork = writeSporeTestCover(File(root, "cover.png"))
            val carried = JSONObject().put("mime", "image/png").put("content", "0x" + artwork.readBytes().toHexString())
            val decoded = readSporeArtwork(carried, 1600) as ArtworkContent.Picture
            assertEquals(560, decoded.bitmap.width)
            carried.put("mime", "text/html")
            assertEquals(ArtworkContent.Unsupported("text/html"), readSporeArtwork(carried, 1600))
            val image = readLocalAssetCover(context.contentResolver, Uri.fromFile(artwork))
            val showcase = AssetShowcase(listOf(AssetPin(network, 1, ShowcaseKind.SPORE, testHash("47"))),
                listOf(AssetCover(network, ShowcaseKind.SPORE, testHash("47"), image),
                    AssetCover(network, ShowcaseKind.NATIVE_COLLECTIBLE, testHash("47"), image)))
            val disk = WalletFiles(source)
            disk.create(PHRASE, PASSWORD)
            disk.accounts(accounts)
            disk.contacts(contacts)
            disk.watchedAccounts(watched)
            disk.spaces(SpaceBook(spaces))
            disk.showcase(showcase)
            disk.profile(profile)
            lateinit var sourceModel: WalletModel
            lateinit var destinationModel: WalletModel
            compose.runOnUiThread {
                val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                sourceModel = testWalletModel(source, sourceStore)
                destinationModel = testWalletModel(destination, destinationStore)
            }
            val active = mutableStateOf(sourceModel)
            compose.setContent {
                StemTheme {
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                        key(active.value) { Wallet(active.value) }
                    }
                }
            }
            field("Password", PASSWORD)
            click("Unlock")
            expect { sourceModel.unlocked && !sourceModel.busy }
            compose.onNodeWithTag("wallet-tab-settings").performSemanticsAction(SemanticsActions.OnClick)
            click("Backups & recovery")
            capture("backups")
            click("Create encrypted backup")
            capture("export")
            field("Wallet password", "An incorrect password")
            click("Choose where to save")
            expect { !sourceModel.busy && sourceModel.error?.contains("Incorrect password") == true }
            assertEquals(0, picker.launches)
            assertFalse(file.exists())

            field("Wallet password", PASSWORD)
            click("Choose where to save")
            expect { picker.launches == 1 && !sourceModel.busy && !sourceModel.backupReady }
            assertFalse(file.exists())
            assertNull(WalletFiles(source).recoveryCopy())

            picker.result = Uri.fromFile(file)
            field("Wallet password", PASSWORD)
            click("Choose where to save")
            expect { sourceModel.backupSaved }
            compose.onNodeWithText("Backup saved").assertIsDisplayed()
            val encrypted = file.readBytes()
            val visible = encrypted.toString(Charsets.UTF_8)
            assertFalse(visible.contains(PHRASE.toString(Charsets.UTF_8)))
            assertFalse(visible.contains("Savings"))
            assertFalse(visible.contains("My desk"))
            assertFalse(visible.contains("Treasury monitor"))
            assertFalse(visible.contains("Private reserve"))
            assertFalse(visible.contains(image))
            assertTrue(encrypted.size <= WalletBackup.MAX_BYTES)

            click("Done")
            compose.runOnUiThread { sourceModel.renameAccount(1, "Investments") }
            expect { !sourceModel.busy && sourceModel.accounts.selected.name == "Investments" }
            click("Check a backup file")
            val foreign = File(root, "other-wallet.stembak")
            val otherPhrase = (NativeWallet.run("mnemonic") as String).toByteArray()
            try { foreign.writeBytes(WalletBackup.encode(otherPhrase, BackupContents(accounts, contacts, profile), PASSWORD)) }
            finally { otherPhrase.fill(0) }
            picker.result = Uri.fromFile(foreign)
            click("Choose backup file")
            field("Backup file password", PASSWORD)
            click("Open backup")
            expect { !sourceModel.busy && sourceModel.error == "This backup belongs to another wallet" }
            assertNull(sourceModel.backupReview)

            picker.result = Uri.fromFile(file)
            click("Choose a different file")
            field("Backup file password", PASSWORD)
            click("Open backup")
            expect { sourceModel.backupReview?.accounts == 2 }
            assertEquals(BackupCopyMethod.CHECKED, WalletFiles(source).recoveryCopy()?.method)
            compose.onNodeWithText("Backup verified").assertIsDisplayed()
            compose.onNodeWithText("Changed since this backup").performScrollTo().assertIsDisplayed()
            assertEquals(listOf(BackupSection.ACCOUNTS), compose.runOnUiThread { sourceModel.backupReview?.changedSections })
            capture("check")
            click("Done")

            compose.runOnUiThread { active.value = destinationModel }
            click("Restore wallet")
            click("Restore from backup file")
            picker.result = Uri.fromFile(file)
            click("Choose backup file")
            field("Backup file password", PASSWORD)
            click("Open backup")
            expect { destinationModel.backupReview?.accounts == 2 }
            compose.onNodeWithText("Review backup").assertIsDisplayed()
            compose.onNodeWithText("Savings").assertIsDisplayed()
            assertEquals(1, compose.runOnUiThread { destinationModel.backupReview?.watchedAccounts })
            assertEquals(1, compose.runOnUiThread { destinationModel.backupReview?.spaces })
            assertEquals(1, compose.runOnUiThread { destinationModel.backupReview?.pinnedAssets })
            assertEquals(2, compose.runOnUiThread { destinationModel.backupReview?.localCovers })
            capture("restore-review")
            assertFalse(WalletFiles(destination).exists())

            val changed = encrypted.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
            file.writeBytes(changed)
            field("New wallet password · 12 characters minimum", NEW_PASSWORD)
            field("Confirm new wallet password", NEW_PASSWORD)
            click("Restore this wallet")
            expect { !destinationModel.busy && destinationModel.error?.contains("backup file changed") == true }
            assertFalse(WalletFiles(destination).exists())

            file.writeBytes(encrypted)
            click("Restore this wallet")
            expect { destinationModel.unlocked && !destinationModel.busy }
            val restored = WalletFiles(destination)
            assertEquals(accounts, restored.accounts())
            assertEquals(contacts, restored.contacts())
            assertEquals(watched, restored.watchedAccounts())
            assertEquals(spaces, restored.spaces().spaces)
            assertEquals(showcase, restored.showcase())
            assertEquals(setOf(testHash("47")), compose.runOnUiThread { destinationModel.pinnedAssets(ShowcaseKind.SPORE) })
            assertEquals(image, compose.runOnUiThread { destinationModel.assetCover(ShowcaseKind.NATIVE_COLLECTIBLE, testHash("47")) })
            assertEquals(profile.toString(), restored.profile()?.toString())
            assertEquals(BackupCopyMethod.RESTORED, restored.recoveryCopy()?.method)
            assertFalse(runCatching { restored.unlock(PASSWORD) }.isSuccess)
            val reopened = restored.unlock(NEW_PASSWORD)
            try { assertArrayEquals(PHRASE, reopened) } finally { reopened.fill(0) }
            assertArrayEquals(encrypted, file.readBytes())
        } finally {
            compose.runOnUiThread {
                sourceStore.clear()
                destinationStore.clear()
            }
            root.deleteRecursively()
        }
    }

    @Test
    fun recoverySettingsRequirePasswordAndRestoreToSeparateWallet() {
        val context = instrumentation.targetContext
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "recovery-settings").toFile()
        val app = isolatedApplication(context, root)
        val store = ViewModelStore()
        val picker = TestDocumentPicker()
        val language = mutableStateOf("zh-Hans")
        val profile = testWalletProfile("Recovery settings test network")
        val originalPhrase = PHRASE.toString(Charsets.UTF_8).replaceFirst(" ", "\n").replaceFirst(" ", "  ").toByteArray()
        val incomingPhrase = (NativeWallet.run("mnemonic") as String).toByteArray()
        try {
            val original = WalletFiles(app).apply {
                create(originalPhrase, PASSWORD)
                accounts(WalletAccounts.initial.rename(0, "Original account"))
            }
            val backup = File(root, "recover.stembak").apply {
                writeBytes(WalletBackup.encode(incomingPhrase,
                    BackupContents(WalletAccounts.initial.rename(0, "Restored account"), emptyList(), profile), PASSWORD))
            }
            val model = compose.runOnUiThread {
                val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                testWalletModel(app, store)
            }
            compose.setContent {
                val dark = language.value != "en"
                val config = Configuration(compose.activity.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(language.value))
                }
                val localized = compose.activity.createConfigurationContext(config).resources
                val view = LocalView.current
                SideEffect {
                    WindowCompat.getInsetsController(compose.activity.window, view).apply {
                        isAppearanceLightStatusBars = !dark
                        isAppearanceLightNavigationBars = !dark
                    }
                }
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker,
                    LocalConfiguration provides config, LocalResources provides localized) {
                    StemTheme(dark = dark) { Wallet(model) }
                }
            }
            field("密码", PASSWORD)
            click("解锁")
            expect { model.unlocked && !model.busy }
            compose.onNodeWithTag("wallet-tab-settings").performSemanticsAction(SemanticsActions.OnClick)
            click("备份与恢复", scroll = true)
            capture("recovery-settings-zh", originalSize = true)
            click("查看助记词", scroll = true)
            capture("phrase-password-zh", originalSize = true)
            field("钱包密码", "wrong password")
            click("查看助记词")
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasText("密码错误或钱包文件已损坏")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("wallet-recovery-words").assertDoesNotExist()

            field("钱包密码", PASSWORD)
            click("查看助记词")
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasText("隐藏助记词")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("12. about").assertIsDisplayed()
            click("隐藏助记词")
            compose.onNodeWithTag("wallet-recovery-words").assertDoesNotExist()
            field("钱包密码", PASSWORD)
            click("查看助记词")
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasText("隐藏助记词")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.onNodeWithTag("wallet-recovery-words").assertDoesNotExist()
            compose.onNode(hasText("查看助记词") and hasClickAction()).assertIsNotEnabled()

            compose.runOnUiThread { language.value = "en" }
            click("Backups")
            click("Restore wallet", scroll = true)
            listOf("Restore from backup file", "Use recovery phrase", "Restore from Google Drive",
                "Receive wallet from another device").forEach { compose.onNodeWithText(it).assertIsDisplayed() }
            capture("settings-restore-methods-light-en", originalSize = true)
            compose.runOnUiThread { language.value = "zh-Hans" }
            click("从另一台设备接收钱包")
            compose.onNodeWithText("创建接收码").assertIsDisplayed()
            capture("settings-restore-device-dark-hans", originalSize = true)
            systemBack()
            compose.runOnUiThread { language.value = "en" }
            click("Use recovery phrase")
            field("Recovery phrase", "abandon ".repeat(12).trim())
            field("Password · 12 characters minimum", NEW_PASSWORD)
            field("Confirm password", NEW_PASSWORD)
            compose.onNode(hasText("Restore wallet") and hasClickAction()).assertIsNotEnabled()
            systemBack()
            expect { model.unlocked && model.walletLibrary.active == WalletLibrary.LEGACY }
            click("Restore from backup file")
            picker.result = Uri.fromFile(backup)
            click("Choose backup file")
            field("Backup file password", PASSWORD)
            click("Open backup")
            expect { !model.busy && model.backupReview?.selectedAccount?.name == "Restored account" }
            click("Restore wallet")
            expect { model.unlocked && model.backupReview == null && model.walletLibrary.active == WalletLibrary.LEGACY }
            click("Restore from backup file")
            picker.result = Uri.fromFile(backup)
            click("Choose backup file")
            field("Backup file password", PASSWORD)
            click("Open backup")
            expect { !model.busy && model.backupReview != null }
            field("Wallet name", "Restored wallet")
            field("New wallet password · 12 characters minimum", NEW_PASSWORD)
            field("Confirm new wallet password", PASSWORD)
            compose.onNode(hasText("Restore this wallet") and hasClickAction()).assertIsNotEnabled()
            field("Confirm new wallet password", NEW_PASSWORD)
            click("Restore this wallet")
            expect { !model.busy && model.unlocked && model.walletLibrary.current?.name == "Restored wallet" }
            assertEquals(2, model.walletLibrary.wallets.size)
            assertEquals("Original account", original.accounts().selected.name)
            val reopenedPhrase = original.unlock(PASSWORD)
            val restoredPhrase = WalletFiles(app).unlock(NEW_PASSWORD)
            try {
                assertArrayEquals(originalPhrase, reopenedPhrase)
                assertArrayEquals(incomingPhrase, restoredPhrase)
            } finally {
                reopenedPhrase.fill(0)
                restoredPhrase.fill(0)
            }
            val fileSlot = model.walletLibrary.active
            compose.onNodeWithTag("wallet-tab-settings").performSemanticsAction(SemanticsActions.OnClick)
            click("Backups & recovery", scroll = true)
            click("Restore wallet", scroll = true)
            click("Use recovery phrase")
            val words = NativeWallet.run("mnemonic") as String
            field("Recovery phrase", words)
            field("Wallet name", "Phrase wallet")
            field("Password · 12 characters minimum", NEW_PASSWORD)
            field("Confirm password", NEW_PASSWORD)
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasText("Restore wallet") and hasClickAction() and isEnabled()).fetchSemanticsNodes().size == 1
            }
            expect { model.unlocked && model.walletLibrary.active == fileSlot }
            click("Restore wallet")
            expect { !model.busy && model.unlocked && model.walletLibrary.current?.name == "Phrase wallet" }
            assertEquals(3, model.walletLibrary.wallets.size)
            assertTrue(model.walletLibrary.wallets.any { it.id == fileSlot })
            assertEquals("Original account", original.accounts().selected.name)
            val restoredFromWords = WalletFiles(app).unlock(NEW_PASSWORD)
            try { assertArrayEquals(words.toByteArray(), restoredFromWords) } finally { restoredFromWords.fill(0) }
        } finally {
            originalPhrase.fill(0)
            incomingPhrase.fill(0)
            compose.runOnUiThread { store.clear() }
            root.deleteRecursively()
        }
    }

    @Test
    fun interruptedRestoreDropsOnlyUncommittedPreferences() {
        val context = instrumentation.targetContext
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "interrupted-backup").toFile()
        try {
            val app = isolatedApplication(context, root)
            val accounts = WalletAccounts.initial.add("Savings")
            WalletFiles(app).also { files ->
                files.accounts(accounts)
                files.profile(testWalletProfile("Backup test network"))
            }
            val marker = File(root, "wallet-restore-staged-v1")
            marker.writeBytes(byteArrayOf(1))
            val restarted = WalletFiles(app)
            assertFalse(restarted.exists())
            assertEquals(WalletAccounts.initial, restarted.accounts())
            assertNull(restarted.profile())

            restarted.restore(PHRASE, PASSWORD, BackupContents(accounts, emptyList(), testWalletProfile("Backup test network")))
            marker.writeBytes(byteArrayOf(1))
            val committed = WalletFiles(app)
            assertTrue(committed.exists())
            assertEquals(accounts, committed.accounts())
            assertEquals("Backup test network", committed.profile()?.getString("name"))
            assertFalse(marker.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    private fun click(text: String, scroll: Boolean = false) {
        val node = compose.onNode(hasText(text) and hasClickAction())
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun field(label: String, text: String) = compose.onNodeWithTag("wallet-field:$label").performTextReplacement(text)

    private fun systemBack() {
        compose.waitForIdle()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
    }

    private fun expect(condition: () -> Boolean) {
        compose.waitUntil(15_000) { compose.runOnUiThread(condition) }
    }

    private fun capture(name: String, originalSize: Boolean = false) {
        if (InstrumentationRegistry.getArguments().getString("stemBackupScreens") != "true") return
        compose.waitForIdle()
        SystemClock.sleep(250)
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            if (originalSize) {
                assertEquals(1080, bitmap.width)
                assertEquals(2400, bitmap.height)
                assertEquals(1f, compose.activity.resources.configuration.fontScale)
            }
            val output = File(instrumentation.targetContext.filesDir, "backup-$name.png")
            output.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        val PHRASE = ("abandon ".repeat(11) + "about").toByteArray()
        const val PASSWORD = "Synthetic backup fixture"
        const val NEW_PASSWORD = "Synthetic restored wallet"
    }
}
