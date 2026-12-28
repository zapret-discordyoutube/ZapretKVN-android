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
 * the rules of the old network away first (1.2 s). A session that wants another TUN gets a new one, and the kept one is closed after it stands.
 * Android removes the TUN with the process, however the process ends. Proof: `RestartHoldLiveInstrumentedTest`.
 */
internal class RestartHold {
    private var pending = false
    private var kept: ParcelFileDescriptor? = null
    private var shape: TunShape? = null
    private var since = 0L

    /** A session with an open TUN is about to be replaced: from now on a closing session leaves its TUN here ([keep]). */
    @Synchronized
    fun begin() {
        if (pending) return
        pending = true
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

    /** The new session stands, or there will be none: what is still kept is closed, and the next closing session closes its TUN as always. */
    @Synchronized
    fun end() {
        if (!pending) return
        pending = false
        val left = kept
        kept = null
        shape = null
        runCatching { left?.close() }
        RuntimeLog.app(4, "Перезапуск: трафик программ удерживался ${SystemClock.elapsedRealtime() - since} мс, TUN ${if (left == null) "прежний" else "заменён"}")
    }
}
