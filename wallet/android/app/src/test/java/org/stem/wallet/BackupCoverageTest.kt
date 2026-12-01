package org.stem.wallet

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.time.Instant

class BackupCoverageTest {
    private val accounts = WalletAccounts.initial.rename(0, "Private spending").add("Savings")
    private val profile = JSONObject("""{"name":"Local network","nodes":{"a":1,"b":2}}""")
    private val contents = BackupContents(accounts, emptyList(), profile)

    @Test
    fun comparesBackedUpDataIndependentlyOfJsonOrderingAndSelectedAccount() {
        val saved = BackupCoverage.capture(contents)
        val same = contents.copy(accounts = accounts.select(0),
            profile = JSONObject("""{"nodes":{"b":2,"a":1},"name":"Local network"}"""))
        assertEquals(emptyList<BackupSection>(), BackupCoverage.capture(same).changesSince(saved))
        val updated = contents.copy(accounts = accounts.rename(1, "Reserve"),
            profile = JSONObject("""{"name":"Another network","nodes":{"a":1,"b":2}}"""))
        assertEquals(listOf(BackupSection.ACCOUNTS, BackupSection.NETWORK), BackupCoverage.capture(updated).changesSince(saved))
    }

    @Test
    fun storesTimestampMethodAndDigestsWithoutPlaintextSections() {
        val copy = BackupCopy(Instant.parse("2026-11-29T03:04:05Z"), BackupCopyMethod.FILE, BackupCoverage.capture(contents))
        val stored = copy.encode().toString()
        assertEquals(copy, BackupCopy.read(JSONObject(stored)))
        assertFalse(stored.contains("Private spending"))
        assertFalse(stored.contains("Local network"))
    }

    @Test
    fun distinguishesTheLegacyDefaultNameFromAnExplicitRename() {
        val legacy = JSONObject("""{"selected":0,"accounts":[{"index":0,"name":"Account 1"}]}""")
        assertEquals(WalletAccounts.initial, WalletAccounts.read(legacy))
        val renamed = WalletAccounts.initial.rename(0, "Account 1")
        assertFalse(WalletAccounts.read(renamed.encode()).selected.defaultName)
    }
}
