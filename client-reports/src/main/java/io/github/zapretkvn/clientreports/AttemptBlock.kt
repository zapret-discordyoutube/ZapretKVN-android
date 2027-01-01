package io.github.zapretkvn.clientreports

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * What stood around an attempt (client-reports schema 7, live at the intake since 2026-12-30 01:19 MSK): who began it, how long the line was given,
 * what came back and when, how old the network was. The intake could not tell the app's own haste from a silent server, nor a check nobody saw from a
 * connect of the person. Every key is optional; an unknown key or word refuses the whole batch. Same as Windows `AttemptBlock`.
 */
data class AttemptBlock(
    /** `user`: the button; `switch`: a server chosen in a running connection; `restart`: the app began again; `fallback`: a spare line of a start; `failover`: a change by the app; `session`: no attempt, a line died. */
    val trigger: String = "",
    val limitMs: Long? = null,
    /** The first byte (or packet) from the entry, from the beginning of the check; since 0.7.50, for every protocol. Absent: nothing came. */
    val entryAnswerMs: Long? = null,
    /** The first byte through the exit. */
    val firstDataMs: Long? = null,
    val networkAgeMs: Long? = null,
    val screenOn: Boolean? = null,
    /** Whether the `tunnel_*` probes went through the line the report is about. */
    val tunnelLine: String = "",
    /** The TUN of a session before was open when the attempt began: the VPN was working and starts again, whoever asked for it ([ReportChecks.tunOpenLive]). */
    val tunOpen: Boolean? = null,
    /** How far the first connection to the entry came ([ReportChecks.entryStepsLive]). */
    val steps: EntrySteps = EntrySteps.NONE,
    /** The way from the press to the first data ([ReportChecks.startFactsLive]). */
    val start: StartFacts = StartFacts.NONE,
) {
    val isEmpty: Boolean get() = this == EMPTY

    val isValid: Boolean
        get() = (trigger.isEmpty() || trigger in TRIGGERS) && listOf(limitMs, entryAnswerMs, firstDataMs).all { it == null || it in 0..ClientReportContract.MAX_ELAPSED_MS } &&
            (networkAgeMs == null || networkAgeMs in 0..MAX_NETWORK_AGE_MS) && (tunnelLine.isEmpty() || tunnelLine in TUNNEL_LINES) && (tunOpen == null || ReportChecks.tunOpenLive) &&
            (steps.isEmpty || ReportChecks.entryStepsLive && steps.isValid) && (start.isEmpty || ReportChecks.startFactsLive && start.isValid)

    fun json(): JsonObject = buildJsonObject {
        if (trigger.isNotEmpty()) put("trigger", trigger)
        limitMs?.let { put("limit_ms", it) }
        entryAnswerMs?.let { put("entry_answer_ms", it) }
        firstDataMs?.let { put("first_data_ms", it) }
        networkAgeMs?.let { put("network_age_ms", it) }
        screenOn?.let { put("screen", if (it) "on" else "off") }
        if (tunnelLine.isNotEmpty()) put("tunnel_line", tunnelLine)
        tunOpen?.let { put("tun_open", it) }
        steps.putInto(this)
        start.putInto(this)
    }

    companion object {
        const val USER = "user"
        const val SWITCH = "switch"
        const val RESTART = "restart"
        const val FALLBACK = "fallback"
        const val FAILOVER = "failover"
        const val SESSION = "session"
        const val SAME = "same"
        const val MAX_NETWORK_AGE_MS = 24L * 60 * 60 * 1000
        val TRIGGERS = setOf(USER, SWITCH, RESTART, FALLBACK, FAILOVER, SESSION)
        val TUNNEL_LINES = setOf(SAME, "other")
        val EMPTY = AttemptBlock()

        fun parse(json: JsonObject?): AttemptBlock {
            fun word(key: String) = (json?.get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
            fun number(key: String) = (json?.get(key) as? JsonPrimitive)?.longOrNull
            return AttemptBlock(
                word("trigger"), number("limit_ms"), number("entry_answer_ms"), number("first_data_ms"), number("network_age_ms"),
                when (word("screen")) { "on" -> true; "off" -> false; else -> null }, word("tunnel_line"),
                if (ReportChecks.tunOpenLive) (json?.get("tun_open") as? JsonPrimitive)?.booleanOrNull else null,
                if (ReportChecks.entryStepsLive) EntrySteps.parse(json) else EntrySteps.NONE,
                if (ReportChecks.startFactsLive) StartFacts.parse(json) else StartFacts.NONE,
            )
        }
    }
}
