package org.stem.wallet

import org.json.JSONArray
import org.json.JSONObject

internal data class WalletAccount(val index: Int, val name: String, val defaultName: Boolean = false)

internal data class WalletAccounts(val entries: List<WalletAccount>, val selectedIndex: Int) {
    val selected: WalletAccount get() = entries[selectedIndex]
    val canAdd: Boolean get() = entries.size < MAX_ACCOUNTS

    fun select(index: Int): WalletAccounts {
        require(index in entries.indices) { "Account is unavailable" }
        return copy(selectedIndex = index)
    }

    fun add(name: String): WalletAccounts {
        require(canAdd) { "This wallet already has $MAX_ACCOUNTS accounts" }
        val account = WalletAccount(entries.size, validatedName(name))
        return copy(entries = entries + account, selectedIndex = account.index)
    }

    fun rename(index: Int, name: String): WalletAccounts {
        require(index in entries.indices) { "Account is unavailable" }
        val label = validatedName(name)
        return copy(entries = entries.map { if (it.index == index) WalletAccount(index, label) else it })
    }

    fun encode(): JSONObject = JSONObject().put("selected", selectedIndex).put("accounts", JSONArray(entries.map {
        JSONObject().put("index", it.index).put("name", it.name).apply {
            if (it.index == 0 && it.name == FIRST_ACCOUNT_NAME) put("default_name", it.defaultName)
        }
    }))

    companion object {
        private const val MAX_ACCOUNTS = 64
        private const val FIRST_ACCOUNT_NAME = "Account 1"
        const val MAX_NAME_LENGTH = 32

        val initial = WalletAccounts(listOf(WalletAccount(0, FIRST_ACCOUNT_NAME, defaultName = true)), 0)

        fun read(value: JSONObject): WalletAccounts {
            val rows = value.getJSONArray("accounts")
            require(rows.length() in 1..MAX_ACCOUNTS) { "Invalid wallet accounts" }
            val entries = rows.objects().mapIndexed { index, row ->
                require(row.getInt("index") == index) { "Invalid wallet account order" }
                val name = validatedName(row.getString("name"))
                val defaultName = index == 0 && name == FIRST_ACCOUNT_NAME && row.optBoolean("default_name", true)
                WalletAccount(index, name, defaultName)
            }
            return WalletAccounts(entries, 0).select(value.getInt("selected"))
        }

        private fun validatedName(value: String): String {
            val name = value.trim()
            require(name.isNotEmpty() && name.length <= MAX_NAME_LENGTH && name.none(Char::isISOControl)) {
                "Use an account name of 1–$MAX_NAME_LENGTH visible characters"
            }
            return name
        }
    }
}
