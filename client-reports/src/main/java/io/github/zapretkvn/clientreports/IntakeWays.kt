package io.github.zapretkvn.clientreports

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The two ways to the report intake; [sentVia] is what a record says about its own way. */
enum class IntakePath(val sentVia: String) { Direct(ClientReportContract.SENT_DIRECT), Tunnel(ClientReportContract.SENT_TUNNEL) }

/** One way to the intake: the road and the name. */
data class IntakeWay(val path: IntakePath, val host: String)

/** When a way joins the race, in milliseconds from its start. */
data class IntakeStart(val atMillis: Long, val way: IntakeWay)

/**
 * Which ways to the intake are tried and when (owner 2026-12-25: «надо чтобы всё через впн проверялось, если напрямую оно не работает»,
 * «нужно ускорять, быстрее»). The ways overlap: a straight request, another name a little later, and the VPN joins after [OTHER_PATH_MILLIS]
 * without an answer; the first answer wins. In 0.7.20 they went one after another, and where the packets of our addresses are dropped in
 * silence the marks came after 126 s (measured). What is raced is only a small question; a report or a complaint is then sent once, by the
 * way that answered (through the VPN on the very connection that won: a new one costs seconds on a weak line). Straight first, because the intake then sees the person's own network; the road that answered begins the next race for
 * half an hour on the same network, also after a restart ([file]). Same rules as Windows `IntakeWays`.
 */
class IntakeWays(private val file: File? = null) {
    private var last: IntakeWay? = null
    private var roadAt = 0L
    private var provenAt = 0L
    private var lastNetwork: String? = null
    private var loaded = file == null

    private fun load() {
        if (loaded) return
        loaded = true
        runCatching {
            val (path, host, at, network) = file!!.readLines()
            if (!IngestHosts.isHostName(host)) return
            last = IntakeWay(IntakePath.valueOf(path), host)
            roadAt = at.toLong()
            lastNetwork = network.ifEmpty { null }
        }
    }

    /** The way that answered less than a minute ago: a send needs no race. */
    @Synchronized
    fun proven(tunnelUp: Boolean, network: String?, nowMillis: Long): IntakeWay? =
        last?.takeIf { lastNetwork == network && nowMillis - provenAt in 0 until PROVEN_MILLIS && (tunnelUp || it.path == IntakePath.Direct) }

    @Synchronized
    fun starts(tunnelUp: Boolean, network: String?, nowMillis: Long, hosts: (IntakePath) -> List<String>): List<IntakeStart> {
        load()
        val known = last?.takeIf { lastNetwork == network && nowMillis - roadAt in 0 until REMEMBER_MILLIS }
        val roads = when {
            !tunnelUp -> listOf(IntakePath.Direct)
            known?.path == IntakePath.Tunnel -> listOf(IntakePath.Tunnel, IntakePath.Direct)
            else -> listOf(IntakePath.Direct, IntakePath.Tunnel)
        }
        return roads.flatMapIndexed { road, path ->
            val names = hosts(path)
            val first = known?.takeIf { it.path == path }?.host
            (listOfNotNull(first?.takeIf { it in names }) + names.filter { it != first }).take(IngestHosts.TRIES_PER_PATH)
                .mapIndexed { i, host -> IntakeStart(road * OTHER_PATH_MILLIS + i * NEXT_NAME_MILLIS, IntakeWay(path, host)) }
        }.sortedBy { it.atMillis }
    }

    @Synchronized
    fun answered(way: IntakeWay, network: String?, nowMillis: Long) {
        load()
        val before = Triple(last, roadAt, lastNetwork)
        // The half hour is counted from the moment this road was found, not from the last request: the straight one gets its turn again in time.
        if (way.path != last?.path || lastNetwork != network || nowMillis - roadAt !in 0 until REMEMBER_MILLIS) roadAt = nowMillis
        last = way
        lastNetwork = network
        provenAt = nowMillis
        if (before != Triple(last, roadAt, lastNetwork)) runCatching {
            file?.parentFile?.mkdirs()
            file?.writeText(listOf(way.path.name, way.host, roadAt.toString(), network.orEmpty()).joinToString("\n"))
        }
    }

    /** The straight road was found closed on this network less than half an hour ago. */
    @Synchronized
    fun straightClosed(network: String?, nowMillis: Long): Boolean {
        load()
        return last?.path == IntakePath.Tunnel && lastNetwork == network && nowMillis - roadAt in 0 until REMEMBER_MILLIS
    }

    /** A way that was proven did not take the send: the next one races again. */
    @Synchronized
    fun failed(way: IntakeWay) {
        if (way == last) last = null
    }

    companion object {
        const val PROVEN_MILLIS = 60_000L
        const val REMEMBER_MILLIS = 30 * 60_000L
        const val OTHER_PATH_MILLIS = 1_000L
        const val NEXT_NAME_MILLIS = 700L
        const val CONNECT_MILLIS = 4_000
        const val READ_MILLIS = 6_000

        /** How long a report may wait for the token of the network. */
        const val TOKEN_MILLIS = 3_000L

        /** The whole race; after it the public copy of the marks is read, and a send waits for the next event. */
        const val RACE_MILLIS = 9_000L
    }
}

/**
 * Overlapping attempts on threads of their own; blocks the caller until the first answer. An attempt that failed at once lets the next one
 * begin at once. The losers are closed.
 */
object WayRace {
    /** [attempt] gets its number and a place to hand over what must be closed; null = no answer. [onFailed]: an attempt that ended without one before the race was over. */
    fun <T : Any> first(startsMillis: List<Long>, deadlineMillis: Long, onFailed: (Int) -> Unit = {}, attempt: (Int, (AutoCloseable) -> Unit) -> T?): Pair<Int, T>? {
        val done = LinkedBlockingQueue<Pair<Int, T?>>()
        val open = ConcurrentHashMap.newKeySet<AutoCloseable>()
        val over = AtomicBoolean(false)
        val began = System.nanoTime()
        fun elapsed() = (System.nanoTime() - began) / 1_000_000
        fun close(it: AutoCloseable) { runCatching { it.close() } }
        var next = 0
        var running = 0
        try {
            while (elapsed() < deadlineMillis) {
                while (next < startsMillis.size && (running == 0 || startsMillis[next] <= elapsed())) {
                    val number = next++
                    running++
                    Thread({
                        val answer = runCatching { attempt(number) { thing -> open += thing; if (over.get()) close(thing) } }.getOrNull()
                        done += number to answer
                    }, "intake-way").apply { isDaemon = true }.start()
                }
                if (running == 0) return null
                val untilNext = if (next < startsMillis.size) startsMillis[next] - elapsed() else Long.MAX_VALUE
                val (number, answer) = done.poll(minOf(untilNext, deadlineMillis - elapsed()).coerceAtLeast(1), TimeUnit.MILLISECONDS) ?: continue
                running--
                if (answer != null) return number to answer
                onFailed(number)
            }
            return null
        } finally {
            over.set(true)
            // A close may wait for the network: never on the caller's time.
            val rest = open.toList()
            if (rest.isNotEmpty()) Thread({ rest.forEach(::close) }, "intake-close").apply { isDaemon = true }.start()
        }
    }
}
