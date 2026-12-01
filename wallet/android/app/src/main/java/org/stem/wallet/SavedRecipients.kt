package org.stem.wallet

import org.json.JSONArray
import org.json.JSONObject

internal enum class RecipientChain(val label: String, val payment: Action) {
    CKB("CKB", Action.CKB), STEM("Stem", Action.STEM);

    val profileKey: String get() = name.lowercase()
    val batchPayment: Action get() = if (this == CKB) Action.CKB_BATCH else Action.STEM_BATCH
    val consolidation: Action get() = if (this == CKB) Action.CKB_CONSOLIDATE else Action.STEM_CONSOLIDATE
}

internal data class AccountRecipient(val account: WalletAccount, val address: String)

internal data class SavedRecipient(val network: String, val chain: RecipientChain, val address: String, val name: String) {
    fun encode(): JSONObject = JSONObject().put("network", network).put("chain", chain.name)
        .put("address", address).put("name", name)

    companion object {
        const val MAX_NAME_LENGTH = 32
        const val MAX_SAVED = 200

        fun read(value: JSONArray): List<SavedRecipient> {
            require(value.length() <= MAX_SAVED) { "Address book is full" }
            return value.objects().map { entry ->
                SavedRecipient(entry.getString("network"), RecipientChain.valueOf(entry.getString("chain")),
                    entry.getString("address"), validateName(entry.getString("name")))
            }
        }

        fun isValidName(input: String): Boolean = input.trim().let { name ->
            name.length in 1..MAX_NAME_LENGTH && name.none(Char::isISOControl)
        }

        fun validateName(input: String): String = input.trim().also { name ->
            require(isValidName(name)) {
                "Use a recipient name of 1–$MAX_NAME_LENGTH visible characters"
            }
        }
    }
}
