package org.stem.wallet

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.math.BigInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch

internal class StakeRead<T> {
    var value by mutableStateOf<T?>(null)
        private set
    var checking by mutableStateOf(false)
        private set
    var unavailable by mutableStateOf(false)
        private set

    suspend fun refresh(read: suspend () -> T) {
        checking = true
        try {
            value = read()
            unavailable = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            unavailable = true
        } finally {
            checking = false
        }
    }
}

@Composable
internal fun StakeScreen(model: WalletModel, modifier: Modifier, open: (Action, String, String) -> Unit,
    rewards: () -> Unit, back: () -> Unit) {
    val registry = remember { StakeRead<StakePortfolio>() }
    val accrued = remember { StakeRead<Balance>() }
    val hasRewards = model.profile?.optJSONObject("staking")?.optBoolean("rewards") == true
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(model.foreground, refresh, hasRewards) {
        if (!model.foreground) return@LaunchedEffect
        launch { snapshotFlow { model.ckbIndex }.conflate().collect { registry.refresh(model::signingStake) } }
        if (hasRewards) launch { accrued.refresh(model::stakeRewardBalance) }
    }
    val portfolio = registry.value
    val canOperate = !model.busy && portfolio != null && !registry.unavailable
    Page(modifier.testTag("wallet-stake-portfolio")) {
        PageHeading(stringResource(R.string.stake_title), model.accounts.selected.displayName(),
            stringResource(R.string.back_assets), enabled = !model.busy, back = back)
        WalletTextButton(onClick = { refresh++ }, enabled = !registry.checking && !accrued.checking && !model.busy,
            icon = R.drawable.stemkey_ic_arrows_clockwise, modifier = Modifier.testTag("wallet-stake-refresh")) {
            Text(stringResource(if (registry.checking || accrued.checking) R.string.watch_stake_checking else R.string.refresh))
        }
        if (registry.unavailable) StakeNotice(if (portfolio == null) R.string.watch_stake_unavailable else R.string.watch_stake_stale)
        if (portfolio != null) {
            val height = portfolio.height.takeUnless { registry.unavailable }
            val owned = remember(portfolio) { portfolio.validators.filter(StakeValidator::owned).sortedBy(StakeValidator::key) }
            val directory = remember(portfolio) { portfolio.validators.associateBy(StakeValidator::key) }
            StakeTotals(portfolio, owned, "wallet")
            if (hasRewards) {
                val balance = accrued.value ?: model.cachedStakeRewardBalance
                PreferenceRow(stringResource(R.string.stake_rewards), balance?.let { stakeAmount(it.shannons) },
                    enabled = !model.busy, icon = R.drawable.stemkey_ic_coins, action = rewards)
                if (accrued.unavailable) StakeNotice(
                    if (balance == null) R.string.watch_stake_rewards_unavailable else R.string.watch_stake_rewards_stale)
            }
            StakeSection(R.string.stake_your_validators, R.string.watch_stake_no_validators, owned.isEmpty())
            for (validator in owned) key(validator.key) {
                OwnedValidator(validator, height, canOperate, open)
            }
            val delegations = portfolio.delegations
            StakeSection(R.string.stake_your_delegations, R.string.watch_stake_no_delegations, delegations?.isEmpty() == true)
            if (delegations == null) StakeNotice(R.string.stake_delegations_unavailable)
            for (position in delegations.orEmpty()) key(position.identity) {
                OwnedDelegation(position, directory[position.validator], height, canOperate, open)
            }
            NetworkValidators(portfolio.validators, height, canOperate, open)
        } else if (hasRewards) {
            PreferenceRow(stringResource(R.string.stake_rewards), enabled = !model.busy, icon = R.drawable.stemkey_ic_coins, action = rewards)
        }
        WalletTextButton(onClick = { open(Action.STAKE_REGISTER, "", "") }, enabled = !model.busy,
            icon = R.drawable.stemkey_ic_plus) {
            Text(stringResource(R.string.stake_register_validator))
        }
    }
}

