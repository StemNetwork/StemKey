package org.stem.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class WalletExplorerTest {
    private val hash = "0x" + "ab".repeat(32)
    private val ckbAddress = "ckt1qyqydrfyvsrcq83jzml80uyy7pkphzp5fg7qwxsgy3"
    private val explorers = WalletExplorers(explorerBase("https://ckb.test/alpha/"),
        explorerBase("https://stem.test/beta"), "ckt")

    @Test
    fun onlyTheMatchingPublicGenesisGetsAnOfficialExplorer() {
        val mainnet = "0x92b197aa1fba0f63633922c61c92375c9c074a93e85963554f5499fe1450d0e5"
        val testnet = "0x10639e0895502b5688a6be8cf69460d76541bfa4821629d86d62ba0aae3f9606"
        assertEquals("https://explorer.nervos.org", defaultCkbExplorer(mainnet, "ckb").toString())
        assertEquals("https://testnet.explorer.nervos.org", defaultCkbExplorer(testnet, "ckt").toString())
        assertNull(defaultCkbExplorer(mainnet, "ckt"))
        assertNull(defaultCkbExplorer(hash, "ckt"))
        assertNull(defaultCkbExplorer(null, "ckb"))
    }

    @Test
    fun normalizesDeploymentPrefixesAndRejectsAmbiguousUrls() {
        assertNull(explorerBase(" "))
        assertEquals("https://explorer.test:8443/stem/alpha", explorerBase(" HTTPS://explorer.test:8443/stem/alpha/ ").toString())
        val invalid = listOf("http://explorer.test", "https:explorer.test", "//explorer.test",
            "javascript:example", "https://alias@explorer.test", "https://explorer.test/path?network=one",
            "https://explorer.test/#other", "https://explorer.test:0", "https://explorer.test:65536",
            "https://explorer.test/../alias", "https://explorer.test/%2E%2E/alias", "https://explorer.test//prefix",
            "https://explorer.test/ prefix")
        for (entry in invalid) assertThrows(entry, IllegalArgumentException::class.java) { explorerBase(entry) }
    }

    @Test
    fun constructsLinksWithTheCorrectChainAndOnlyTheRequestedPublicId() {
        assertEquals("https://ckb.test/alpha/address/$ckbAddress", explorers.address(RecipientChain.CKB, ckbAddress).toString())
        assertEquals("https://ckb.test/alpha/address/$ckbAddress", explorers.address(RecipientChain.CKB, ckbAddress.uppercase()).toString())
        assertNull(explorers.address(RecipientChain.STEM, ckbAddress))
        assertNull(explorers.address(RecipientChain.CKB, ckbAddress.replaceFirst("ckt", "ckb")))
        assertNull(explorers.address(RecipientChain.CKB, "$ckbAddress?alias=1"))
        assertNull(explorers.transaction(RecipientChain.STEM, "$hash/other"))
        assertEquals("https://ckb.test/alpha/transaction/$hash", explorers.transaction(RecipientChain.CKB, hash).toString())
        assertEquals("https://stem.test/beta/transactions/$hash", explorers.transaction(RecipientChain.STEM, hash).toString())
        assertEquals("https://ckb.test/alpha/xudt/$hash", explorers.asset(RecipientChain.CKB, hash).toString())
        assertEquals("https://stem.test/beta/assets/$hash", explorers.asset(RecipientChain.STEM, hash).toString())
        assertNull(explorers.copy(stem = null).transaction(RecipientChain.STEM, hash))
    }

    @Test
    fun receiptsOnlyOpenTheSourceChainAfterSubmissionOrObservation() {
        val draft = Receipt(hash, Action.STEM, "recipient", "500", "1", "ckb/stem", "signed", "[]", 20)
        val payout = draft.copy(action = Action.VAULT_PAYOUT, certified = 29)
        assertNull(explorers.receipt(draft))
        assertNull(explorers.receipt(payout))
        assertEquals("https://stem.test/beta/transactions/$hash", explorers.receipt(draft.copy(certified = 31)).toString())
        assertEquals("https://ckb.test/alpha/transaction/$hash", explorers.receipt(payout.copy(submitted = true)).toString())
        assertEquals("https://ckb.test/alpha/transaction/$hash", explorers.receipt(payout.copy(ckbConfirmed = true)).toString())
    }
}
