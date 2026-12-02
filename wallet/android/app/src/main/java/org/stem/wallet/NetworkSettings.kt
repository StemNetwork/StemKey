package org.stem.wallet

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import java.net.URI

internal fun ckbRpcUrl(text: String, allowHttp: Boolean): URI? {
    if (text.length > 1024) return null
    val uri = runCatching { URI(text) }.getOrNull() ?: return null
    return uri.takeIf {
        (it.scheme == "https" || (allowHttp && it.scheme == "http")) &&
            it.host != null && it.userInfo == null && it.fragment == null &&
            (it.port == -1 || it.port in 1..65535) && it.rawAuthority?.endsWith(':') == false
    }
}

internal fun stemNodeHost(text: String): String? {
    val host = text.trim().removeSurrounding("[", "]")
    if (host.isEmpty() || host.length > 253 || !host.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in ".-:" }) return null
    val authority = if (':' in host) "[$host]" else host
    return host.takeIf { runCatching { URI("http://$authority").host != null }.getOrDefault(false) }
}

internal data class NodeEndpoints(val ckb: URI, val stemHost: String? = null, val stemPort: Int? = null, val stemHttps: URI? = null) {
    fun changedFrom(profile: JSONObject): Boolean {
        val stem = profile.getJSONObject("stem")
        if (ckb.toString() != profile.getJSONObject("ckb").getString("rpc")) return true
        return if (stemHttps != null) stemHttps.toString() != stem.optString("https_rpc")
            else stemHost != stem.optString("host") || stemPort != stem.optInt("port")
    }

    fun applyTo(profile: JSONObject): JSONObject = JSONObject(profile.toString()).apply {
        getJSONObject("ckb").put("rpc", ckb.toString())
        val stem = getJSONObject("stem")
        if (stemHttps != null) {
            stem.remove("host")
            stem.remove("port")
            stem.put("https_rpc", stemHttps.toString())
        } else {
            stem.remove("https_rpc")
            stem.put("host", stemHost).put("port", stemPort)
        }
    }
}

internal enum class NodeCheckStatus(val label: Int, val icon: Int) {
    CHECKING(R.string.node_check_checking, R.drawable.stemkey_ic_spinner_gap),
    VERIFIED(R.string.node_check_verified, R.drawable.stemkey_ic_check_circle),
    DIFFERENT_DEPLOYMENT(R.string.node_check_different, R.drawable.stemkey_ic_warning),
    UNAVAILABLE(R.string.node_check_unavailable, R.drawable.stemkey_ic_wifi_slash),
}

internal data class NetworkCheck(val ckb: NodeCheckStatus = NodeCheckStatus.CHECKING,
    val stem: NodeCheckStatus = NodeCheckStatus.CHECKING, val saved: Boolean = false) {
    val passed get() = ckb == NodeCheckStatus.VERIFIED && stem == NodeCheckStatus.VERIFIED
}

