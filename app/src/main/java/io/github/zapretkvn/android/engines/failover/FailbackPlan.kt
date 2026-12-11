package io.github.zapretkvn.android.engines.failover

import java.io.File
import java.io.IOException
import kotlin.random.Random
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * The way back to the person's own server after the app left it because it failed (owner 2026-12-11: «yes, switch back once
 * it works again»). Before this a failover simply became the profile's selection: after the 01:10–03:46 NaiveProxy outage of
 * 2026-12-08, 6 of 15 reporting installs were still on the replacement afterwards (vpnbot), because nothing remembered the pick.
 *
 * Pure, owned by the runtime actor; the same rules as Windows `FailbackPlan` (`next/src/Kvn.Services/LineFailover.cs`). Only a
 * FAILURE leave arms the return (a speed switch or a new manual pick does not). The pick is checked rarely and at uneven times
 * (owner 2026-11-19: «check as rarely as possible, randomly»): 3, 5, 10, 20, then every 30 minutes, ±25 %, given up after 24 h.
 * A return that fails again within [RELAPSE_MILLIS] goes on with the schedule instead of starting over. Times are epoch millis
 * (the state outlives the process).
 */
internal class FailbackPlan(private val random: () -> Double = { Random.nextDouble() }) {
    var pickId: String = ""
        private set

    /** Since when the pick is waited for (the first leave of this episode); null = nothing to return to. */
    var since: Long? = null
        private set

    /** The server the app moved to by itself meanwhile: a start on it is not a new choice. */
    var awayOn: String = ""
        private set
    var checks: Int = 0
        private set
    var nextAt: Long = 0L
        private set
    private var returnedAt: Long? = null
    private var sinceBeforeReturn: Long? = null

    val pending: Boolean get() = since != null

    /** The person connected [id] themselves (a pick, or the start of a session). True when it is a NEW choice. */
    fun personConnected(id: String): Boolean {
        if (id.isEmpty()) return false
        if (pending && id == awayOn) return false
        val changed = id != pickId
        pickId = id
        since = null
        awayOn = ""
        checks = 0
        returnedAt = null
        return changed
    }

    /** The app left [fromId] because it failed and moved to [toId]. True when this armed (or re-armed) the way back. */
    fun leftFailed(fromId: String, toId: String, now: Long): Boolean {
        if (pickId.isEmpty()) return false
        if (toId == pickId) {
            returned(now)
            return false
        }
        if (pending) {
            awayOn = toId
            return false
        }
        if (fromId != pickId) return false
        val relapse = returnedAt?.let { now - it < RELAPSE_MILLIS } == true
        if (relapse) {
            since = sinceBeforeReturn ?: now
            checks++
        } else {
            since = now
            checks = 0
        }
        awayOn = toId
        returnedAt = null
        nextAt = now + waitAfter(checks)
        return true
    }

    /** The app moved to [toId] by itself for another reason (a slow server). */
    fun movedBy(toId: String, now: Long) {
        if (!pending) return
        if (toId == pickId) returned(now) else awayOn = toId
    }

    fun returned(now: Long) {
        if (!pending) return
        sinceBeforeReturn = since
        returnedAt = now
        since = null
        awayOn = ""
    }

    fun expired(now: Long): Boolean = since?.let { now - it >= GIVE_UP_MILLIS } == true
    fun due(now: Long): Boolean = pending && now >= nextAt && !expired(now)

    /** Checked and no answer: the next check is further away. Returns the wait. */
    fun noAnswer(now: Long): Long {
        checks++
        val wait = waitAfter(checks)
        nextAt = now + wait
        return wait
    }

    fun postpone(at: Long) {
        if (at > nextAt) nextAt = at
    }

    fun stop() {
        since = null
        awayOn = ""
        checks = 0
        returnedAt = null
        sinceBeforeReturn = null
    }

