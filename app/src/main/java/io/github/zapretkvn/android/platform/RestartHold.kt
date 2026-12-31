package io.github.zapretkvn.android.platform

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import io.github.zapretkvn.android.apps.AppScopeMode
import io.github.zapretkvn.android.diagnostics.RuntimeLog
import io.github.zapretkvn.android.engines.singbox.RouteSpec

/** Everything Android was told about a TUN, the programs in the order they were given. */
internal data class TunShape(
    val sessionName: String,
    val mtu: Int,
    val addresses: List<RouteSpec>,
    val dns: List<String>,
    val routes: List<RouteSpec>,
    val mode: AppScopeMode,
    val packages: List<String>,
)

/**
 * The TUN between two sessions (owner 2026-12-27, the same as `TrafficHold` of Windows). A full restart used to close the TUN of the old session
 * before the new one was ready, and for these seconds every program of the VPN went straight, from the person's own address.
 *
 * Now the TUN of the old session stays open while the core is restarted: nobody reads it, so the programs wait, and their packets lie in its queue.
 * The new session takes the SAME descriptor when it wants the same TUN, and Android is not asked at all. That is the only way without a hole:
 * even its «seamless» replacement removes the old interface 10 to 50 ms before the new one has its route, and with another list of programs it takes
 * the rules of the old network away first (1.2 s). A session that wants another TUN gets a new one, and the kept one is closed right after it, before the
 * core listens ([replaced]).
 * Android removes the TUN with the process, however the process ends. Proof: `RestartHoldLiveInstrumentedTest`.
 */
internal class RestartHold {
    private var pending = false
    private var kept: ParcelFileDescriptor? = null
    private var shape: TunShape? = null
    private var since = 0L
    private var exchanged = false

    /** A session with an open TUN is about to be replaced: from now on a closing session leaves its TUN here ([keep]). */
    @Synchronized
    fun begin() {
        if (pending) return
        pending = true
        exchanged = false
        since = SystemClock.elapsedRealtime()
    }

    /** false = no restart is going on, the caller closes its TUN itself. */
    @Synchronized
    fun keep(descriptor: ParcelFileDescriptor, of: TunShape): Boolean {
        if (!pending) return false
        val before = kept
        kept = descriptor
        shape = of
        runCatching { before?.close() }
        return true
    }

    /** The kept TUN, when it is exactly the one the new session wants. */
    @Synchronized
    fun take(wanted: TunShape): ParcelFileDescriptor? {
        val current = kept?.takeIf { shape == wanted } ?: return null
        kept = null
        shape = null
        return current
    }

    /**
     * Another TUN has just been created beside the kept one: the kept one goes now. Both have the same address, and with the end of an address Android
     * destroys every socket on it: closed later, the old TUN took the listening socket of the new core with it, and every TCP connection of every program
     * was refused until the next restart (0.7.39 to 0.7.54, after any change of the programs, the routes or the DNS). The programs already belong to the
     * new TUN and wait in its queue meanwhile. [carriers]: how many interfaces have the address of the TUN now.
     */
    fun replaced(carriers: () -> Int) {
        val old = synchronized(this) {
            kept.also {
                kept = null
                shape = null
                if (it != null) exchanged = true
            }
        } ?: return
        runCatching { old.close() }
        val until = SystemClock.elapsedRealtime() + GONE_WITHIN_MILLIS
        while (SystemClock.elapsedRealtime() < until && runCatching(carriers).getOrDefault(0) > 1) SystemClock.sleep(LOOK_MILLIS)
        SystemClock.sleep(SOCKETS_GONE_MILLIS)   // the network daemon hears of the end of the address a moment later
    }

    /** The new session stands, or there will be none: what is still kept is closed, and the next closing session closes its TUN as always. */
    @Synchronized
    fun end() {
        if (!pending) return
        pending = false
        val left = kept
        kept = null
        shape = null
        runCatching { left?.close() }
        RuntimeLog.app(4, "Перезапуск: трафик программ удерживался ${SystemClock.elapsedRealtime() - since} мс, TUN ${if (left == null && !exchanged) "прежний" else "заменён"}")
    }

    private companion object {
        const val GONE_WITHIN_MILLIS = 1_000L
        const val LOOK_MILLIS = 10L
        const val SOCKETS_GONE_MILLIS = 150L
    }
}
