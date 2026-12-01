package org.stem.wallet

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.math.BigInteger
import kotlinx.coroutines.launch

@Composable
internal fun WatchStakeScreen(model: WalletModel, session: WatchSession, modifier: Modifier, back: () -> Unit) {
    val registry = remember(session) { StakeRead<StakePortfolio>() }
    val rewards = remember(session) { StakeRead<Balance>() }
    var refresh by remember(session) { mutableIntStateOf(0) }
    LaunchedEffect(session, model.foreground, refresh) {
        if (!model.foreground) return@LaunchedEffect
        launch { registry.refresh { model.watchedStake(session) } }
        if (session.hasStakeRewards) launch { rewards.refresh { model.watchedStakeRewards(session) } }
    }
    val portfolio = registry.value
    val validators = remember(portfolio) { portfolio?.validators.orEmpty().filter { it.owned }.sortedBy { it.key } }
    val validatorByKey = remember(portfolio) { portfolio?.validators.orEmpty().associateBy { it.key } }
    val positions = portfolio?.delegations.orEmpty()
    val checking = registry.checking || rewards.checking
    val height = portfolio?.height?.takeUnless { registry.unavailable }
    LazyColumn(modifier.fillMaxSize().testTag("watch-stake"), contentPadding = PaddingValues(horizontal = PageGutter, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item("header") {
            PageHeading(stringResource(R.string.ckb_staking), session.entry.name, stringResource(R.string.back_assets), back = back)
            WalletTextButton(onClick = { refresh++ }, enabled = !checking, icon = R.drawable.stemkey_ic_arrows_clockwise) {
                Text(stringResource(if (checking) R.string.watch_stake_checking else R.string.refresh))
            }
        }
        if (registry.unavailable) item("registry-notice") {
            StakeNotice(if (portfolio == null) R.string.watch_stake_unavailable else R.string.watch_stake_stale)
        }
        if (portfolio != null) item("summary") {
            StakeTotals(portfolio, validators, "watch")
        }
        if (session.hasStakeRewards) item("rewards") {
            WatchRewardBalance(rewards)
        }
        if (portfolio != null) {
            item("validators") { StakeSection(R.string.watch_stake_validators, R.string.watch_stake_no_validators, validators.isEmpty()) }
            items(validators, key = { "validator-${it.key}" }) { validator ->
                val description = validatorStatus(validator)
                Column(Modifier.fillMaxWidth()) {
                    DetailsDisclosure(stakeAmount(validator.bonded), subtitle = description) {
                        ReviewRow(stringResource(R.string.watch_stake_validator_key), validator.key, identifier = true)
                    }
                    if (validator.retiredHeight > 0) StakeWithdrawalStatus(validator.bondWithdrawal(), height)
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
            item("delegations") { StakeSection(R.string.watch_stake_delegations, R.string.watch_stake_no_delegations, positions.isEmpty()) }
            items(positions, key = { "delegation-${it.identity}" }) { position ->
                val description = delegationStatus(position, validatorByKey[position.validator])
                Column(Modifier.fillMaxWidth()) {
                    DetailsDisclosure(stakeAmount(position.active), subtitle = description) {
                        ReviewRow(stringResource(R.string.watch_stake_validator_key), position.validator, identifier = true)
                        ReviewRow(stringResource(R.string.watch_stake_delegation_id), position.identity, identifier = true)
                    }
                    if (position.pending != "0") ReviewRow(stringResource(R.string.watch_stake_unbonding), stakeAmount(position.pending))
                    position.withdrawalFrom(validatorByKey[position.validator])?.let { StakeWithdrawalStatus(it, height) }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
    }
}

internal data class StakeWithdrawal(val block: Long?, val restricted: Boolean = false) {
    fun readyAt(indexedHeight: Long?) = !restricted && block != null && indexedHeight != null && indexedHeight >= block
}

internal fun StakeValidator.bondWithdrawal() = StakeWithdrawal(withdrawalBlock, restricted = frozen && bonded != "0")

internal fun StakeDelegation.withdrawalFrom(validator: StakeValidator?): StakeWithdrawal? = when {
    pending != "0" && cutoff > 0 -> StakeWithdrawal(withdrawalBlock.takeIf { validator != null },
        restricted = validator?.faultIn(activated, cutoff) == true)
    pending != "0" -> null
    active != "0" && activated > 0 && validator != null && validator.retiredHeight > 0 ->
        StakeWithdrawal(validator.withdrawalBlock, restricted = validator.faultIn(activated, validator.retiredHeight))
    else -> null
}

@Composable
internal fun StakeWithdrawalStatus(withdrawal: StakeWithdrawal, indexedHeight: Long?) {
    val block = withdrawal.block
    val colors = MaterialTheme.colorScheme
    val ready = withdrawal.readyAt(indexedHeight)
    val color = if (ready) colors.tertiary else colors.onSurfaceVariant
    val (icon, description) = when {
        withdrawal.restricted -> R.drawable.stemkey_ic_warning to stringResource(R.string.stake_withdrawal_restricted)
        block == null -> R.drawable.stemkey_ic_warning to stringResource(R.string.stake_withdrawal_height_unavailable)
        indexedHeight == null -> R.drawable.stemkey_ic_warning to stringResource(R.string.stake_withdrawal_status_unavailable, block.toString())
        ready -> R.drawable.stemkey_ic_check_circle to stringResource(R.string.stake_withdrawal_ready, block.toString())
        else -> R.drawable.stemkey_ic_clock to stringResource(R.string.stake_withdrawal_locked, block.toString())
    }
    Row(Modifier.testTag("stake-withdrawal-status"), horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        WalletGlyph(icon, 16.dp, color = color)
        Text(description, style = MaterialTheme.typography.bodySmall, color = color)
    }
}

@Composable
internal fun StakeTotals(portfolio: StakePortfolio, validators: List<StakeValidator>, tag: String) {
    val locale = walletLocale()
    val style = MaterialTheme.typography.titleMedium
    fun total(units: BigInteger) = WalletAmount(localizedDecimal(decimalUnits(units.toString(), 8), locale), "CKB", style)
    val bonded = total(validators.fold(BigInteger.ZERO) { sum, entry -> sum + entry.bonded.toBigInteger() })
    val unavailable = WalletAmount("—", "CKB", style)
    val delegated = portfolio.delegations?.sumOf { it.active.toBigInteger() }?.let(::total) ?: unavailable
    val unbonding = portfolio.delegations?.sumOf { it.pending.toBigInteger() }?.let(::total) ?: unavailable
    val columns = rememberAmountColumns(listOf(bonded, delegated, unbonding), MaterialTheme.typography.bodySmall)
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(stringResource(R.string.block_number, portfolio.height.toString()), color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall)
        WalletAmountRow(stringResource(R.string.watch_stake_bonded), bonded, columns, Modifier.testTag("$tag-stake-bonded"))
        WalletAmountRow(stringResource(R.string.watch_stake_delegated), delegated, columns, Modifier.testTag("$tag-stake-delegated"))
        WalletAmountRow(stringResource(R.string.watch_stake_unbonding), unbonding, columns, Modifier.testTag("$tag-stake-unbonding"))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun WatchRewardBalance(rewards: StakeRead<Balance>) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(stringResource(R.string.watch_stake_rewards), style = MaterialTheme.typography.titleMedium)
        val balance = rewards.value
        if (balance != null) {
            Text(stakeAmount(balance.shannons), Modifier.testTag("watch-stake-rewards"), style = MaterialTheme.typography.titleMedium)
            balance.height?.let { height -> Text("Stem · ${stringResource(R.string.block_number, height.toString())}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        if (rewards.unavailable) StakeNotice(if (balance == null) R.string.watch_stake_rewards_unavailable else R.string.watch_stake_rewards_stale)
        else if (balance == null) StakeNotice(R.string.balance_checking)
    }
}

@Composable
internal fun StakeSection(title: Int, empty: Int, isEmpty: Boolean) {
    Box(Modifier.padding(top = 8.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Heading(stringResource(title), compact = true)
            if (isEmpty) StakeNotice(empty)
        }
    }
}

@Composable
internal fun StakeNotice(label: Int) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val warning = label in setOf(R.string.watch_stake_unavailable, R.string.watch_stake_stale,
        R.string.watch_stake_rewards_unavailable, R.string.watch_stake_rewards_stale, R.string.stake_delegations_unavailable)
    if (warning) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            WalletGlyph(R.drawable.stemkey_ic_warning, 16.dp, color = color)
            Text(stringResource(label), style = MaterialTheme.typography.bodySmall, color = color)
        }
    } else Text(stringResource(label), style = MaterialTheme.typography.bodySmall, color = color)
}

@Composable
internal fun validatorStatus(validator: StakeValidator): String = when {
    validator.retiredHeight > 0 -> stringResource(R.string.watch_stake_retired, validator.retiredHeight.toString())
    validator.frozen -> stringResource(R.string.watch_stake_frozen)
    validator.exitEpoch != null -> stringResource(R.string.watch_stake_exit, validator.exitEpoch.toString())
    validator.activeHeight == 0L -> stringResource(R.string.watch_stake_activation, validator.activationEpoch.toString())
    else -> stringResource(R.string.watch_stake_active, validator.activeHeight.toString())
}

@Composable
internal fun delegationStatus(position: StakeDelegation, validator: StakeValidator?): String = when {
    position.activated == 0L -> stringResource(R.string.watch_stake_pending)
    position.pending != "0" && position.cutoff == 0L -> stringResource(R.string.watch_stake_awaiting_checkpoint)
    position.pending != "0" -> stringResource(R.string.watch_stake_checkpointed, position.cutoff.toString())
    validator != null && validator.retiredHeight > 0 -> stringResource(R.string.watch_stake_retired, validator.retiredHeight.toString())
    else -> stringResource(R.string.watch_stake_active, position.activated.toString())
}

@Composable
internal fun stakeAmount(units: String) = "${localizedDecimal(decimalUnits(units, 8), walletLocale())} CKB"