    fun waitAfter(checksDone: Int): Long {
        val base = SCHEDULE_MILLIS[minOf(checksDone, SCHEDULE_MILLIS.size - 1)]
        return (base * (1 + JITTER * (2 * random() - 1))).toLong()
    }

    fun state(): FailbackState = FailbackState(pickId, since, awayOn)

    /** The state kept on disk; a wait older than a day is over. */
    fun restore(state: FailbackState?, now: Long) {
        pickId = state?.pickId.orEmpty()
        awayOn = state?.awayOn.orEmpty()
        checks = 0
        returnedAt = null
        sinceBeforeReturn = null
        since = state?.since?.takeIf { pickId.isNotEmpty() && now - it in 0 until GIVE_UP_MILLIS }
        if (since == null) awayOn = ""
        nextAt = now + waitAfter(0)
    }

    companion object {
        val SCHEDULE_MILLIS = longArrayOf(3, 5, 10, 20, 30).map { it * 60_000L }
        const val JITTER = 0.25
        const val GIVE_UP_MILLIS = 24 * 60 * 60_000L
        const val RELAPSE_MILLIS = 10 * 60_000L
    }
}

/** What is kept per profile: the pick, since when the app waits to return to it, and where it went meanwhile. */
internal data class FailbackState(val pickId: String, val since: Long?, val awayOn: String) {
    companion object {
        fun encode(states: Map<String, FailbackState>): String = buildJsonObject {
            states.toSortedMap().forEach { (profile, state) ->
                put(profile, buildJsonObject {
                    put("pick", JsonPrimitive(state.pickId))
                    state.since?.let { put("since", JsonPrimitive(it)) }
                    if (state.awayOn.isNotEmpty()) put("away", JsonPrimitive(state.awayOn))
                })
            }
        }.toString()

        /** Anything unreadable is "nothing kept". */
        fun decode(text: String?): Map<String, FailbackState> {
            if (text.isNullOrBlank()) return emptyMap()
            val root: JsonObject = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return emptyMap()
            return root.mapNotNull { (profile, value) ->
                val item = runCatching { value.jsonObject }.getOrNull() ?: return@mapNotNull null
                val pick = item["pick"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                profile to FailbackState(pick, item["since"]?.jsonPrimitive?.longOrNull, item["away"]?.jsonPrimitive?.contentOrNull.orEmpty())
            }.toMap()
        }
    }
}

/** The per-profile states in memory with a file behind them (read once, written in the background by one writer). */
internal class FailbackStore(
    private val file: File,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val lock = Any()
    private var states: Map<String, FailbackState> = emptyMap()
    private var loaded = false
    private val writer = Mutex()

    init {
        scope.launch(ioDispatcher) { synchronized(lock) { load() } }
    }

    /** Must hold [lock]. A session that starts before the background read finished reads the (tiny) file itself. */
    private fun load() {
        if (loaded) return
        states = FailbackState.decode(runCatching { if (file.isFile) file.readText() else null }.getOrNull()) + states
        loaded = true
    }

    /** The kept state of [profileId]. */
    fun get(profileId: String): FailbackState? = synchronized(lock) {
        load()
        states[profileId]
    }

    fun put(profileId: String, state: FailbackState) {
        val changed = synchronized(lock) {
            if (states[profileId] == state) false else {
                states = states + (profileId to state)
                true
            }
        }
        if (!changed) return
        scope.launch(ioDispatcher) {
            writer.withLock {
                val snapshot = synchronized(lock) { states }
                runCatching { writeAtomically(FailbackState.encode(snapshot)) }
            }
        }
    }

    private fun writeAtomically(text: String) {
        file.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs()) throw IOException("No directory ${parent.path}.")
        }
        val temporary = File(file.parentFile, "${file.name}.tmp")
        temporary.writeText(text)
        if (!temporary.renameTo(file)) {
            temporary.delete()
            throw IOException("Could not save the failback state.")
        }
    }
}
