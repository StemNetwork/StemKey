package org.stem.wallet

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import org.json.JSONObject

@Composable
internal fun AppContractReview(model: WalletModel, request: AppRequest, grant: AppGrant, summary: JSONObject,
    modifier: Modifier, back: () -> Unit) {
    val account = model.accounts.entries.firstOrNull { it.index == grant.account }?.displayName().orEmpty()
    val from = listOfNotNull(grant.origin, model.appDevice(grant)).joinToString(" · ")
    ContractTransactionReview(model, request.title, account, from, summary, request.content, modifier, back = back) {
        model.signAppRequest(request.id)
    }
}

@Composable
internal fun ContractTransactionReview(model: WalletModel, title: String, account: String, source: String, summary: JSONObject,
    requestData: String, modifier: Modifier, external: Boolean = false, expired: Boolean = false, back: () -> Unit, sign: () -> Unit) {
    val inputs = summary.getJSONArray("inputs").objects()
    val outputs = summary.getJSONArray("outputs").objects()
    val groups = summary.getJSONArray("groups").objects()
    val dependencies = summary.getJSONArray("dependencies").objects()
    val headers = summary.getJSONArray("headers").objects()
    val extraWitnesses = summary.optJSONArray("extra_witnesses")?.objects().orEmpty()
    val dao = summary.optJSONArray("dao")?.objects().orEmpty()
    val ckb = summary.getString("chain") == "ckb"
    val network = if (ckb) RecipientChain.CKB.label else RecipientChain.STEM.label
    val ownGroup = summary.getInt("wallet_group")
    val locale = walletLocale()
    fun amount(key: String) = localizedDecimal(capacity(summary.getString(key)), locale)
    val fee = stringResource(R.string.network_fee_amount, amount("fee"))
    val needsReview = expired || model.error?.let {
        it.endsWith("Cell is spent or unavailable") || it == "Transaction has expired" ||
            it.startsWith("A Header Dep is outside") || it.startsWith("Contract signing material changed")
    } == true
    Page(modifier, footer = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (dao.isNotEmpty() && !needsReview) Text(fee, Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            if (needsReview) Primary(stringResource(R.string.contract_back_request), !model.busy, back)
            else Primary(stringResource(when {
                model.busy -> R.string.contract_signing
                external -> R.string.contract_sign
                else -> R.string.contract_sign_return
            }), !model.busy, R.drawable.stemkey_ic_signature, sign)
        }
    }) {
        PageHeading(stringResource(if (dao.isEmpty()) R.string.contract_transaction_review else R.string.contract_dao_review),
            title, stringResource(R.string.contract_back_request_link), !model.busy, back)
        Alert(if (expired) stringResource(R.string.contract_expired) else model.error)
        ReviewRow(stringResource(if (external) R.string.contract_source else R.string.website), source)
        Text(stringResource(R.string.contract_signing_on_network, account, network), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (dao.isNotEmpty()) DaoTransactionReview(dao)
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.contract_wallet_capacity), style = MaterialTheme.typography.titleMedium)
            val inputLabel = if (dao.any { it.getString("action") == "claim" }) R.string.contract_dao_inputs else R.string.contract_inputs
            val outputLabel = if (dao.isEmpty()) R.string.contract_returned else R.string.contract_wallet_outputs
            ReviewRow(stringResource(inputLabel), "${amount("wallet_inputs")} CKB")
            ReviewRow(stringResource(outputLabel), "${amount("wallet_outputs")} CKB")
            if (dao.isEmpty()) Text(fee, color = MaterialTheme.colorScheme.onSurfaceVariant)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        Text(stringResource(if (external) R.string.contract_external_signing_scope else R.string.contract_website_signing_scope, ownGroup + 1),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        DetailsDisclosure(stringResource(R.string.contract_input_cells, inputs.size)) {
            inputs.forEachIndexed { index, input -> ContractCell(stringResource(R.string.contract_input_number, index + 1), input) }
        }
        DetailsDisclosure(stringResource(R.string.contract_output_cells, outputs.size)) {
            outputs.forEachIndexed { index, output -> ContractCell(stringResource(R.string.contract_output_number, index + 1), output) }
        }
        DetailsDisclosure(stringResource(R.string.contract_script_groups, groups.size)) {
            groups.forEach { group ->
                val index = group.getInt("index")
                val label = stringResource(if (ownGroup == index) R.string.contract_own_script_group else R.string.contract_script_group,
                    index + 1, group.getString("kind"))
                Text(label, style = MaterialTheme.typography.titleMedium)
                val locations = listOf("inputs" to R.string.contract_inputs, "outputs" to R.string.contract_outputs).mapNotNull { (key, name) ->
                    val entries = group.getJSONArray(key)
                    if (entries.length() == 0) null
                    else "${stringResource(name)} ${(0 until entries.length()).joinToString(", ") { (entries.getInt(it) + 1).toString() }}"
                }
                Text(locations.joinToString(" · "), color = MaterialTheme.colorScheme.onSurfaceVariant)
                ContractScript(group.getJSONObject("script"))
                group.optJSONObject("message")?.let { ContractData(stringResource(R.string.contract_group_message), it) }
                group.optJSONObject("proof")?.let { ContractData(stringResource(R.string.contract_proof_data), it) }
                group.optJSONObject("seal")?.let { ContractData(stringResource(R.string.contract_seal), it) }
                group.optJSONArray("witnesses")?.objects()?.forEach { witness ->
                    ContractData(stringResource(R.string.contract_witness_number, witness.getInt("index") + 1), witness.getJSONObject("data"))
                }
            }
        }
        if (extraWitnesses.isNotEmpty()) DetailsDisclosure(stringResource(R.string.contract_extra_witnesses, extraWitnesses.size)) {
            extraWitnesses.forEach { ContractData(stringResource(R.string.contract_witness_number, it.getInt("index") + 1), it.getJSONObject("data")) }
        }
        DetailsDisclosure(stringResource(R.string.contract_dependencies, dependencies.size + headers.size)) {
            dependencies.forEach { row ->
                ReviewRow(stringResource(R.string.contract_cell_dep), contractPoint(row.getJSONObject("out_point")), identifier = true)
                ReviewRow(stringResource(R.string.contract_data_hash), row.getString("data_hash"), identifier = true)
            }
            headers.forEach { row ->
                ReviewRow(stringResource(R.string.contract_header_dep, row.getLong("height")), row.getString("hash"), identifier = true)
            }
        }
        DetailsDisclosure(stringResource(R.string.transaction_details)) {
            ReviewRow(stringResource(R.string.transaction_id), summary.getString("tx_id"), identifier = true)
            ReviewRow(stringResource(if (ckb) R.string.contract_ckb_height else R.string.contract_stem_height), summary.getLong("height").toString())
            if (!summary.isNull("expires_height")) ReviewRow(stringResource(R.string.contract_expiry_height), summary.getLong("expires_height").toString())
        }
        ContractDataDisclosure(requestData) {
            val transactionId = summary.getString("tx_id").removePrefix("0x")
            JsonDocumentActions(stringResource(R.string.contract_save_data), stringResource(R.string.contract_copy_data),
                "stem-transaction-${transactionId.take(12)}.json", requestData, enabled = !model.busy)
        }
    }
}

