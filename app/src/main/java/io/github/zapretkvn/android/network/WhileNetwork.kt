package io.github.zapretkvn.android.network

import io.github.zapretkvn.networkbootstrap.BootstrapFailureCode
import io.github.zapretkvn.networkbootstrap.BootstrapFailureException
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs [block] as long as there is a physical network. Once it is gone for [graceMillis], the work ends with `NET-101`: without a network every server is
 * silent, so a check would go on for a minute, blame them all and leave the chosen one (2026-12-31).
 */
internal suspend fun <T> DefaultNetworkMonitor.whileThereIsANetwork(block: suspend () -> T): T =
    whilePresent({ told -> observe { told(it.network != null) } }, NETWORK_GONE_GRACE_MILLIS, block)

/** Between Wi-Fi and mobile data Android shows no network for a moment. */
private const val NETWORK_GONE_GRACE_MILLIS = 3_000L

private class NetworkGone : CancellationException("There is no network any more.")

internal suspend fun <T> whilePresent(observe: ((Boolean) -> Unit) -> AutoCloseable, graceMillis: Long, block: suspend () -> T): T = coroutineScope {
    val work = async { runCatching { block() } }
    val watch = launch {
        do awaitPresence(observe, false)
        while (withTimeoutOrNull(graceMillis) { awaitPresence(observe, true) } != null)
        work.cancel(NetworkGone())
    }
    try {
        work.await().getOrThrow()
    } catch (gone: NetworkGone) {
        throw BootstrapFailureException(BootstrapFailureCode.NetworkUnavailable, technicalDetail = "network_gone_during_start")
    } finally {
        watch.cancel()
    }
}

private suspend fun awaitPresence(observe: ((Boolean) -> Unit) -> AutoCloseable, wanted: Boolean) {
    val seen = java.util.concurrent.atomic.AtomicBoolean(false)
    var registration: AutoCloseable? = null
    try {
        suspendCancellableCoroutine { continuation ->
            registration = observe { present -> if (present == wanted && seen.compareAndSet(false, true)) continuation.resume(Unit) }
        }
    } finally {
        registration?.close()
    }
}
