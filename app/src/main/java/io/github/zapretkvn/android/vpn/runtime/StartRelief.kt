package io.github.zapretkvn.android.vpn.runtime

import android.os.SystemClock
import io.github.zapretkvn.clientreports.ClientReportContract
import io.github.zapretkvn.clientreports.StartFacts
import kotlinx.coroutines.delay

/**
 * TEMPORARY, until the start is written anew (owner 2027-01-01 15:33). Every third first attempt of a phone hung 16 s without a byte, and the next one on the
 * same line, over new connections, worked in 86 %. So while nothing at all has come through the line, its silent connections are opened anew after
 * [AT_MILLIS], inside the same start; the core closes only those (core patch 0089), what goes past the VPN is not touched. The report says whether it helped
 * ([StartFacts.fresh]), which also answers whether single connections hang or the whole start.
 */
internal class StartRelief(private val from: Long, private val now: () -> Long = SystemClock::elapsedRealtime) {
    @Volatile
    var times = 0
        private set

    @Volatile
    var firstMillis: Long? = null
        private set

    suspend fun run(carries: () -> Boolean, openAnew: (quietMillis: Long) -> Unit) {
        for (at in AT_MILLIS) {
            delay((from + at - now()).coerceAtLeast(0))
            if (carries()) return
            if (firstMillis == null) firstMillis = (now() - from).coerceIn(0, ClientReportContract.MAX_ELAPSED_MS)
            times++
            openAnew(QUIET_MILLIS)
        }
    }

    companion object {
        /** 90 of 100 good first attempts have carried something by 4.3 s, half of them by 1.2 s (field, 451 attempts of 0.8.4 and 0.8.5). */
        val AT_MILLIS = longArrayOf(3_000L, 6_000L, 10_000L)

        /** A connection that said something in this time is slow and not silent. */
        const val QUIET_MILLIS = 2_000L
    }
}
