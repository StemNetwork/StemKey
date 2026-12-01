package org.stem.wallet

import org.junit.Assert.assertEquals
import org.junit.Test

class SpaceProposalWorkTest {
    @Test
    fun signedTimeLockNeedsTheChainClockEvenWhenTheDeviceTimePassedUnlock() {
        fun stage(networkTime: Long?) = spaceProposalStage(ready = true, canVote = false, unlock = 200,
            deadline = 400, deviceTime = 260, networkTime = networkTime)

        assertEquals(SpaceProposalStage.CHECK_TIME, stage(null))
        assertEquals(SpaceProposalStage.WAITING_FOR_UNLOCK, stage(199))
        assertEquals(SpaceProposalStage.READY, stage(200))
        assertEquals(SpaceProposalStage.EXPIRED, stage(400))
        assertEquals(SpaceProposalStage.CHECK_TIME, stage(null))
    }

    @Test
    fun signersCanApproveBeforeUnlockAndExpiredWorkTakesPrecedence() {
        fun stage(canVote: Boolean, deviceTime: Long, networkTime: Long?) = spaceProposalStage(ready = false,
            canVote = canVote, unlock = 200, deadline = 400, deviceTime = deviceTime, networkTime = networkTime)

        assertEquals(SpaceProposalStage.NEEDS_APPROVAL, stage(true, 150, null))
        assertEquals(SpaceProposalStage.WAITING_FOR_SIGNATURES, stage(false, 150, 140))
        assertEquals(SpaceProposalStage.EXPIRED, stage(true, 400, 350))
        assertEquals(SpaceProposalStage.EXPIRED, stage(true, 399, 401))
    }
}
