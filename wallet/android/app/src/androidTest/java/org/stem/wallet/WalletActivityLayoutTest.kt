package org.stem.wallet

import android.app.UiAutomation
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URI

class WalletActivityLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun vaultInvitationResumesAfterUnlockAndSavesOnlyAfterReview() {
        assumeTrue(fixtureWallet != null)
        val test = InstrumentationRegistry.getInstrumentation()
        val saved = WalletLibraryStore(test.targetContext).load()
        val profile = checkNotNull(saved.profile)
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        val signers = try {
            (0..1).map { index ->
                val body = JSONObject().put("profile", profile).put("account_index", index)
                NativeWallet.json("account", body, phrase).getString("ckb")
            }
        } finally {
            phrase.fill(0)
        }
        val definition = JSONObject().put("format", SPACE_FORMAT)
            .put("genesis", profile.getJSONObject("ckb").getString("genesis"))
            .put("name", "Letterpress vault").put("members", JSONArray(signers)).put("threshold", 2).put("unlock_at", 0)
        val policy = SharedSpace.read(NativeWallet.json("space_policy", JSONObject().put("profile", profile).put("definition", definition)))
        val link = SpaceInvitationLink.encode(definition)
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[WalletModel::class.java] }
        val previousOrientation = compose.runOnUiThread { compose.activity.requestedOrientation }
        val previousLanguage = AppCompatDelegate.getApplicationLocales()
        fun waitForText(label: String) = compose.waitUntil(15_000) {
            compose.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty()
        }
        fun awaitPreview() = compose.waitUntil(15_000) {
            compose.runOnUiThread { !model.busy && model.spaceImport?.space?.id == policy.id }
        }
        try {
            orient(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, Configuration.ORIENTATION_PORTRAIT)
            startInEnglish()
            compose.runOnUiThread {
                val activity = compose.activity
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).addCategory(Intent.CATEGORY_BROWSABLE)
                    .setPackage(activity.packageName))
            }
            waitForText("Unlock to review a space invitation.")
            compose.onNodeWithText(policy.name).assertDoesNotExist()
            capture("vault-invitation-locked", landscape = false)
            compose.onNodeWithTag("wallet-field:Password").performTextReplacement(PASSWORD)
            click("Unlock")
            waitForText("Review invitation")
            click("Review invitation")
            awaitPreview()
            assertTrue(compose.runOnUiThread { model.sharedSpaces.isEmpty() })
            compose.onNodeWithText(policy.address).assertIsDisplayed()
            capture("vault-invitation-en", landscape = false)
            click("Back")
            waitForText("Review invitation")
            assertEquals(link, compose.runOnUiThread { model.pendingSpaceLink })
            click("Review invitation")
            awaitPreview()
            language("zh-Hans")
            waitForText("保存共享空间")
            compose.onNodeWithText("所需批准人数").assertIsDisplayed()
            capture("vault-invitation-zh", landscape = false)
            click("保存共享空间")
            compose.waitUntil(15_000) {
                compose.runOnUiThread { model.sharedSpaces.singleOrNull()?.id == policy.id && model.pendingSpaceLink == null }
            }
            assertEquals(policy.id, saved.files.spaces().spaces.single().id)
        } finally {
            compose.runOnUiThread {
                model.lock()
                compose.activity.requestedOrientation = previousOrientation
                AppCompatDelegate.setApplicationLocales(previousLanguage)
            }
        }
    }

    @Test
    fun surfacesAndResolvesEncryptedPeerApprovals() {
        val test = InstrumentationRegistry.getInstrumentation()
        val relay = InstrumentationRegistry.getArguments().getString("stemApprovalRelay")
        assumeTrue(fixtureWallet != null && !relay.isNullOrBlank())
        val origin = checkNotNull(relay)
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[WalletModel::class.java] }
        val previousOrientation = compose.runOnUiThread { compose.activity.requestedOrientation }
        val saved = WalletLibraryStore(test.targetContext).load()
        check(saved.library.active == fixtureWallet)
        val profile = checkNotNull(saved.profile)
        val inviter = PeerPairing.start(origin)
        val invite = PeerPairing.invite(inviter.invitation, origin)
        val joiner = PeerPairing.join(inviter.invitation, origin)
        val source = checkNotNull(PeerPairing.candidate(inviter.copy(reply = joiner.reply), invite))
        val destination = checkNotNull(PeerPairing.candidate(joiner, invite))
        val outgoing = PairedPeer(source.id, "Signing phone", source.root, source.role)
        val incoming = PairedPeer(destination.id, "Studio laptop", destination.root, destination.role)
        val mailbox = PeerPairing.inbox(outgoing, outgoing.role.other)
        val adapter = PeerRelay(origin)
        val proposer = "legal winner thank year wave sausage worth useful legal winner thank yellow".toByteArray()
        val payee = ("abandon ".repeat(11) + "about").toByteArray()
        val proposal = try {
            testOfflineVaultProposal(profile, "Studio vault", "Studio equipment", proposer, payee).second
        } finally {
            proposer.fill(0)
            payee.fill(0)
        }
        fun upload(message: PeerMessage) {
            val envelope = JSONObject().put("format", "stem-peer-space-1").put("proposal", JSONObject(proposal.packet))
            adapter.message(mailbox, message, PeerPairing.seal(outgoing, message, envelope.toString().toByteArray()))
        }
        val spaces = hasTestTag("wallet-tab-settings")
        fun badge(description: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, description)
        fun expectBadge(description: String) {
            compose.waitUntil(15_000) { compose.onAllNodes(spaces and badge(description)).fetchSemanticsNodes().size == 1 }
            compose.onNode(spaces).assert(badge(description)).assertIsDisplayed()
        }
        val englishBadge = "1 pending request from paired devices"
        val chineseBadge = "1 条来自已配对设备的待处理请求"
        try {
            orient(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, Configuration.ORIENTATION_PORTRAIT)
            startInEnglish()
            saved.files.peers(PeerBook(relay = origin, peers = listOf(incoming)))
            val request = PeerPairing.newMessage()
            upload(request)
            compose.onNode(spaces).assertDoesNotExist()
            compose.onNodeWithTag("wallet-field:Password").performTextReplacement(PASSWORD)
            click("Unlock")
            expectBadge(englishBadge)
            capture("peer-navigation-en", landscape = false)

            orient(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, Configuration.ORIENTATION_LANDSCAPE)
            compose.onNodeWithTag("wallet-navigation-rail").assertIsDisplayed()
            expectBadge(englishBadge)
            capture("peer-navigation-wide-en", landscape = true)
            orient(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, Configuration.ORIENTATION_PORTRAIT)

            tap("wallet-tab-settings")
            compose.onNodeWithTag("wallet-open-spaces").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            compose.onNode(spaces).assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
            click("Approval inbox · 1")
            val requestTag = "peer-message-${request.id}"
            val row = compose.onNodeWithTag(requestTag)
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasTestTag(requestTag) and hasText("Studio equipment")).fetchSemanticsNodes().isNotEmpty()
            }
            row.assertTextContains("From Studio laptop").assertTextContains("Expires", substring = true)
            capture("peer-inbox-en", landscape = false)
            tap(requestTag)
            compose.waitUntil(15_000) { compose.runOnUiThread { !model.busy && model.peerReview?.proposal?.id == proposal.id } }
            click("Approval inbox")
            language("zh-Hans")
            row.assertTextContains("来自 Studio laptop").assertTextContains("到期", substring = true)
            capture("peer-inbox-zh", landscape = false)
            click("忽略")
            click("忽略请求")
            compose.onNodeWithText("没有待处理的审批。").assertIsDisplayed()
            compose.navigateUp("共享空间")
            tap("wallet-tab-assets")
            compose.onNode(spaces).assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
            compose.waitUntil(15_000) { adapter.list(mailbox).isEmpty() }

            upload(PeerPairing.newMessage().copy(expires = peerNow() + 9))
            expectBadge(chineseBadge)
            capture("peer-navigation-zh", landscape = false)
            compose.waitUntil(15_000) { compose.onAllNodes(spaces and badge(chineseBadge)).fetchSemanticsNodes().isEmpty() }
            compose.onNode(spaces).assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))

            val approval = PeerPairing.newMessage()
            upload(approval)
            expectBadge(chineseBadge)
            tap("wallet-tab-settings")
            compose.onNodeWithTag("wallet-open-spaces").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            click("审批收件箱 · 1")
            val approvalTag = "peer-message-${approval.id}"
            awaitTag(approvalTag)
            tap(approvalTag)
            compose.waitUntil(15_000) { compose.runOnUiThread { !model.busy && model.peerReview?.proposal?.id == proposal.id } }
            compose.onNodeWithText("金额").assertIsDisplayed()
            compose.onNodeWithText("收款人").assertIsDisplayed()
            compose.onNodeWithText("已获 1 人批准，需 2 人").assertIsDisplayed()
            capture("peer-review-zh", landscape = false)
            compose.onNodeWithText("网络手续费").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("钱包审批截止时间").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("交易详情").performScrollTo().assertIsDisplayed()
            click("交易详情")
            compose.onNodeWithText("交易 ID").performScrollTo().assertIsDisplayed()
            click("审批并回传")
            compose.waitUntil(15_000) {
                compose.runOnUiThread {
                    !model.busy && model.pendingPeerApprovals.isEmpty() && model.peerReview == null &&
                        model.peerDevices?.pendingDeliveries == 0 && model.sharedProposals.singleOrNull()?.approvals == 2
                }
            }
            val replyMailbox = PeerPairing.inbox(outgoing, outgoing.role)
            val reply = adapter.list(replyMailbox).single()
            val encrypted = checkNotNull(adapter.message(replyMailbox, reply))
            val envelope = JSONObject(PeerPairing.open(outgoing, reply, encrypted).toString(Charsets.UTF_8))
            assertEquals(approval.id, envelope.getString("reply_to"))
            val returned = SpaceProposal.read(NativeWallet.json("space_inspect",
                JSONObject().put("profile", profile).put("packet", envelope.getJSONObject("proposal"))))
            assertEquals(proposal.id, returned.id)
            assertEquals(2, returned.approvals)
            assertTrue(compose.runOnUiThread { model.spaceReceipt(proposal) == null })
            compose.onNodeWithText("可以广播").assertIsDisplayed()
            compose.navigateUp("共享空间")
            tap("wallet-tab-assets")
            compose.onNode(spaces).assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
        } finally {
            compose.runOnUiThread {
                model.lock()
                compose.activity.requestedOrientation = previousOrientation
            }
            language("")
        }
    }

    @Test
    fun switchesAccountsFromActivityAndLoadsOnlyTheNewScope() {
        assumeTrue(fixtureWallet != null)
        val rpc = "http://$fixtureHost:${InstrumentationRegistry.getArguments().getString("stemRecheckCkbPort")}"
        val originalOrientation = compose.runOnUiThread { compose.activity.requestedOrientation }
        val workshop = testHash("74")
        val savings = testHash("75")
        val watched = testHash("76")
        val timeline = compose.onNodeWithTag("wallet-activity")
        fun search(value: String) {
            compose.setActivityFiltersVisible(true)
            timeline.performScrollToNode(hasTestTag("wallet-field:Find activity"))
            compose.onNodeWithTag("wallet-field:Find activity").performTextReplacement(value)
            timeline.performScrollToNode(hasTestTag("activity-search-transaction"))
            tap("activity-search-transaction")
            waitForKeyboardToHide()
        }
        fun assertSearch(value: String) {
            timeline.performScrollToNode(hasTestTag("activity-active-transaction-id"))
            compose.onNodeWithTag("activity-active-transaction-id").assertTextContains(value)
        }
        fun selectAccount(tag: String) {
            tap("wallet-account-picker")
            awaitTag("wallet-account-sheet")
            tap(tag)
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasTestTag("wallet-account-sheet")).fetchSemanticsNodes().isEmpty()
            }
            awaitTag("wallet-activity")
        }
        fun expectNoMatches() {
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasText("No matching transactions.")).fetchSemanticsNodes().isNotEmpty()
            }
            timeline.performScrollToNode(hasText("No matching transactions."))
        }
        try {
            fixtureRpc(rpc, "test_activity_accounts", JSONArray().put(checkNotNull(scopeTags)))
            orient(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, Configuration.ORIENTATION_PORTRAIT)
            startInEnglish()
            compose.onNodeWithTag("wallet-field:Password").performTextReplacement(PASSWORD)
            click("Unlock")
            awaitTag("wallet-tab-activity")
            tap("wallet-tab-activity")
            compose.chooseActivityFilter("activity-filter-ckb", keepOpen = true)
            compose.chooseActivityFilter("activity-direction-in", keepOpen = true)
            search(workshop)
            awaitTag("chain-CKB-$workshop")
            timeline.performScrollToNode(hasTestTag("chain-CKB-$workshop"))
            tap("chain-CKB-$workshop")
            compose.onNodeWithText(workshop).assertIsDisplayed()

            selectAccount("wallet-account-1")
            compose.onNodeWithTag("wallet-account-picker").assertTextContains("储蓄")
            compose.onNodeWithTag("activity-filter-summary").assertTextContains("CKB", substring = true)
            assertSearch(workshop)
            expectNoMatches()
            compose.onNodeWithTag("chain-CKB-$workshop").assertDoesNotExist()
            capture("switch-signer-search-en", landscape = false)
            search(savings)
            timeline.performScrollToNode(hasTestTag("chain-CKB-$savings"))
            compose.onNodeWithTag("chain-CKB-$savings").assertTextContains("CKB")
            compose.onNodeWithTag("receipt-${testHash("73")}").assertDoesNotExist()

            selectAccount("wallet-watch-${checkNotNull(watchKey)}")
            compose.onNodeWithTag("read-only-wallet").assertIsDisplayed()
            compose.onNodeWithTag("wallet-account-picker").assertTextContains("Watch desk")
            assertSearch(savings)
            expectNoMatches()
            compose.onNodeWithTag("chain-CKB-$savings").assertDoesNotExist()
            search(watched)
            timeline.performScrollToNode(hasTestTag("chain-CKB-$watched"))
            compose.onNodeWithTag("chain-CKB-$watched").assertTextContains("CKB")
            selectAccount("wallet-account-1")
            compose.onNodeWithTag("read-only-wallet").assertDoesNotExist()
            assertSearch(savings)
            awaitTag("chain-CKB-$savings")
            timeline.performScrollToNode(hasTestTag("chain-CKB-$savings"))
            compose.onNodeWithTag("chain-CKB-$watched").assertDoesNotExist()
            timeline.performScrollToNode(hasTestTag("activity-clear-transaction"))
            tap("activity-clear-transaction")
            timeline.performScrollToIndex(0)
            language("zh-Hans")
            compose.onNode(hasText("交易动态") and hasAnyAncestor(hasTestTag("wallet-activity"))).assertIsDisplayed()
            compose.onNodeWithTag("wallet-account-picker").assertTextContains("储蓄")
            capture("switch-signer-zh", landscape = false)
            tap("wallet-account-picker")
            awaitTag("wallet-account-sheet")
            capture("switch-picker-zh", landscape = false)
        } finally {
            fixtureRpc(rpc, "test_activity_accounts", JSONArray().put(JSONObject()))
            compose.runOnUiThread { compose.activity.requestedOrientation = originalOrientation }
            language("")
        }
    }

    @Test
    fun showsAssetsAndOpensReceiveEvenWhenTheCkbNodeCatchesUp() {
        assumeTrue(fixtureWallet != null)
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[WalletModel::class.java] }
        val originalAppearance = compose.runOnUiThread { model.appearance }
        val originalOrientation = compose.runOnUiThread { compose.activity.requestedOrientation }
        val rpc = "http://$fixtureHost:${InstrumentationRegistry.getArguments().getString("stemRecheckCkbPort")}"
        try {
            orient(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, Configuration.ORIENTATION_PORTRAIT)
            startInEnglish()
            compose.runOnUiThread { model.selectAppearance(WalletAppearance.LIGHT) }
            compose.onNodeWithTag("wallet-field:Password").performTextReplacement(PASSWORD)
            click("Unlock")
            compose.waitUntil(15_000) { compose.runOnUiThread { model.ckbBalance != null && model.stemBalance != null } }
            val ckb = compose.runOnUiThread { checkNotNull(model.ckbBalance) }
            val balance = compose.onNode(hasTestTag("animated-balance-value") and hasAnyAncestor(hasTestTag("wallet-balance-ckb")),
                useUnmergedTree = true)
            val englishAmount = capacityNumberFormat(java.util.Locale.ENGLISH).format(ckb.shannons.toBigDecimal().movePointLeft(8)) + " CKB"
            balance.assertIsDisplayed().assertTextContains(englishAmount)
            val density = compose.runOnUiThread { compose.activity.resources.displayMetrics.density }
            for (chain in listOf("stem", "ckb")) {
                val row = compose.onNodeWithTag("wallet-balance-details-$chain").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue("The balance stays in a ledger row", row.height / density in 69f..100f)
            }
            val actions = listOf("wallet-send", "wallet-receive").map { tag ->
                compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            }
            assertTrue("The shared actions retain 48 dp targets", actions.all { it.height / density >= 47.5f })
            assertTrue("Send and receive share one row", actions.all { it.top == actions.first().top })
            awaitTag("ckb-typed-holdings")
            val stemPane = compose.onNodeWithTag("wallet-balance-stem").fetchSemanticsNode().boundsInRoot
            val ckbPane = compose.onNodeWithTag("wallet-balance-ckb").fetchSemanticsNode().boundsInRoot
            if (compose.activity.resources.configuration.screenWidthDp >= 350) {
                assertTrue("At 350dp and above the balance panes share a row", stemPane.top == ckbPane.top && stemPane.right < ckbPane.left)
            } else {
                assertTrue("Below 350dp the balance panes stack", stemPane.bottom < ckbPane.top && stemPane.left == ckbPane.left)
            }
            capture("phone-assets-en", landscape = false)
            language("zh-Hans")
            compose.onNodeWithText("CKB", useUnmergedTree = true).assertIsDisplayed()
            awaitTag("ckb-typed-holdings")
            capture("phone-assets-zh", landscape = false)
            compose.runOnUiThread { model.selectAppearance(WalletAppearance.DARK) }
            awaitTag("ckb-typed-holdings")
            capture("phone-assets-dark-zh", landscape = false)
            tap("wallet-balance-details-ckb")
            awaitTag("balance-capacity-section")
            compose.onNodeWithTag("balance-capacity-section").assertIsDisplayed()
            capture("phone-capacity-dark-zh", landscape = false)
            click("完成")
            awaitTag("wallet-balance-details-ckb")
            tap("wallet-tab-settings")
            compose.onNodeWithText("钱包安全").assertIsDisplayed()
            capture("phone-settings-dark-zh", landscape = false)
            tap("wallet-tab-assets")
            compose.runOnUiThread { model.selectAppearance(WalletAppearance.LIGHT) }
            orient(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, Configuration.ORIENTATION_LANDSCAPE)
            val stemCard = compose.onNodeWithTag("wallet-balance-stem").assertIsDisplayed()
            val ckbCard = compose.onNodeWithTag("wallet-balance-ckb").assertIsDisplayed()
            assertTrue(stemCard.fetchSemanticsNode().boundsInRoot.right < ckbCard.fetchSemanticsNode().boundsInRoot.left)
            capture("wide-assets-zh", landscape = true)
            orient(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, Configuration.ORIENTATION_PORTRAIT)

            setFixture(rpc, 900, 0, "older")
            compose.waitUntil(15_000) { compose.runOnUiThread { model.ckbStatus == NODE_CATCHING_UP } }
            compose.onNodeWithTag("wallet-balance-status-ckb", useUnmergedTree = true).assertTextContains("节点仍在同步，请稍后刷新。")
            compose.onNode(hasText("区块 ${ckb.height}") and hasAnyAncestor(hasTestTag("wallet-balance-ckb")),
                useUnmergedTree = true).assertIsDisplayed()
            balance.assertTextContains(englishAmount)
            assertEquals(ckb, compose.runOnUiThread { model.ckbBalance })
            capture("phone-assets-catching-up-zh", landscape = false)
            tap("wallet-receive")
            val addresses = compose.runOnUiThread { checkNotNull(model.account) }
            tap("wallet-receive-stem")
            compose.onNodeWithTag("wallet-receive-qr").assertIsDisplayed()
            compose.onNodeWithText(addresses.getString("stem")).assertExists()
            compose.onNodeWithText(addresses.getString("ckb")).assertDoesNotExist()
            tap("wallet-receive-ckb")
            compose.onNodeWithTag("wallet-receive-qr").assertIsDisplayed()
            compose.onNodeWithText(addresses.getString("ckb")).assertExists()
            compose.onNodeWithText(addresses.getString("stem")).assertDoesNotExist()
            compose.onNodeWithText("指定收款金额").performScrollTo()
            click("指定收款金额")
            compose.onNodeWithTag("wallet-field:请求金额（CKB）").performTextReplacement("1.25000001")
            click("创建付款请求")
            compose.onNodeWithTag("wallet-request-amount").assertTextContains("1.25000001 CKB")
            capture("phone-request-zh", landscape = false)
            language("en")
            compose.onNodeWithText("Share payment link").assertIsDisplayed()
            capture("phone-request-en", landscape = false)
            compose.navigateUp("Assets")
            tap("wallet-send")
            compose.onNodeWithTag("wallet-quick-send").assertIsDisplayed()
            compose.onNodeWithTag("wallet-send-ckb").assertDoesNotExist()
            val address = compose.runOnUiThread { checkNotNull(model.account).getString("ckb") }
            compose.onNodeWithTag("wallet-field:Recipient").performTextReplacement(address)
            compose.onNodeWithText("Pay from CKB balance").assertIsDisplayed()
            compose.onNodeWithTag("wallet-payment-source").assertTextContains("Workshop · Last checked balance", substring = true)
            compose.runOnUiThread {
                val window = compose.activity.window
                WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
            }
            capture("phone-send-source-en", landscape = false)
        } finally {
            setFixture(rpc)
            compose.runOnUiThread {
                model.selectAppearance(originalAppearance)
                compose.activity.requestedOrientation = originalOrientation
            }
            language("")
        }
    }

    @Test
    fun paymentSourceCanReceiveScreenReaderFocus() {
        assumeTrue(fixtureWallet != null && InstrumentationRegistry.getArguments().getString("stemScreenReader") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val accessibility = compose.activity.getSystemService(AccessibilityManager::class.java)
        compose.waitUntil(10_000) { accessibility.isTouchExplorationEnabled }
        startInEnglish()
        compose.onNodeWithTag("wallet-field:Password").performTextReplacement(PASSWORD)
        click("Unlock")
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[WalletModel::class.java] }
        compose.waitUntil(15_000) { compose.runOnUiThread { model.ckbBalance != null && !model.busy } }
        tap("wallet-send")
        val recipient = compose.runOnUiThread { checkNotNull(model.account).getString("ckb") }
        compose.onNodeWithTag("wallet-field:Recipient").performTextReplacement(recipient)
        val source = compose.onNodeWithTag("wallet-payment-source")
        source.assertTextContains("Pay from CKB balance")
        source.assertTextContains("Workshop · Available · 1,675 CKB")
        compose.runOnUiThread {
            val window = compose.activity.window
            WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
        }
        waitForKeyboardToHide()
        source.performScrollTo()
        fun nodes(root: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence {
            yield(root)
            for (index in 0 until root.childCount) root.getChild(index)?.let { yieldAll(nodes(it)) }
        }
        fun label(node: AccessibilityNodeInfo) = listOfNotNull(node.text, node.contentDescription).joinToString(" ")
        val root = checkNotNull(automation.rootInActiveWindow)
        val candidate = nodes(root).firstOrNull { group ->
            group.isScreenReaderFocusable && nodes(group).any { label(it).contains("Pay from CKB balance") } &&
                nodes(group).any { label(it).contains("Workshop · Available · 1,675 CKB") }
        }
        checkNotNull(candidate) { "Funding information is missing from the focusable groups of ${root.packageName}" }
        assertTrue(candidate.isAccessibilityFocused || candidate.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS))
        compose.waitUntil(5_000) { automation.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY) == candidate }
    }

    @Test
    fun balanceErrorsFitTheirActualTextLayout() {
        assumeTrue(fixtureWallet != null)
        val args = InstrumentationRegistry.getArguments()
        val rpc = "http://$fixtureHost:${args.getString("stemRecheckCkbPort")}"
        val both = args.getString("stemBothOffline") == "true"
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[WalletModel::class.java] }
        try {
            fixtureRpc(rpc, "test_home_balances", JSONArray(listOf(true, both, 0)))
            startInEnglish()
            compose.onNodeWithTag("wallet-field:Password").performTextReplacement(PASSWORD)
            click("Unlock")
            compose.waitUntil(20_000) { compose.runOnUiThread {
                model.ckbStatus != null && (if (both) model.stemStatus != null else model.stemBalance != null)
            } }
            val status = compose.onNodeWithText("Balance unavailable", useUnmergedTree = true)
            status.performScrollTo().assertIsDisplayed()
            val layouts = mutableListOf<TextLayoutResult>()
            status.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            val layout = layouts.single()
            val visible = status.fetchSemanticsNode().boundsInRoot.height
            assertTrue("Last line is clipped: $visible / ${layout.getLineBottom(layout.lineCount - 1)}",
                visible + 1 >= layout.getLineBottom(layout.lineCount - 1))
            for (line in 1 until layout.lineCount) {
                val start = layout.getLineStart(line)
                assertTrue("Balance status wrapped inside a word", layout.layoutInput.text[start - 1].isWhitespace())
            }
            if (both) compose.onNodeWithTag("wallet-send-balance-status").assertTextContains("Check connection")
            else compose.onNodeWithTag("wallet-balance-status-ckb", useUnmergedTree = true).assertIsDisplayed()
            val scale = compose.activity.resources.configuration.fontScale
            capture("balance-error-${if (both) "both" else "ckb"}-$scale", landscape = false, fontScale = scale)
        } finally {
            fixtureRpc(rpc, "test_home_balances", JSONArray(listOf(false, false, 0)))
            language("")
        }
    }

    @Test
    fun assetsRemainReadableAtTheCurrentWindowSizeAndTextScale() {
        assumeTrue(fixtureWallet != null)
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[WalletModel::class.java] }
        val originalAppearance = compose.runOnUiThread { model.appearance }
        val originalOrientation = compose.runOnUiThread { compose.activity.requestedOrientation }
        try {
            orient(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, Configuration.ORIENTATION_PORTRAIT)
            startInEnglish()
            compose.onNodeWithTag("wallet-field:Password").performTextReplacement(PASSWORD)
            click("Unlock")
            compose.waitUntil(15_000) { compose.runOnUiThread { model.ckbBalance != null && model.stemBalance != null } }
            val (width, fontScale) = compose.runOnUiThread {
                val configuration = compose.activity.resources.configuration
                configuration.screenWidthDp to configuration.fontScale
            }
            for ((locale, theme, labels) in listOf(
                Triple("en", WalletAppearance.LIGHT, listOf("Tokens", "Collectibles", "Send", "Receive")),
                Triple("zh-Hans", WalletAppearance.DARK, listOf("代币", "收藏品", "转账", "收款")),
                Triple("zh-Hant", WalletAppearance.LIGHT, listOf("代幣", "收藏品", "轉帳", "收款")),
            )) {
                language(locale)
                compose.runOnUiThread { model.selectAppearance(theme) }
                awaitTag("ckb-typed-holdings")
                val actions = listOf("wallet-send", "wallet-receive", "asset-search-toggle", "asset-options")
                for (tag in actions) {
                    val bounds = compose.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot()
                    assertTrue("$tag is smaller than the 48 dp touch target",
                        bounds.right - bounds.left >= 47.5.dp && bounds.bottom - bounds.top >= 47.5.dp)
                }
                for (label in labels + listOf("Stem", "CKB")) {
                    val layouts = mutableListOf<TextLayoutResult>()
                    compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
                        .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
                    assertTrue("$label is truncated at ${width}dp and $fontScale",
                        layouts.all { layout -> layout.getLineEnd(layout.lineCount - 1, visibleEnd = true) == label.length &&
                            (0 until layout.lineCount).none(layout::isLineEllipsized) })
                }
                capture("assets-${width}dp-${(fontScale * 100).toInt()}-$locale", landscape = false, fontScale = fontScale)
                tap("asset-filter-collectibles")
                val empty = compose.runOnUiThread { compose.activity.getString(R.string.asset_library_no_collectibles) }
                compose.onNodeWithText(empty).assertIsDisplayed()
                tap("asset-filter-tokens")
            }
        } finally {
            compose.runOnUiThread {
                model.selectAppearance(originalAppearance)
                compose.activity.requestedOrientation = originalOrientation
            }
            language("")
        }
    }

    @Test
    fun keepsActivitySelectionAndSearchWhenTheWindowChangesSize() {
        assumeTrue(fixtureWallet != null)
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[WalletModel::class.java] }
        val originalOrientation = compose.runOnUiThread { compose.activity.requestedOrientation }
        try {
            orient(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, Configuration.ORIENTATION_PORTRAIT)
            startInEnglish()
            compose.onNodeWithTag("wallet-field:Password").performTextReplacement(PASSWORD)
            click("Unlock")
            awaitTag("wallet-tab-activity")
            compose.waitUntil(15_000) { compose.runOnUiThread { model.unlocked && !model.busy } }
            compose.runOnUiThread { if (model.accounts.selectedIndex != 0) model.selectAccount(0) }
            compose.waitUntil(15_000) { compose.runOnUiThread { !model.busy && model.accounts.selectedIndex == 0 } }
            rapidActivityTabs()
            compose.chooseActivityFilter("activity-filter-ckb")
            val tx = testHash("74")
            val indexedTag = "chain-CKB-$tx"
            val list = compose.onNodeWithTag("wallet-activity")
            awaitTag(indexedTag)
            compose.setActivityFiltersVisible(true)
            compose.onNodeWithTag("wallet-field:Find activity").performTextReplacement(tx)
            list.performScrollToNode(hasTestTag("activity-search-transaction"))
            tap("activity-search-transaction")
            list.performScrollToNode(hasTestTag(indexedTag))
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
            compose.onNodeWithTag(indexedTag).performSemanticsAction(SemanticsActions.RequestFocus)
            tap("wallet-tab-activity")
            compose.onNodeWithTag(indexedTag).assertIsFocused()
            tap(indexedTag)
            compose.onNodeWithText(tx).assertIsDisplayed()
            list.assertDoesNotExist()
            compose.onNodeWithTag("wallet-navigation-rail").assertDoesNotExist()
            compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
            list.assertIsDisplayed()
            compose.onNodeWithTag(indexedTag).assertIsFocused()
            tap(indexedTag)
            waitForKeyboardToHide()
            capture("phone-indexed-en", landscape = false)

            orient(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, Configuration.ORIENTATION_LANDSCAPE)
            awaitTag("activity-two-pane")
            waitForKeyboardToHide()
            val activityPane = compose.onNodeWithTag("activity-list-pane").assertIsDisplayed()
            val detailPane = compose.onNodeWithTag("activity-detail-pane").assertIsDisplayed()
            val rail = compose.onNodeWithTag("wallet-navigation-rail").assertIsDisplayed()
            assertTrue(rail.fetchSemanticsNode().boundsInRoot.right < activityPane.fetchSemanticsNode().boundsInRoot.left)
            assertTrue(activityPane.fetchSemanticsNode().boundsInRoot.right < detailPane.fetchSemanticsNode().boundsInRoot.left)
            compose.onNodeWithTag("wallet-tab-activity").assertIsSelected()
            compose.onNodeWithTag("wallet-tab-settings").assertIsDisplayed()
            compose.onNode(hasText(tx) and hasAnyAncestor(hasTestTag("activity-detail-pane"))).assertExists()
            compose.onNode(hasText("Block") and hasAnyAncestor(hasTestTag("activity-detail-pane"))).assertIsDisplayed()
            list.performScrollToNode(hasTestTag("activity-active-transaction-id"))
            compose.onNodeWithTag("activity-active-transaction-id").assertTextContains(tx)
            list.performScrollToNode(hasTestTag(indexedTag))
            compose.onNodeWithTag(indexedTag).assertIsSelected()
            list.performScrollToNode(hasTestTag("activity-clear-transaction"))
            tap("activity-clear-transaction")
            val overviewStart = if (compose.activity.resources.configuration.screenHeightDp >= 500) 0 else 1
            list.performScrollToIndex(overviewStart)
            compose.onNodeWithTag(indexedTag).assertIsSelected()
            capture("wide-indexed-en", landscape = true)
            language("zh-Hans")
            compose.onNodeWithText("关闭详情").assertIsDisplayed()
            compose.onNodeWithTag(indexedTag).assertIsSelected()
            capture("wide-indexed-zh", landscape = true)
            language("en")

            val receiptTag = "receipt-" + testHash("73")
            list.performScrollToNode(hasTestTag(receiptTag))
            tap(receiptTag)
            list.performScrollToIndex(overviewStart)
            compose.onNodeWithTag(receiptTag).assertIsSelected()
            compose.onNodeWithTag("wallet-tab-activity").assertIsSelected()
            compose.onNode(hasText("50.25 CKB") and hasAnyAncestor(hasTestTag("activity-detail-pane"))).assertIsDisplayed()
            val paneBounds = activityPane.fetchSemanticsNode().boundsInRoot
            compose.mainClock.autoAdvance = false
            try {
                list.performScrollToNode(hasTestTag(indexedTag))
                tap(indexedTag)
                compose.mainClock.advanceTimeByFrame()
                compose.onNode(hasText(tx) and hasAnyAncestor(hasTestTag("activity-detail-pane"))).assertExists()
                compose.onNode(hasText("50.25 CKB") and hasAnyAncestor(hasTestTag("activity-detail-pane"))).assertDoesNotExist()
                list.performScrollToNode(hasTestTag(receiptTag))
                tap(receiptTag)
                compose.mainClock.advanceTimeByFrame()
                compose.onNode(hasText("50.25 CKB") and hasAnyAncestor(hasTestTag("activity-detail-pane"))).assertExists()
                assertEquals(paneBounds, activityPane.fetchSemanticsNode().boundsInRoot)
            } finally {
                compose.mainClock.autoAdvance = true
            }
            val pinnedHeader = compose.onNodeWithTag("activity-list-header").assertIsDisplayed()
            assertTrue(pinnedHeader.fetchSemanticsNode().boundsInRoot.top >= paneBounds.top)
            compose.onNodeWithTag("activity-search-toggle").assertIsDisplayed()
            compose.onNodeWithTag("activity-filters-toggle").assertIsDisplayed()
            tap("activity-filters-toggle")
            val selectedFilter = compose.onNodeWithTag("activity-filter-ckb").assertIsDisplayed().assertIsSelected()
            list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 80f) }
            compose.waitForIdle()
            val chipPosition = selectedFilter.fetchSemanticsNode().boundsInRoot
            val headingPosition = pinnedHeader.fetchSemanticsNode().boundsInRoot
            fun scrollOffset() = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
            val beforeScroll = scrollOffset()
            list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 540f) }
            compose.waitUntil(5_000) { scrollOffset() > beforeScroll }
            assertEquals(chipPosition, selectedFilter.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
            assertEquals(headingPosition, pinnedHeader.fetchSemanticsNode().boundsInRoot)
            capture("wide-filters-en", landscape = true)
            tap("activity-filters-toggle")
            capture("wide-receipt-en", landscape = true)
            language("fr-FR")
            compose.onNode(hasText("50,25 CKB") and hasAnyAncestor(hasTestTag("activity-detail-pane"))).assertIsDisplayed()
            language("zh-Hans")
            compose.onNodeWithText("关闭详情").assertIsDisplayed()
            capture("wide-receipt-zh", landscape = true)
            compose.onNodeWithText("状态记录").performScrollTo()
            click("状态记录")
            compose.onNodeWithTag("wallet-milestone:CKB confirmed").assertExists()
            compose.onNodeWithText("再次付款").performScrollTo().assertIsDisplayed()

            orient(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, Configuration.ORIENTATION_PORTRAIT)
            compose.onNodeWithTag("activity-two-pane").assertDoesNotExist()
            list.assertDoesNotExist()
            click("返回")
            awaitTag("wallet-activity")
            list.performScrollToNode(hasTestTag("activity-search-toggle"))
            compose.onNodeWithTag("activity-filter-summary").assertTextContains("CKB", substring = true)
            list.performScrollToNode(hasTestTag(receiptTag))
            compose.onNodeWithTag(receiptTag).assertIsDisplayed()
            orient(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, Configuration.ORIENTATION_LANDSCAPE)
            rapidActivityTabs()
            compose.onNodeWithTag("activity-list-pane").assertIsDisplayed()
            compose.onNodeWithTag("activity-filter-summary").assertTextContains("CKB", substring = true)
        } finally {
            compose.runOnUiThread { compose.activity.requestedOrientation = originalOrientation }
            language("")
        }
    }

    private fun rapidActivityTabs() {
        val selectedTab = isSelected() and SemanticsMatcher("Wallet navigation item") {
            it.config.getOrElse(SemanticsProperties.TestTag) { "" }.startsWith("wallet-tab-")
        }
        compose.mainClock.autoAdvance = false
        try {
            for (destination in listOf("activity", "settings", "assets", "activity")) {
                tap("wallet-tab-$destination")
                compose.mainClock.advanceTimeByFrame()
                compose.onNodeWithTag("wallet-tab-$destination").assertIsSelected()
                assertEquals(1, compose.onAllNodes(selectedTab).fetchSemanticsNodes().size)
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun orient(request: Int, target: Int) {
        compose.runOnUiThread { compose.activity.requestedOrientation = request }
        compose.waitUntil(15_000) { compose.activity.resources.configuration.orientation == target }
        compose.waitForIdle()
    }

    private fun language(tag: String) = compose.runOnUiThread {
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
    }

    private fun startInEnglish() {
        val language = compose.runOnUiThread { compose.activity.resources.configuration.locales[0].language }
        if (language != "en") this.language("en")
    }

    private fun tap(tag: String) = compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)

    private fun click(label: String) = compose.onNode(hasText(label) and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)

    private fun awaitTag(tag: String) = compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }

    private fun waitForKeyboardToHide() = compose.waitUntil(5_000) {
        compose.runOnUiThread {
            ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == false
        }
    }

    private fun capture(name: String, landscape: Boolean, fontScale: Float = 1f) {
        val test = InstrumentationRegistry.getInstrumentation()
        if (InstrumentationRegistry.getArguments().getString("stemActivityLayoutScreens") != "true") return
        compose.runOnUiThread { compose.activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        compose.waitForIdle()
        waitForKeyboardToHide()
        SystemClock.sleep(180)
        val screenshot = checkNotNull(test.uiAutomation.takeScreenshot())
        try {
            assertEquals(landscape, screenshot.width > screenshot.height)
            assertEquals(fontScale, compose.activity.resources.configuration.fontScale)
            File(test.targetContext.filesDir, "activity-layout-$name.png").outputStream().use {
                check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            screenshot.recycle()
        }
    }

    companion object {
        private const val PASSWORD = "Synthetic activity layout password"
        private const val FIXTURE_NAME = "Activity layout fixture"
        private val fixtureHost get() = InstrumentationRegistry.getArguments().getString("stemRecheckHost") ?: "127.0.0.1"
        private var fixtureWallet: String? = null
        private var previousWallet: String? = null
        private var scopeTags: JSONObject? = null
        private var watchKey: String? = null

        @BeforeClass @JvmStatic fun createFixtureWallet() {
            val arguments = InstrumentationRegistry.getArguments()
            val ckb = arguments.getString("stemRecheckCkbPort")?.toIntOrNull() ?: return
            val stem = checkNotNull(arguments.getString("stemRecheckStemPort")?.toIntOrNull())
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            check(app.packageName == "org.stem.wallet.dev.acceptance")
            val rpc = "http://$fixtureHost:$ckb"
            setFixture(rpc)
            val profile = testWalletProfile("Workshop devnet").apply {
                getJSONObject("ckb").put("rpc", rpc)
                getJSONObject("stem").put("host", fixtureHost).put("port", stem)
            }
            val phrase = ("abandon ".repeat(11) + "about").toByteArray()
            try {
                val library = WalletLibraryStore(app)
                val stored = library.load().library
                val ready = if (stored.current?.name == FIXTURE_NAME) {
                    library.remove(stored.active, PASSWORD).library
                } else stored
                previousWallet = ready.active
                val wallet = library.create(previousWallet, phrase, PASSWORD, FIXTURE_NAME, null)
                fixtureWallet = checkNotNull(wallet.library.active)
                val owner = NativeWallet.json("account", profile, phrase)
                fun derive(index: Int) = NativeWallet.json("account",
                    JSONObject().put("profile", profile).put("account_index", index), phrase)
                val alternate = derive(1)
                val observed = derive(2)
                val watch = WatchAccount.create("Watch desk", RecipientChain.CKB, observed.getString("ckb"), profile)
                watchKey = watch.key
                scopeTags = JSONObject()
                    .put(owner.getJSONObject("ckb_lock").getString("args"), JSONArray().put(0x74))
                    .put(alternate.getJSONObject("ckb_lock").getString("args"), JSONArray().put(0x75))
                    .put(observed.getJSONObject("ckb_lock").getString("args"), JSONArray().put(0x76))
                wallet.files.profile(profile)
                wallet.files.accounts(WalletAccounts.initial.rename(0, "Workshop").add("储蓄").select(0))
                wallet.files.watchedAccounts(listOf(watch))
                wallet.files.receipts(listOf(Receipt(testHash("73"), Action.CKB, owner.getString("ckb"), "5025000000", "100000",
                    "${testHash("01")}/${testHash("04")}", "", JSONArray().toString(), 220, submitted = true,
                    accepted = true, ckbConfirmed = true, recordedAtMs = 1_795_737_600_000)))
            } finally {
                phrase.fill(0)
            }
        }

        private fun setFixture(rpc: String, ckb: Int = 0, stem: Int = 0, state: String = "ready") {
            fixtureRpc(rpc, "test_account_recheck", JSONArray(listOf(ckb, stem, state)))
        }

        private fun fixtureRpc(rpc: String, method: String, parameters: JSONArray) {
            val request = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method).put("params", parameters)
            val connection = URI(rpc).toURL().openConnection() as HttpURLConnection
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

        @AfterClass @JvmStatic fun restoreFixtureWallet() {
            val current = fixtureWallet ?: return
            val library = WalletLibraryStore(InstrumentationRegistry.getInstrumentation().targetContext)
            val remaining = library.remove(current, PASSWORD).library
            previousWallet?.takeIf { it != remaining.active }?.let { library.select(remaining.active, it) }
            fixtureWallet = null
        }
    }
}
