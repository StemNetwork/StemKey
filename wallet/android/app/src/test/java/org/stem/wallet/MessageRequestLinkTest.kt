package org.stem.wallet

import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class MessageRequestLinkTest {
    private val prefix = "stemwallet://message/v1?data="

    @Test fun keepsTheExactUtf8Document() {
        val document = """{"message":"  Café 展览 \n🧾  "}"""
        assertEquals(document, MessageRequestLink.document(prefix + encode(document.toByteArray())))
    }

    @Test fun rejectsAmbiguousLinksAndInvalidUtf8() {
        val data = encode("{}".toByteArray())
        for (value in listOf(
            "$prefix$data&other=$data", "$prefix$data#section", "$prefix$data=", "$prefix%7B",
            "stemwallet://other@message/v1?data=$data", "stemwallet://message:90/v1?data=$data",
            "stemwallet://message/v2?data=$data", "https://message/v1?data=$data",
            prefix + encode(byteArrayOf(0xc0.toByte(), 0xaf.toByte())), prefix + "Zh",
            prefix + encode(ByteArray(MESSAGE_DOCUMENT_LIMIT + 1)),
        )) {
            assertTrue(runCatching { MessageRequestLink.document(value) }.isFailure)
        }
    }

    private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}