@Composable
internal fun NetworkSettingsScreen(model: WalletModel, modifier: Modifier, back: () -> Unit, explorers: () -> Unit,
    backLabel: String? = null) {
    val profile = model.profile
    val ckbProfile = profile?.getJSONObject("ckb")
    val stemProfile = profile?.getJSONObject("stem")
    var ckb by rememberSaveable(profile) { mutableStateOf(ckbProfile?.getString("rpc").orEmpty()) }
    val usingHttps = stemProfile?.has("https_rpc") == true
    var stemRpc by rememberSaveable(profile) { mutableStateOf(stemProfile?.optString("https_rpc").orEmpty()) }
    var host by rememberSaveable(profile) { mutableStateOf(stemProfile?.optString("host").orEmpty()) }
    var port by rememberSaveable(profile) { mutableStateOf(stemProfile?.optString("port").orEmpty()) }
    var attempted by rememberSaveable(profile) { mutableStateOf(false) }
    var paste by rememberSaveable { mutableStateOf("") }
    var selectedFile by rememberSaveable { mutableStateOf<String?>(null) }
    var fileError by rememberSaveable { mutableStateOf<String?>(null) }
    var importing by rememberSaveable { mutableStateOf(false) }
    var importOpen by rememberSaveable { mutableStateOf(profile == null) }
    var advanced by rememberSaveable(profile) { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val ckbUrl = ckbRpcUrl(ckb.trim(), BuildConfig.DEBUG)
    val stemUrl = ckbRpcUrl(stemRpc.trim(), allowHttp = false)
    val stemHost = stemNodeHost(host)
    val stemPort = port.trim().takeIf { it.length <= 5 && it.all { digit -> digit in '0'..'9' } }
        ?.toIntOrNull()?.takeIf { it in 1..65535 }
    val endpoints = when {
        ckbUrl == null -> null
        usingHttps -> stemUrl?.let { NodeEndpoints(ckbUrl, stemHttps = it) }
        stemHost != null && stemPort != null -> NodeEndpoints(ckbUrl, stemHost, stemPort)
        else -> null
    }
    val changed = profile != null && (endpoints?.changedFrom(profile) ?: true)
    fun readProfile(content: String) {
        importing = true
        model.importProfile(content)
    }
    val openProfile = rememberWalletFile(32 * 1024, { selectedFile = it; paste = ""; fileError = null }, { fileError = it })
    LaunchedEffect(importing, model.busy) {
        if (importing && !model.busy) {
            importing = false
            if (model.error == null) {
                paste = ""
                selectedFile = null
                importOpen = false
            }
        }
    }
    fun editing() {
        fileError = null
        model.clearNetworkCheck()
        model.dismissError()
    }
    val original = if (profile == null) null else {
        val savedCkb = ckbRpcUrl(checkNotNull(ckbProfile).getString("rpc"), BuildConfig.DEBUG)
        val savedStem = checkNotNull(stemProfile)
        savedCkb?.let {
            if (usingHttps) ckbRpcUrl(savedStem.getString("https_rpc"), false)?.let { rpc -> NodeEndpoints(it, stemHttps = rpc) }
            else NodeEndpoints(it, savedStem.getString("host"), savedStem.getInt("port"))
        }
    }
    val check = model.networkCheck
    val checking = check?.let { it.ckb == NodeCheckStatus.CHECKING || it.stem == NodeCheckStatus.CHECKING } == true
    val input = selectedFile ?: paste
    val candidate = remember(input) {
        input.takeIf(String::isNotBlank)?.let { runCatching { JSONObject(it) }.getOrNull() }
    }
    Page(modifier.testTag("wallet-network-settings"), footer = if (advanced && changed && profile != null) ({
        Primary(stringResource(if (model.busy) R.string.node_check_progress else R.string.node_check_and_save),
            !model.busy, R.drawable.stemkey_ic_arrows_clockwise) {
            focus.clearFocus()
            attempted = true
            endpoints?.let { model.checkNetworkEndpoints(profile, it) }
        }
    }) else null) {
        PageHeading(stringResource(R.string.network), profile?.getString("name"),
            backLabel = backLabel ?: stringResource(R.string.back_settings), enabled = !model.busy, back = back)
        if (profile != null && ckbProfile != null && stemProfile != null) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                NodeHeading(RecipientChain.CKB, check?.ckb ?: connectionStatus(model.ckbStatus, model.ckbBalance != null))
                NodeHeading(RecipientChain.STEM, check?.stem ?: connectionStatus(model.stemStatus, model.stemBalance != null))
            }
            if (!advanced || !changed) {
                Secondary(stringResource(if (checking) R.string.node_check_progress else R.string.node_check_connection),
                    !model.busy && original != null, R.drawable.stemkey_ic_arrows_clockwise) {
                    focus.clearFocus()
                    original?.let { model.checkNetworkEndpoints(profile, it) }
                }
            }
            if (check?.saved == true) Text(stringResource(R.string.node_endpoints_saved),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.tertiary)
        }
        DetailsDisclosure(stringResource(R.string.import_network_profile), expanded = importOpen,
            onExpandedChange = { importOpen = it }) {
            Secondary(stringResource(R.string.node_choose_profile_file), !model.busy, R.drawable.stemkey_ic_file_arrow_up) {
                editing()
                openProfile()
            }
            if (selectedFile == null) Field(stringResource(R.string.paste_network_profile), paste, { paste = it.take(32 * 1024); editing() },
                lines = 3, autoCorrect = false, enabled = !model.busy)
            else WalletTextButton(onClick = { selectedFile = null; editing() }, enabled = !model.busy) {
                Text(stringResource(R.string.paste_network_profile))
            }
            candidate?.optString("name")?.takeIf(String::isNotBlank)?.let {
                Text(it, style = MaterialTheme.typography.titleMedium)
            }
            candidate?.takeIf { profile != null && candidateNetworkChanged(profile, it) }?.let {
                Text(stringResource(R.string.node_import_changes_network), color = MaterialTheme.colorScheme.onSurfaceVariant)
                listOf(RecipientChain.CKB, RecipientChain.STEM).forEach { chain ->
                    it.optJSONObject(chain.profileKey)?.optString("genesis")?.takeIf(String::isNotBlank)?.let { hash ->
                        ReviewRow(stringResource(R.string.node_genesis, chain.label), shortAssetId(hash), identifier = true)
                    }
                }
            }
            Primary(stringResource(R.string.verify_save_profile), input.isNotBlank() && !model.busy) {
                focus.clearFocus()
                readProfile(input)
            }
        }
        Alert(fileError ?: model.error)
        if (profile != null && ckbProfile != null && stemProfile != null) {
            DetailsDisclosure(stringResource(R.string.node_advanced), expanded = advanced, onExpandedChange = { advanced = it }) {
                Field(stringResource(R.string.node_ckb_rpc), ckb, { ckb = it.take(2048); editing() },
                    type = KeyboardType.Uri, autoCorrect = false, isError = attempted && ckbUrl == null, enabled = !model.busy)
                if (attempted && ckbUrl == null) Text(stringResource(if (BuildConfig.DEBUG) R.string.node_ckb_url_format
                    else R.string.node_ckb_url_https), color = MaterialTheme.colorScheme.error)
                if (usingHttps) {
                    Field(stringResource(R.string.node_stem_https_rpc), stemRpc, { stemRpc = it.take(2048); editing() },
                        type = KeyboardType.Uri, autoCorrect = false, isError = attempted && stemUrl == null, enabled = !model.busy)
                    if (attempted && stemUrl == null) Text(stringResource(R.string.node_stem_https_url), color = MaterialTheme.colorScheme.error)
                } else {
                    Field(stringResource(R.string.node_stem_host), host, { host = it.take(512); editing() },
                        type = KeyboardType.Uri, autoCorrect = false, isError = attempted && stemHost == null, enabled = !model.busy)
                    if (attempted && stemHost == null) Text(stringResource(R.string.node_stem_host_format), color = MaterialTheme.colorScheme.error)
                    Field(stringResource(R.string.node_stem_port), port, { port = it.take(16); editing() },
                        type = KeyboardType.Number, isError = attempted && stemPort == null, enabled = !model.busy)
                    if (attempted && stemPort == null) Text(stringResource(R.string.node_stem_port_format), color = MaterialTheme.colorScheme.error)
                }
                DetailsDisclosure(stringResource(R.string.node_profile_details)) {
                    ReviewRow(stringResource(R.string.node_genesis, RecipientChain.CKB.label), ckbProfile.getString("genesis"), identifier = true)
                    ReviewRow(stringResource(R.string.node_genesis, RecipientChain.STEM.label), stemProfile.getString("genesis"), identifier = true)
                    ReviewRow(stringResource(R.string.node_stem_identity), stemProfile.getString("network"), identifier = true)
                }
                PreferenceRow(stringResource(R.string.explorers), icon = R.drawable.stemkey_ic_compass, enabled = !model.busy, action = explorers)
            }
        }
    }
}