private const val CONTRACT_PREVIEW_LIMIT = 1200

@Composable
internal fun ContractDataDisclosure(content: String, signed: Boolean = false, export: @Composable () -> Unit = {}) {
    DetailsDisclosure(stringResource(if (signed) R.string.contract_signed_data else R.string.contract_full_data)) {
        export()
        val (preview, shortened) = remember(content) {
            val formatted = if (content.length <= CONTRACT_PREVIEW_LIMIT) JSONObject(content).toString(2) else content
            val shortened = formatted.length > CONTRACT_PREVIEW_LIMIT
            val excerpt = if (shortened) formatted.take(CONTRACT_PREVIEW_LIMIT).dropLastWhile(Char::isHighSurrogate) + "…" else formatted
            excerpt to shortened
        }
        if (shortened) Text(stringResource(R.string.contract_data_shortened),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        SelectionContainer {
            Text(preview, Modifier.fillMaxWidth().testTag("contract-json-preview"),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, textDirection = TextDirection.Ltr))
        }
    }
}

@Composable
private fun DaoTransactionReview(actions: List<JSONObject>) {
    val locale = walletLocale()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        actions.forEachIndexed { index, action ->
            if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            val isInput = action.has("input")
            val location = stringResource(if (isInput) R.string.contract_input_number else R.string.contract_output_number,
                action.getInt(if (isInput) "input" else "output") + 1)
            val owner = stringResource(if (action.getBoolean("wallet")) R.string.contract_signing_account else R.string.contract_other_lock)
            val kind = action.getString("action")
            val title = stringResource(when (kind) {
                "deposit" -> R.string.contract_dao_deposit
                "prepare" -> R.string.contract_dao_prepare
                else -> R.string.contract_dao_claim
            })
            fun amount(key: String) = "${localizedDecimal(capacity(action.getString(key)), locale)} CKB"
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text("$location · $owner", color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
            }
            ReviewRow(stringResource(R.string.contract_dao_principal), amount("principal"))
            when (kind) {
                "prepare" -> {
                    ReviewRow(stringResource(R.string.contract_dao_deposit_block), action.getLong("deposit_height").toString())
                    if (action.getBoolean("holder_changed")) {
                        if (action.isNull("new_holder")) {
                            Text(stringResource(R.string.contract_dao_holder_changed), color = MaterialTheme.colorScheme.error)
                        } else {
                            ReviewRow(stringResource(R.string.contract_dao_new_holder), action.getString("new_holder"), identifier = true)
                        }
                    }
                }
                "claim" -> {
                    ReviewRow(stringResource(R.string.contract_dao_compensation), amount("compensation"))
                    ReviewRow(stringResource(R.string.contract_dao_claimable), amount("claimable"), emphasized = true)
                    ReviewRow(stringResource(R.string.contract_dao_matured_at), daoEpoch(action.getJSONObject("minimum_epoch")))
                    DetailsDisclosure(stringResource(R.string.contract_dao_lock_details)) {
                        ReviewRow(stringResource(R.string.contract_dao_deposit_block), action.getLong("deposit_height").toString())
                        ReviewRow(stringResource(R.string.contract_dao_prepare_block), action.getLong("prepare_height").toString())
                        ReviewRow(stringResource(R.string.contract_dao_time_lock), daoEpoch(action.getJSONObject("requested_epoch")))
                    }
                }
            }
        }
    }
}

