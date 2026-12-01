package org.stem.wallet

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BalanceRefreshTest {
    @Test
    fun ckbReorgUsesBlockIdentityAndDropsSupersededBalanceReads() = runBlocking<Unit> {
        withTimeout(5000) {
            val original = CkbIndexTip(90, "original")
            val replacement = CkbIndexTip(90, "replacement")
            val rolledBack = CkbIndexTip(89, "rolled-back")
            val heads = Channel<CkbIndexTip>(Channel.UNLIMITED)
            val started = CompletableDeferred<Unit>()
            val queued = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val updates = Channel<Pair<CkbIndexTip, String>>(Channel.UNLIMITED)
            val attempted = mutableListOf<CkbIndexTip>()
            val refresh = launch {
                val tips = flow {
                    for (tip in heads) {
                        emit(tip)
                        if (tip == rolledBack) queued.complete(Unit)
                    }
                }
                refreshCkbState(tips, original, 100, load = { tip ->
                    attempted += tip
                    if (tip == replacement) {
                        started.complete(Unit)
                        release.await()
                        "950"
                    } else {
                        "720"
                    }
                }, update = { at, units -> updates.trySend(at to units) }, reportFailure = { throw it })
            }
            heads.send(original)
            heads.send(replacement)
            started.await()
            heads.send(rolledBack)
            queued.await()
            release.complete(Unit)
            assertEquals(rolledBack to "720", updates.receive())
            assertNull(updates.tryReceive().getOrNull())
            refresh.cancelAndJoin()
            assertEquals(listOf(replacement, rolledBack), attempted)
        }
    }

    @Test
    fun ckbScanRetriesWithoutDiscardingTheLastBalanceOrRequiringAnotherBlock() = runBlocking<Unit> {
        withTimeout(5000) {
            val index = CkbIndexTip(91, "active")
            val tips = Channel<CkbIndexTip>(Channel.CONFLATED)
            val updates = Channel<String>(Channel.UNLIMITED)
            val failures = Channel<String>(Channel.UNLIMITED)
            val retrying = CompletableDeferred<Unit>()
            val ready = CompletableDeferred<Unit>()
            var attempts = 0
            val refresh = launch {
                refreshCkbState(tips.receiveAsFlow(), CkbIndexTip(90, "original"), 5, load = {
                    assertEquals(index, it)
                    when (++attempts) {
                        1 -> throw CkbIndexMoved()
                        2 -> error("Indexer temporarily unavailable")
                        else -> {
                            retrying.complete(Unit)
                            ready.await()
                            "1234"
                        }
                    }
                }, update = { _, units -> updates.trySend(units) }, reportFailure = { failures.trySend(it.message.orEmpty()) })
            }
            tips.send(index)
            assertEquals("Indexer temporarily unavailable", failures.receive())
            retrying.await()
            assertNull(updates.tryReceive().getOrNull())
            ready.complete(Unit)
            assertEquals("1234", updates.receive())
            assertNull(failures.tryReceive().getOrNull())
            refresh.cancelAndJoin()
            assertEquals(3, attempts)
        }
    }

    @Test
    fun slowBalanceReadDoesNotQueueOneRefreshPerCommit() = runBlocking<Unit> {
        withTimeout(5000) {
            val heights = Channel<Long>(Channel.CONFLATED)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val updates = Channel<Balance>(Channel.UNLIMITED)
            var reads = 0
            val refresh = launch {
                refreshStemState(heights.receiveAsFlow(), 19, 1000, load = {
                    reads++
                    if (reads == 1) {
                        started.complete(Unit)
                        release.await()
                        Balance("20", 20)
                    } else Balance("276", 276)
                }, heightOf = Balance::height, update = { updates.trySend(it) }, reportFailure = { throw it })
            }
            heights.send(20)
            started.await()
            for (height in 21L..276L) heights.send(height)
            release.complete(Unit)
            assertEquals(20L, updates.receive().height)
            assertEquals(276L, updates.receive().height)
            refresh.cancelAndJoin()
            assertEquals(2, reads)
        }
    }

    @Test
    fun staleIndexReplyKeepsDisplayedBalanceAndRetriesWithoutAnotherCommit() = runBlocking<Unit> {
        withTimeout(5000) {
            val heights = Channel<Long>(Channel.CONFLATED)
            val updates = Channel<Balance>(Channel.UNLIMITED)
            var reads = 0
            val refresh = launch {
                refreshStemState(heights.receiveAsFlow(), 24, 5, load = {
                    reads++
                    if (reads == 1) Balance("24", 24) else Balance("25", 25)
                }, heightOf = Balance::height, update = { updates.trySend(it) }, reportFailure = { throw it })
            }
            heights.send(25)
            assertEquals(Balance("25", 25), updates.receive())
            refresh.cancelAndJoin()
            assertEquals(2, reads)
        }
    }

    @Test
    fun marketProofFailureAndStaleHeightKeepTheLastSnapshotUntilRetrySucceeds() = runBlocking<Unit> {
        data class Snapshot(val height: Long, val bestBid: String)
        withTimeout(5000) {
            val heights = Channel<Long>(Channel.CONFLATED)
            val failed = CompletableDeferred<Exception>()
            val retrying = CompletableDeferred<Unit>()
            val ready = CompletableDeferred<Unit>()
            val updates = Channel<Snapshot>(Channel.UNLIMITED)
            val expected = Snapshot(32, "7")
            var reads = 0
            val refresh = launch {
                refreshStemState(heights.receiveAsFlow(), 31, 5, load = {
                    when (++reads) {
                        1 -> error("Certificate not available yet")
                        2 -> Snapshot(31, "6")
                        else -> {
                            retrying.complete(Unit)
                            ready.await()
                            expected
                        }
                    }
                }, heightOf = Snapshot::height, update = { updates.trySend(it) }, reportFailure = { failed.complete(it) })
            }
            heights.send(32)
            assertEquals("Certificate not available yet", failed.await().message)
            retrying.await()
            assertNull(updates.tryReceive().getOrNull())
            ready.complete(Unit)
            assertEquals(expected, updates.receive())
            refresh.cancelAndJoin()
            assertEquals(3, reads)
        }
    }
}