private fun connectionStatus(status: String?, balanceAvailable: Boolean) = when {
    status == NODE_CATCHING_UP -> NodeCheckStatus.CHECKING
    status != null -> NodeCheckStatus.UNAVAILABLE
    balanceAvailable -> NodeCheckStatus.VERIFIED
    else -> NodeCheckStatus.CHECKING
}

private fun candidateNetworkChanged(current: JSONObject, candidate: JSONObject): Boolean =
    RecipientChain.entries.any { chain ->
        val previous = current.optJSONObject(chain.profileKey)?.optString("genesis")
        val next = candidate.optJSONObject(chain.profileKey)?.optString("genesis")
        next != null && previous != next
    } || candidate.optJSONObject("stem")?.optString("network")?.let {
        it != current.optJSONObject("stem")?.optString("network")
    } == true

@Composable
private fun NodeHeading(chain: RecipientChain, status: NodeCheckStatus?) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(chain.label, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
        if (status != null) {
            val ink = when (status) {
                NodeCheckStatus.VERIFIED -> colors.tertiary
                NodeCheckStatus.CHECKING -> colors.onSurfaceVariant
                else -> colors.error
            }
            Row(Modifier.testTag("node-check-${chain.profileKey}").semantics { liveRegion = LiveRegionMode.Polite },
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                WalletGlyph(status.icon, 16.dp, color = ink)
                Text(stringResource(status.label), color = ink, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}
