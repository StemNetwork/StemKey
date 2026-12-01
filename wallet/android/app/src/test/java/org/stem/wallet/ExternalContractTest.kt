package org.stem.wallet

import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ExternalContractTest {
    @Test fun linkedRequestAndFileUseTheSameEnvelope() {
        val document = JSONObject().put("format", EXTERNAL_CONTRACT_FORMAT).put("signer", "expected-address")
            .put("request", JSONObject().put("chain", "stem").put("title", "Émettre un crédit"))
        val data = Base64.getUrlEncoder().withoutPadding().encodeToString(document.toString().toByteArray())
        val link = "stemwallet://contract/v1?data=$data"
        val linked = ExternalContractDocument.read(ContractRequestLink.document(link))
        assertEquals("expected-address", linked.signer)
        assertEquals(document.getJSONObject("request").toString(), linked.request.toString())
        assertTrue(runCatching { ContractRequestLink.document("$link#section") }.isFailure)
        document.put("origin", "https://example.com")
        assertTrue(runCatching { ExternalContractDocument.read(document.toString()) }.isFailure)
    }

    @Test fun savedContractSurvivesWebsiteRemovalAndLegacyBooksStillLoad() {
        val grant = AppGrant.create(AppSite.read("https://shop.example"), "net", AppChoice(0))
        val contract = ExternalContract("contract", "net", ContractRequestSource.FILE, RecipientChain.CKB,
            "Workshop registration", 10, """{"chain":"ckb"}""", null, """{"broadcast":false}""", 0)
        val book = AppBook(grants = listOf(grant), contracts = listOf(contract))
        assertEquals(book, AppBook.read(book.encode()))
        assertEquals(listOf(contract), book.disconnect(grant.id).contracts)
        val legacy = book.encode().also { it.remove("contracts") }
        assertTrue(AppBook.read(legacy).contracts.isEmpty())
        assertTrue(contract.expired(10))
    }
}
