package org.stem.wallet

import androidx.annotation.StringRes
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

internal enum class BackupSection(@get:StringRes val label: Int) {
    ACCOUNTS(R.string.accounts),
    RECIPIENTS(R.string.saved_recipients),
    WATCHED(R.string.read_only_accounts),
    SPACES(R.string.spaces),
    SHOWCASE(R.string.asset_showcase),
    NETWORK(R.string.network_profile),
    CONTRACTS(R.string.contract_requests),
    WEBSITE_RESULTS(R.string.signed_website_results),
}

@ConsistentCopyVisibility
internal data class BackupCoverage private constructor(private val digests: Map<BackupSection, String>) {
    fun changesSince(saved: BackupCoverage): List<BackupSection> =
        BackupSection.entries.filter { digests[it] != saved.digests[it] }

    fun encode() = JSONObject().apply {
        for ((section, digest) in digests) put(section.name, digest)
    }

    companion object {
        private val digestFormat = Regex("[0-9a-f]{64}")

        fun capture(contents: BackupContents): BackupCoverage {
            val accounts = contents.accounts.encode().getJSONArray("accounts")
            val values = mapOf(
                BackupSection.ACCOUNTS to canonical(accounts),
                BackupSection.RECIPIENTS to unordered(contents.contacts.map(SavedRecipient::encode)),
                BackupSection.WATCHED to unordered(contents.watchedAccounts.map(WatchAccount::encode)),
                BackupSection.SPACES to listOf(
                    unordered(contents.spaces.map(SharedSpace::encode)),
                    unordered(contents.councilResults.map(CouncilResult::encode)),
                    unordered(contents.communities.map(GovernanceCommunity::encode)),
                ).joinToString(",", "[", "]"),
                BackupSection.SHOWCASE to listOf(
                    unordered(contents.showcase.pins.map(AssetPin::encode)),
                    unordered(contents.showcase.covers.map(AssetCover::encode)),
                ).joinToString(",", "[", "]"),
                BackupSection.NETWORK to canonical(contents.profile),
                BackupSection.CONTRACTS to unordered(contents.appHistory.contracts.map(ExternalContract::encode)),
                BackupSection.WEBSITE_RESULTS to unordered(contents.appHistory.websiteResults.map(SavedWebsiteResult::encode)),
            )
            return BackupCoverage(values.mapValues { (_, value) -> WalletBackup.digest(value.toByteArray(Charsets.UTF_8)) })
        }

        fun read(value: JSONObject): BackupCoverage {
            val digests = BackupSection.entries.associateWith { value.getString(it.name) }
            require(digests.values.all(digestFormat::matches))
            return BackupCoverage(digests)
        }

        private fun unordered(rows: List<JSONObject>): String =
            rows.map(::canonical).sorted().joinToString(",", "[", "]")

        private fun canonical(value: Any?): String = when (value) {
            null, JSONObject.NULL -> "null"
            is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") {
                JSONObject.quote(it) + ":" + canonical(value.get(it))
            }
            is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
            is Number -> JSONObject.numberToString(value)
            is Boolean -> value.toString()
            else -> JSONObject.quote(value.toString())
        }
    }
}

internal enum class BackupCopyMethod { FILE, DRIVE, CHECKED, RESTORED }

internal data class BackupCopy(val savedAt: Instant, val method: BackupCopyMethod, val coverage: BackupCoverage) {
    fun encode(): JSONObject = JSONObject().put("version", 1).put("saved_at", savedAt.toString())
        .put("method", method.name).put("sections", coverage.encode())

    companion object {
        fun read(value: JSONObject): BackupCopy {
            require(value.getInt("version") == 1)
            return BackupCopy(Instant.parse(value.getString("saved_at")), BackupCopyMethod.valueOf(value.getString("method")),
                BackupCoverage.read(value.getJSONObject("sections")))
        }
    }
}
