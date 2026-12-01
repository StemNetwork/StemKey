package org.stem.wallet

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

internal class AssetTokenBalance {
    var value by mutableStateOf(TokenBalanceView())
    var ckbTip: CkbIndexTip? = null
        private set
    var stemHeight: Long? = null
        private set

    fun publish(at: CkbIndexTip, units: String) {
        if (ckbTip?.let { it.height > at.height } == true) return
        ckbTip = at
        value = TokenBalanceView(units)
    }

    fun publish(balance: StemTokenBalance) {
        if (stemHeight?.let { it > balance.height } == true) return
        stemHeight = balance.height
        value = TokenBalanceView(balance.units)
    }
}

internal data class AssetSporeCheck(val holding: SporeHolding? = null, val metadata: SporeIdentity? = null, val failed: Boolean = false) {
    val owned get() = holding?.takeIf { it.ckbOwned || it.stemOwned }
}

internal class AssetBrowseCache {
    val capped = AssetInventoryState<CappedToken>()
    val collectibles = AssetInventoryState<NativeCollectible>()
    val ckbTypes = AssetInventoryState<CkbTypedHolding>()
    val spores = mutableStateMapOf<String, AssetSporeCheck>()
    private val tokenBalances = mutableMapOf<Pair<String, RecipientChain>, AssetTokenBalance>()
    var refreshRevision by mutableIntStateOf(0)
        private set
    var refreshing by mutableStateOf(false)
        private set
    var refreshSucceeded by mutableStateOf<Boolean?>(null)
        private set
    var refreshSubject by mutableStateOf<AssetBrowseSelection?>(null)
        private set

    fun tokenBalance(id: String, chain: RecipientChain) =
        tokenBalances.getOrPut(id to chain) { AssetTokenBalance() }

    suspend fun checkSpore(model: WalletModel, route: SporeRoute, revision: Int) = checkAsset {
        val holding = model.sporeHolding(route)
        if (revision == refreshRevision) {
            spores[route.id] = AssetSporeCheck(holding, holding?.metadata ?: spores[route.id]?.metadata)
        }
        true
    }.also { checked ->
        if (!checked && revision == refreshRevision) {
            spores[route.id] = (spores[route.id] ?: AssetSporeCheck()).copy(failed = true)
        }
    }

    suspend fun refresh(model: WalletModel, readCapped: Boolean = false, readCollectibles: Boolean = false,
        routes: List<SporeRoute> = emptyList(), tokens: List<BridgeToken> = emptyList(), subject: AssetBrowseSelection? = null,
        readCkbTypes: Boolean = false) {
        if (refreshing) return
        refreshing = true
        refreshRevision++
        refreshSucceeded = null
        refreshSubject = subject
        val cappedGeneration = if (readCapped) ++capped.refresh else null
        val collectibleGeneration = if (readCollectibles) ++collectibles.refresh else null
        val ckbGeneration = if (readCkbTypes) ++ckbTypes.refresh else null
        try {
            refreshSucceeded = coroutineScope {
                val capacity = if (subject == null || tokens.isNotEmpty()) async { model.recheckAccountBalances() } else null
                val checks = buildList {
                    if (subject == null && capacity != null) add(async { capacity.await() == AccountRecheck.CHECKED })
                    if (cappedGeneration != null) add(async { capped.read(cappedGeneration, model::cappedTokens) })
                    if (collectibleGeneration != null) add(async { collectibles.read(collectibleGeneration, model::nativeCollectibles) })
                    if (ckbGeneration != null) add(async { ckbTypes.read(ckbGeneration, model::ckbTypedHoldings) })
                    if (routes.isNotEmpty()) add(async {
                        routes.map { checkSpore(model, it, refreshRevision) }.all { it }
                    })
                    if (tokens.isNotEmpty()) {
                        add(async {
                            capacity?.await()
                            val tip = model.ckbIndex
                            tip != null && tokens.map { token ->
                                checkAsset {
                                    val units = model.ckbTokenBalance(token, tip)
                                    if (model.ckbIndex != tip) return@checkAsset false
                                    tokenBalance(token.id, RecipientChain.CKB).publish(tip, units)
                                    true
                                }
                            }.all { it }
                        })
                        add(async {
                            tokens.map { token ->
                                checkAsset {
                                    val balance = model.stemTokenBalance(token)
                                    if (model.stemHead?.let { it > balance.height } == true) return@checkAsset false
                                    tokenBalance(token.id, RecipientChain.STEM).publish(balance)
                                    true
                                }
                            }.all { it }
                        })
                    }
                }
                checks.awaitAll().all { it }
            }
        } finally {
            refreshing = false
        }
    }
}

internal suspend fun checkAsset(load: suspend () -> Boolean): Boolean = try {
    load()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    false
}
