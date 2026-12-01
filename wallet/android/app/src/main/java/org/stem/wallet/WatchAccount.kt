package org.stem.wallet

import org.json.JSONArray
import org.json.JSONObject

internal data class WatchAccount(
    val name: String,
    val chain: RecipientChain,
    val network: String,
    val genesis: String,
    val address: String,
) {
    val key get() = "${chain.name}/$genesis/$network/$address"
    val activityChain get() = ActivityChain.valueOf(chain.name)

    fun belongsTo(profile: JSONObject?): Boolean {
        val config = profile?.optJSONObject(chain.profileKey) ?: return false
        return config.optString("genesis").equals(genesis, true) && config.optString(chain.networkField).equals(network, true)
    }

    fun encode() = request().put("name", name).put("network", network).put("genesis", genesis)

    fun request() = JSONObject().put("chain", chain.profileKey).put("address", address)

    companion object {
        const val LIMIT = 16
        private val hash = Regex("0x[0-9a-f]{64}")

        private val RecipientChain.networkField get() = if (this == RecipientChain.CKB) "hrp" else "network"

        fun label(input: String) = input.trim().also {
            require(it.length in 1..WalletAccounts.MAX_NAME_LENGTH && it.none { char ->
                char.isISOControl() || Character.getType(char) == Character.FORMAT.toInt()
            }) { "Use an account name of 1–${WalletAccounts.MAX_NAME_LENGTH} visible characters" }
        }

        fun create(name: String, chain: RecipientChain, address: String, profile: JSONObject): WatchAccount {
            val config = profile.getJSONObject(chain.profileKey)
            val network = config.getString(chain.networkField).lowercase()
            val genesis = config.getString("genesis").lowercase()
            return WatchAccount(label(name), chain, network, genesis, canonical(chain, network, address))
        }

        fun read(json: JSONArray): List<WatchAccount> {
            require(json.length() <= LIMIT) { "Too many read-only accounts" }
            return json.objects().map { row ->
                val chain = RecipientChain.entries.singleOrNull { it.profileKey == row.getString("chain") }
                    ?: error("Invalid read-only account network")
                val network = row.getString("network")
                val genesis = row.getString("genesis")
                val address = row.getString("address")
                require(hash.matches(genesis) && canonical(chain, network, address) == address) { "Invalid read-only account" }
                WatchAccount(label(row.getString("name")), chain, network, genesis, address)
            }.also { accounts ->
                require(accounts.distinctBy(WatchAccount::key).size == accounts.size) { "Duplicate read-only account" }
            }
        }

        private fun canonical(chain: RecipientChain, network: String, address: String): String {
            require(if (chain == RecipientChain.CKB) network in listOf("ckb", "ckt") else hash.matches(network)) { "Invalid read-only account network" }
            return NativeWallet.run("normalize_watch_address", JSONObject().put("chain", chain.profileKey)
                .put("network", network).put("address", address)) as String
        }
    }
}

internal enum class WatchedAssetKind { BRIDGE_TOKEN, SPORE, CAPPED_TOKEN, COLLECTIBLE, CKB_TOKEN, CKB_TYPED }

internal data class WatchedHolding(val asset: ActivityAsset, val typeHash: String, val units: String,
    val content: CollectibleContent? = null)

internal data class WatchedPortfolio(val balance: Balance,
    val holdings: Map<WatchedAssetKind, List<WatchedHolding>>, val unavailable: Set<WatchedAssetKind>,
    val typed: List<CkbTypedHolding> = emptyList())

internal class WatchSession(val entry: WatchAccount, val profile: JSONObject, val openActivity: Boolean = false) {
    init { check(entry.belongsTo(profile)) { "Connect this address’s network first" } }
    private val ledgers = Ledgers(profile)
    private val descriptor = NativeWallet.json("watch_address", entry.request().put("profile", profile))
    val hasStake = entry.chain == RecipientChain.CKB && profile.optJSONObject("staking") != null
    val hasStakeRewards = hasStake && profile.getJSONObject("staking").optBoolean("rewards")
    val ckbPaymentTokens get() = if (entry.chain == RecipientChain.CKB) ledgers.ckbPaymentTokens else emptyList()

    fun loadPortfolio() = ledgers.watchedPortfolio(entry, descriptor)

    fun loadStake(): StakePortfolio {
        check(hasStake)
        return ledgers.stakePortfolio(watchAddress = entry.address)
    }

    fun loadStakeRewards(): Balance {
        check(hasStakeRewards)
        return ledgers.stakeRewardBalance(watchAddress = entry.address)
    }

    val activityAssets get() = ledgers.activityAssets().filter { it.fixedChain == null || it.fixedChain == entry.activityChain }

    suspend fun loadActivityAssets() = ledgers.nativeActivityAssets(listOf(descriptor))

    suspend fun loadCkbActivityAssets() = ledgers.ckbActivityAssets(listOf(descriptor))

    fun loadHistory(previous: ChainHistory?, asset: ActivityAsset?) = ledgers.activityHistory(entry.activityChain,
        listOf(ActivitySubject(0, entry.name, descriptor)), previous, asset)

    suspend fun loadActivityAssetDetails(row: IndexedActivity) = ledgers.activityAssetDetails(row)

    fun loadCollectibleContent(content: CollectibleContent, previous: CollectibleContentHistory?): CollectibleContentHistory {
        check(entry.activityChain == ActivityChain.STEM)
        return ledgers.collectibleContentHistory(content, previous)
    }
}
