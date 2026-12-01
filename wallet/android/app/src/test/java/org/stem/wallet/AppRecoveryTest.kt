package org.stem.wallet

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AppRecoveryTest {
    @Test
    fun largeBackupUsesNewFormatAndMetadataCannotBecomeAWebsiteConnection() {
        val phrase = "fixture mnemonic".toByteArray()
        val accounts = WalletAccounts.initial
        val scope = "0x${"41".repeat(32)}/0x${"42".repeat(32)}"
        val site = AppSite.read("https://studio.example/approve")
        val grant = AppGrant.create(site, scope, AppChoice(0, funding = true))
        val result = JSONObject().put("chain", "stem").put("txId", "0x${"43".repeat(32)}")
            .put("transaction", "0x${"01".repeat(150_000)}").toString()
        val requests = List(2) { index ->
            AppRequest("00000000-0000-0000-0000-00000000000$index", grant.id, AppRequestKind.PAYMENT,
                "Payment $index", 1_800_000_000, "{}", signed = result)
        }
        val empty = BackupContents(accounts, emptyList(), null)
        val content = empty.copy(appHistory = AppRecovery.snapshot(AppBook(listOf(grant), requests)))
        val password = "synthetic archive password"
        val legacy = WalletBackup.encode(phrase, empty, password)
        assertTrue(legacy.toString(Charsets.US_ASCII).startsWith("STEM-WALLET-BACKUP-1\n"))
        WalletBackup.read(legacy, password) { _, restored, _ -> assertTrue(restored.appHistory.isEmpty) }

        val saved = WalletBackup.encode(phrase, content, password)
        assertTrue(saved.size > 512 * 1024)
        assertTrue(saved.size <= TransferKind.WALLET.maxPayload)
        assertTrue(saved.toString(Charsets.US_ASCII).startsWith("STEM-WALLET-BACKUP-2\n"))
        WalletBackup.read(saved, password) { _, restored, preview ->
            assertEquals(2, preview.websiteResults)
            assertEquals(content.appHistory, restored.appHistory)
            assertEquals(listOf(BackupSection.WEBSITE_RESULTS), BackupCoverage.capture(restored).changesSince(BackupCoverage.capture(empty)))
            assertTrue(restored.appHistory.restore().grants.isEmpty())
            assertTrue(restored.appHistory.restore().requests.isEmpty())
        }
    }
}
