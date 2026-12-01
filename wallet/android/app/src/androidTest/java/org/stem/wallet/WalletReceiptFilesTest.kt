package org.stem.wallet

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WalletReceiptFilesTest {
    @Test
    fun migratesOldInlineTransactionsAndKeepsRetryBytesUntilCertification() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "receipt-store").toFile()
        val isolated = object : ContextWrapper(context) {
            override fun getNoBackupFilesDir(): File = root
        }
        try {
            val metadata = File(root, "activity-v1")
            val signedRecords = File(root, "activity-signed-v1")
            val transaction = "0x" + "fa".repeat(512 * 1024)
            val draft = Receipt("id", Action.SPORE_SEND, "recipient", "0", "1", "ckb/stem", transaction, "[]", 13)
            metadata.writeText(JSONArray(listOf(draft.encode())).toString())
            val files = WalletFiles(isolated)
            assertEquals(transaction, files.receipts().single().transaction)

            val admitted = draft.copy(submitted = true, accepted = true)
            files.receipts(listOf(admitted))
            assertTrue(metadata.length() < 4096)
            assertEquals(transaction, signedRecords.listFiles()!!.single().readText())
            assertEquals(admitted, WalletFiles(isolated).receipts().single())

            val executed = admitted.copy(certified = 15).withoutRetryData()
            files.receipts(listOf(executed))
            assertFalse(WalletFiles(isolated).receipts().single().canRetry)
            assertEquals(executed, files.receipts().single())
            assertTrue(signedRecords.listFiles().orEmpty().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }
}