@Composable
private fun daoEpoch(epoch: JSONObject): String {
    val number = epoch.getLong("number")
    val index = epoch.getLong("index")
    return if (index == 0L) stringResource(R.string.contract_dao_epoch, number.toString())
    else stringResource(R.string.contract_dao_epoch_fraction, number.toString(), index.toString(), epoch.getLong("length").toString())
}

@Composable
private fun ContractCell(title: String, cell: JSONObject) {
    val label = if (cell.getBoolean("wallet")) "$title · ${stringResource(R.string.contract_signing_account)}" else title
    val amount = localizedDecimal(capacity(cell.getString("capacity")), walletLocale())
    ReviewRow(label, "$amount CKB")
    if (!cell.isNull("address")) ReviewRow(stringResource(R.string.contract_cell_address), cell.getString("address"), identifier = true)
    cell.optJSONObject("out_point")?.let { ReviewRow("OutPoint", contractPoint(it), identifier = true) }
    cell.optJSONObject("since")?.let {
        val metric = when (it.getString("name")) {
            "Absolute block height" -> R.string.contract_since_absolute_block
            "Relative block height" -> R.string.contract_since_relative_block
            "Absolute epoch" -> R.string.contract_since_absolute_epoch
            "Relative epoch" -> R.string.contract_since_relative_epoch
            "Absolute timestamp" -> R.string.contract_since_absolute_time
            "Relative timestamp" -> R.string.contract_since_relative_time
            else -> R.string.contract_dao_time_lock
        }
        ReviewRow(stringResource(metric), it.getString("raw"))
    }
    Text(stringResource(R.string.contract_lock_script), style = MaterialTheme.typography.titleMedium)
    ContractScript(cell.getJSONObject("lock"))
    cell.getJSONArray("types").objects().forEach { type ->
        Text(stringResource(R.string.contract_type_script), style = MaterialTheme.typography.titleMedium)
        ContractScript(type)
    }
    ContractData(stringResource(R.string.contract_cell_data), cell.getJSONObject("data"))
}

@Composable
private fun ContractScript(value: JSONObject) {
    val script = value.getJSONObject("script")
    ReviewRow(stringResource(R.string.contract_script_hash), value.getString("hash"), identifier = true)
    ReviewRow(stringResource(R.string.contract_code_hash, script.getString("hash_type")), script.getString("code_hash"), identifier = true)
    val args = script.getString("args")
    if (args.length > 2) ReviewRow(stringResource(if (args.length <= 130) R.string.contract_arguments else R.string.contract_arguments_preview),
        args.take(130), identifier = true)
}

@Composable
private fun ContractData(label: String, value: JSONObject) {
    val size = value.getInt("size")
    if (size == 0) return
    ReviewRow(stringResource(R.string.contract_data_size, label, size), value.getString("hash"), identifier = true)
    ReviewRow(stringResource(if (size <= 64) R.string.contract_data_hex else R.string.contract_data_preview),
        value.getString("preview"), identifier = true)
}

private fun contractPoint(value: JSONObject) = value.getString("tx_hash") + " · " + value.getString("index")
