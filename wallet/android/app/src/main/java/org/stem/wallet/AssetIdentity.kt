package org.stem.wallet

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.res.stringResource
import org.json.JSONObject
import java.net.URI

internal data class AssetSeed(val transactionId: String, val index: Long) {
    val reference get() = "$transactionId:$index"

    companion object {
        fun read(point: JSONObject?): AssetSeed? {
            point ?: return null
            val transaction = parseActivityId(point.optString("tx_hash")) ?: return null
            val rawIndex = point.optString("index")
            if (!outPointIndex.matches(rawIndex)) return null
            val index = rawIndex.drop(2).toLong(16)
            return AssetSeed(transaction, index)
        }

        private val outPointIndex = Regex("0x[0-9a-fA-F]{1,8}")
    }
}

internal fun assetPublisherUrl(value: String): URI? {
    if (value.length > 2048 || !value.startsWith("https://", ignoreCase = true)) return null
    val uri = runCatching { URI("https" + value.drop(5)) }.getOrNull() ?: return null
    return uri.takeIf { !it.host.isNullOrBlank() && it.rawUserInfo == null && (it.port == -1 || it.port in 1..65535) }
}

@Composable
internal fun AssetSeedRow(seed: AssetSeed?, explorers: WalletExplorers?) {
    if (seed == null) return
    ReviewRow(stringResource(R.string.asset_issuance_seed), seed.reference, identifier = true)
    ExplorerAction(explorers?.transaction(RecipientChain.STEM, seed.transactionId), stringResource(R.string.asset_view_seed))
}

@Composable
internal fun AssetMetadataLink(label: String, value: String, openLabel: String?) {
    if (value.isBlank()) return
    ReviewRow(label, value, identifier = true)
    if (openLabel != null) ExplorerAction(assetPublisherUrl(value), openLabel)
}

@Composable
internal fun BridgedTokenIdentity(token: BridgeToken, explorers: WalletExplorers) {
    key(token.id) {
        DetailsDisclosure(stringResource(R.string.asset_identity), shortAssetId(token.id)) {
            ReviewRow(stringResource(R.string.asset_library_original_type), token.id, identifier = true)
            ExplorerAction(explorers.asset(RecipientChain.CKB, token.id),
                stringResource(R.string.view_chain_explorer, RecipientChain.CKB.label))
            ReviewRow(stringResource(R.string.asset_library_wrapped_type), token.wrappedTypeHash, identifier = true)
            ExplorerAction(explorers.asset(RecipientChain.STEM, token.wrappedTypeHash),
                stringResource(R.string.view_chain_explorer, RecipientChain.STEM.label))
            ReviewRow(stringResource(R.string.capped_decimals), localizedDecimal(token.decimals.toString(), walletLocale()))
        }
    }
}

@Composable
internal fun CappedTokenIdentity(token: CappedToken, explorers: WalletExplorers? = null, browseMetadata: Boolean = false) {
    key(token.id) {
        DetailsDisclosure(stringResource(R.string.asset_identity), shortAssetId(token.id)) {
            ReviewRow(stringResource(R.string.capped_type_hash), token.id, identifier = true)
            token.controllerTypeHash?.let {
                ReviewRow(stringResource(R.string.asset_controller_type), it, identifier = true)
            }
            AssetSeedRow(token.seed, explorers)
            ReviewRow(stringResource(R.string.capped_decimals), localizedDecimal(token.decimals.toString(), walletLocale()))
            AssetMetadataLink(stringResource(R.string.capped_metadata), token.uri,
                stringResource(R.string.asset_open_metadata).takeIf { browseMetadata })
            ExplorerAction(explorers?.asset(RecipientChain.STEM, token.id))
        }
    }
}

@Composable
internal fun SporeAssetIdentity(route: SporeRoute, metadata: SporeIdentity?, holding: SporeHolding?, explorers: WalletExplorers) {
    key(route.id) {
        DetailsDisclosure(stringResource(R.string.asset_identity), shortAssetId(route.id)) {
            ReviewRow(stringResource(R.string.proposal_spore_id), route.id, identifier = true)
            ReviewRow(stringResource(R.string.asset_library_original_type), route.originalTypeHash, identifier = true)
            holding?.ckbTransaction?.let {
                ExplorerAction(explorers.transaction(RecipientChain.CKB, it), stringResource(R.string.view_ckb_origin_explorer))
            }
            ReviewRow(stringResource(R.string.asset_library_wrapped_type), route.nativeTypeHash, identifier = true)
            if (holding?.stemOwned == true) ExplorerAction(explorers.asset(RecipientChain.STEM, route.nativeTypeHash),
                stringResource(R.string.view_chain_explorer, RecipientChain.STEM.label))
            metadata?.let { SporeContentFacts(it) }
        }
    }
}
