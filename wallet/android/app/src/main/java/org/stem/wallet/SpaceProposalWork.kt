package org.stem.wallet

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.time.Instant

internal enum class SpaceProposalStage(val label: Int, val icon: Int) {
    READY(R.string.approval_ready_to_broadcast, R.drawable.stemkey_ic_check_circle),
    NEEDS_APPROVAL(R.string.approval_needs_your_approval, R.drawable.stemkey_ic_signature),
    AWAITING_CONFIRMATION(R.string.space_waiting_for_confirmation, R.drawable.stemkey_ic_list_bullets),
    CHECK_TIME(R.string.space_clock_check_section, R.drawable.stemkey_ic_arrows_clockwise),
    WAITING_FOR_UNLOCK(R.string.space_clock_wait_section, R.drawable.stemkey_ic_clock),
    WAITING_FOR_SIGNATURES(R.string.approval_waiting_for_signatures, R.drawable.stemkey_ic_clock),
    EXPIRED(R.string.space_stage_expired, R.drawable.stemkey_ic_timer),
}

internal fun spaceProposalStage(ready: Boolean, canVote: Boolean, unlock: Long, deadline: Long,
    deviceTime: Long, networkTime: Long?): SpaceProposalStage = when {
    deviceTime >= deadline || networkTime != null && networkTime >= deadline -> SpaceProposalStage.EXPIRED
    !ready -> if (canVote) SpaceProposalStage.NEEDS_APPROVAL else SpaceProposalStage.WAITING_FOR_SIGNATURES
    unlock == 0L -> SpaceProposalStage.READY
    networkTime == null -> SpaceProposalStage.CHECK_TIME
    networkTime < unlock -> SpaceProposalStage.WAITING_FOR_UNLOCK
    else -> SpaceProposalStage.READY
}

internal data class SpaceProposalWork(val proposal: SpaceProposal, val stage: SpaceProposalStage, val member: Boolean) {
    val needsAttention get() = member && (stage == SpaceProposalStage.READY || stage == SpaceProposalStage.NEEDS_APPROVAL)
}

internal class SpaceProposalClock {
    var now by mutableLongStateOf(Instant.now().epochSecond)
    val times = mutableStateMapOf<RecipientChain, Long>()
    val failures = mutableStateMapOf<RecipientChain, Boolean>()
    val retries = mutableStateMapOf<RecipientChain, Int>()

    fun refresh(chain: RecipientChain) { retries[chain] = (retries[chain] ?: 0) + 1 }

    fun stage(proposal: SpaceProposal, canVote: Boolean) = spaceProposalStage(proposal.ready,
        canVote, proposal.space.unlockAt, proposal.deadline, now, times[proposal.space.chain])
}

@Composable
internal fun rememberSpaceProposalClock(model: WalletModel, active: Boolean): SpaceProposalClock {
    val profile = model.profile
    val clock = remember(model, profile) { SpaceProposalClock() }
    val proposals = if (active) model.sharedProposals.filter { model.spaceReceipt(it) == null && model.councilResult(it) == null }
        else emptyList()
    val foreground = model.foreground && proposals.isNotEmpty()
    LaunchedEffect(clock, foreground) {
        if (foreground) while (true) {
            clock.now = Instant.now().epochSecond
            delay(1_000)
        }
    }
    for (chain in RecipientChain.entries) {
        val readTime = foreground && proposals.any { it.ready && it.space.chain == chain && it.space.unlockAt != 0L && !it.expired }
        LaunchedEffect(clock, model, chain, readTime, clock.retries[chain]) {
            clock.times.remove(chain)
            clock.failures.remove(chain)
            if (readTime) while (true) {
                try {
                    clock.times[chain] = model.spaceNetworkTime(chain)
                    clock.failures.remove(chain)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    clock.times.remove(chain)
                    clock.failures[chain] = true
                }
                delay(4_000)
            }
        }
    }
    return clock
}

internal fun WalletModel.proposalWork(clock: SpaceProposalClock): List<SpaceProposalWork> = sharedProposals.asSequence()
    .filter { councilResult(it) == null }
    .mapNotNull { proposal ->
        val member = proposal.member(account?.optString(proposal.space.chain.profileKey))
        val receipt = spaceReceipt(proposal)
        val stage = when {
            receipt == null -> clock.stage(proposal, member.canVote())
            receipt.pending -> SpaceProposalStage.AWAITING_CONFIRMATION
            else -> return@mapNotNull null
        }
        SpaceProposalWork(proposal, stage, member != null)
    }
    .filter { it.stage != SpaceProposalStage.EXPIRED }
    .sortedWith(compareBy<SpaceProposalWork> { it.stage }.thenBy { it.proposal.deadline }.thenBy { it.proposal.id })
    .toList()