@Composable
private fun OwnedValidator(validator: StakeValidator, height: Long?, enabled: Boolean, open: (Action, String, String) -> Unit) {
    Column(Modifier.fillMaxWidth().testTag("wallet-owned-validator-${validator.key}"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        DetailsDisclosure(stakeAmount(validator.bonded), subtitle = validatorStatus(validator)) {
            ReviewRow(stringResource(R.string.watch_stake_validator_key), validator.key, identifier = true)
        }
        if (validator.retiredHeight > 0) {
            val withdrawal = validator.bondWithdrawal()
            StakeWithdrawalStatus(withdrawal, height)
            WalletTextButton(onClick = { open(Action.STAKE_WITHDRAW, validator.key, "") },
                enabled = enabled && withdrawal.readyAt(height)) {
                Text(stringResource(R.string.stake_withdraw_bond))
            }
        } else if (validator.exitEpoch == null) {
            WalletTextButton(onClick = { open(Action.STAKE_INCREASE, validator.key, "") }, enabled = enabled && !validator.frozen) {
                Text(stringResource(R.string.stake_increase_bond))
            }
            WalletTextButton(onClick = { open(Action.STAKE_EXIT, validator.key, "") }, enabled = enabled) {
                Text(stringResource(R.string.stake_request_exit))
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun OwnedDelegation(position: StakeDelegation, validator: StakeValidator?, height: Long?, enabled: Boolean,
    open: (Action, String, String) -> Unit) {
    val retired = validator != null && validator.retiredHeight > 0
    val operable = enabled && position.activated != 0L
    val withdrawal = position.withdrawalFrom(validator)
    Column(Modifier.fillMaxWidth().testTag("wallet-owned-delegation-${position.identity}"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        DetailsDisclosure(stakeAmount(position.active), subtitle = delegationStatus(position, validator)) {
            ReviewRow(stringResource(R.string.watch_stake_validator_key), position.validator, identifier = true)
            ReviewRow(stringResource(R.string.watch_stake_delegation_id), position.identity, identifier = true)
        }
        if (position.pending != "0") {
            ReviewRow(stringResource(R.string.watch_stake_unbonding), stakeAmount(position.pending))
            if (withdrawal != null) StakeWithdrawalStatus(withdrawal, height)
            WalletTextButton(onClick = { open(Action.DELEGATE_WITHDRAW, position.validator, position.identity) },
                enabled = operable && withdrawal?.readyAt(height) == true) {
                Text(stringResource(R.string.stake_withdraw_unbonded))
            }
        } else if (retired) {
            if (withdrawal != null) StakeWithdrawalStatus(withdrawal, height)
            WalletTextButton(onClick = { open(Action.DELEGATE_WITHDRAW_RETIRED, position.validator, position.identity) },
                enabled = operable && withdrawal?.readyAt(height) == true) {
                Text(stringResource(R.string.stake_withdraw_retired))
            }
        } else {
            WalletTextButton(onClick = { open(Action.DELEGATE_REDUCE, position.validator, position.identity) },
                enabled = operable && validator?.frozen == false) {
                Text(stringResource(R.string.stake_reduce_this))
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun NetworkValidators(validators: List<StakeValidator>, height: Long?, enabled: Boolean, open: (Action, String, String) -> Unit) {
    var selectedKey by rememberSaveable { mutableStateOf("") }
    var expanded by remember { mutableStateOf(false) }
    StakeSection(R.string.stake_network_validators, R.string.stake_registry_empty, validators.isEmpty())
    val selected = validators.firstOrNull { it.key == selectedKey } ?: validators.firstOrNull(StakeValidator::owned)
        ?: validators.firstOrNull() ?: return
    Box(Modifier.testTag("wallet-stake-validator-select")) {
        WalletDropdownButton(shortAssetId(selected.key), stringResource(R.string.stake_choose_validator)) { expanded = true }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            for (validator in validators) {
                val key = shortAssetId(validator.key)
                DropdownMenuItem(
                    text = { Text(if (validator.owned) stringResource(R.string.stake_owned_validator_option, key) else key) },
                    onClick = { selectedKey = validator.key; expanded = false },
                )
            }
        }
    }
    Text(validatorStatus(selected), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    val locale = walletLocale()
    val bonded = localizedDecimal(capacity(selected.bonded), locale)
    val delegated = localizedDecimal(capacity(selected.delegated), locale)
    ReviewRow(stringResource(R.string.stake_bonded_delegated), "$bonded / $delegated CKB")
    if (selected.activeHeight > 0 && selected.retiredHeight == 0L && selected.exitEpoch == null && !selected.frozen) {
        Secondary(stringResource(R.string.stake_delegate), enabled) { open(Action.DELEGATE, selected.key, "") }
    }
    DetailsDisclosure(stringResource(R.string.stake_other_delegation_actions)) {
        ReviewRow(stringResource(R.string.watch_stake_validator_key), selected.key, identifier = true)
        if (selected.retiredHeight > 0) {
            val knownWithdrawal = selected.withdrawalBlock?.let(::StakeWithdrawal)
            if (knownWithdrawal != null) StakeWithdrawalStatus(knownWithdrawal, height)
            WalletTextButton(onClick = { open(Action.DELEGATE_WITHDRAW_RETIRED, selected.key, "") },
                enabled = enabled && (knownWithdrawal == null || knownWithdrawal.readyAt(height))) {
                Text(stringResource(R.string.stake_withdraw_retired))
            }
        } else {
            WalletTextButton(onClick = { open(Action.DELEGATE_REDUCE, selected.key, "") }, enabled = enabled && !selected.frozen) {
                Text(stringResource(R.string.stake_reduce))
            }
        }
        WalletTextButton(onClick = { open(Action.DELEGATE_WITHDRAW, selected.key, "") }, enabled = enabled) {
            Text(stringResource(R.string.stake_withdraw_unbonded))
        }
    }
}
