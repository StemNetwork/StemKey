package org.stem.wallet

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.withTimeoutOrNull

internal data class Balance(val shannons: String, val height: Long?)
internal data class CkbIndexTip(val height: Long, val hash: String)
internal data class StemTokenBalance(val units: String, val height: Long)

internal enum class AccountRecheck { CHECKED, PARTIAL, UNAVAILABLE }

internal const val NODE_CATCHING_UP = "The node is still catching up. Try refreshing again."

internal class CkbIndexMoved : IllegalStateException("CKB indexer advanced during the Cell scan")

internal suspend fun <T> refreshCkbState(
    tips: Flow<CkbIndexTip>,
    initialTip: CkbIndexTip?,
    retryMillis: Long,
    load: suspend (CkbIndexTip) -> T,
    update: (CkbIndexTip, T) -> Unit,
    reportFailure: (Exception) -> Unit,
) = coroutineScope {
    val pending = tips.conflate().produceIn(this)
    var displayed = initialTip
    var requested = pending.receive()
    while (true) {
        while (requested == displayed) requested = pending.receive()
        try {
            val next = load(requested)
            val newer = pending.tryReceive().getOrNull()
            if (newer != null && newer != requested) {
                requested = newer
                continue
            }
            update(requested, next)
            displayed = requested
            continue
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: CkbIndexMoved) {
            // A changed block invalidates the scan. The next index tip will restart it.
        } catch (failure: Exception) {
            reportFailure(failure)
        }
        requested = withTimeoutOrNull(retryMillis) { pending.receive() } ?: requested
    }
}

internal suspend fun <T> refreshStemState(
    heights: Flow<Long>,
    initialHeight: Long?,
    retryMillis: Long,
    minimumUpdateIntervalMillis: Long = 0,
    load: suspend () -> T,
    heightOf: (T) -> Long?,
    update: (T) -> Unit,
    reportFailure: (Exception) -> Unit,
) = coroutineScope {
    val pending = heights.conflate().produceIn(this)
    var displayed = initialHeight
    var requested = pending.receive()
    while (true) {
        while (displayed != null && requested <= displayed) requested = pending.receive()
        try {
            val next = load()
            val height = checkNotNull(heightOf(next)) { "Stem reply has no committed height" }
            if (height >= requested) {
                displayed = height
                update(next)
                delay(minimumUpdateIntervalMillis)
                continue
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            reportFailure(failure)
        }
        delay(retryMillis)
        val newer = pending.tryReceive().getOrNull()
        if (newer != null) requested = maxOf(requested, newer)
    }
}
