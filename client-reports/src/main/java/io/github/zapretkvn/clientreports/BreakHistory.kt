package io.github.zapretkvn.clientreports

import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * How a break of the line ended, as the person reads it. [OwnNetwork] only with a proof: the system said there is no network, or nothing past the VPN
 * answered either (owner's rule: nobody is blamed without one).
 */
enum class BreakEnd(/** The word of the contract `complaint` schema 2. */ val code: String) {
    Unknown("unknown"), CameBack("back"), OtherServer("other_server"), OwnNetwork("own_network"), Reconnected("reconnected"), SwitchedOff("off"),
}

/** One break: when it began, how long it was, on which server, how it ended and where the app went. */
data class LineBreak(val atMillis: Long, val seconds: Double, val server: String, val end: BreakEnd, val to: String = "") {
    val endMillis: Long get() = atMillis + (seconds * 1000).toLong()
}

/**
 * The person's own history of breaks (owner 2026-12-31, the pictures approved at 21:28): thirty days, on this device only. Breaks of five seconds and more
 * are kept one by one, those of two to five seconds as a number of the day. A break the core has not told and the app noticed (a server left, no network)
 * is put in by the app, and the two are one when they overlap. The same rules as Windows `BreakHistory`.
 */
class BreakHistory(private val file: File, private val zone: () -> ZoneId = ZoneId::systemDefault) {
    /** [byLine]: whose the short pauses were; the days before 0.8.3 do not say it. */
    data class Day(val short: Int, val watchedSeconds: Double, val byLine: Map<String, Int> = emptyMap())

    private val breaks = ArrayList<LineBreak>()
    private val days = LinkedHashMap<String, Day>()

    init {
        runCatching {
            if (!file.exists()) return@runCatching
            val root = Json.parseToJsonElement(file.readText()) as JsonObject
            (root["breaks"] as JsonArray).forEach { item ->
                val o = item as JsonObject
                fun text(key: String) = (o[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
                breaks += LineBreak((o["at"] as JsonPrimitive).longOrNull ?: return@forEach, (o["s"] as JsonPrimitive).doubleOrNull ?: return@forEach, text("server"), BreakEnd.entries.firstOrNull { it.name == text("end") } ?: BreakEnd.Unknown, text("to"))
            }
            (root["days"] as JsonObject).forEach { (day, value) ->
                val o = value as JsonObject
                days[day] = Day((o["short"] as? JsonPrimitive)?.intOrNull ?: 0, (o["watched"] as? JsonPrimitive)?.doubleOrNull ?: 0.0, (o["by"] as? JsonObject)?.mapValues { (it.value as? JsonPrimitive)?.intOrNull ?: 0 }.orEmpty())
            }
        }
    }

    /** Puts a break in; one that overlaps a known break of the same server makes it longer and keeps the better known end. */
    @Synchronized
    fun add(one: LineBreak) {
        if (one.seconds < LISTED_FROM) return
        val at = breaks.indexOfLast { it.server == one.server && one.atMillis <= it.endMillis + JOIN_MILLIS && it.atMillis <= one.endMillis + JOIN_MILLIS }
        if (at >= 0) {
            val was = breaks[at]
            val from = minOf(was.atMillis, one.atMillis)
            val known = if (weight(one.end) >= weight(was.end)) one else was
            breaks[at] = was.copy(atMillis = from, seconds = (maxOf(was.endMillis, one.endMillis) - from) / 1000.0, end = known.end, to = known.to)
        } else {
            breaks.add(breaks.indexOfLast { it.atMillis <= one.atMillis } + 1, one)
        }
        trim(one.atMillis)
        save()
    }

    /** The short pauses and the seconds something was sent in, by the day of the person. */
    @Synchronized
    fun addDay(nowMillis: Long, shortPauses: Int, watchedSeconds: Double, server: String) {
        if (shortPauses <= 0 && watchedSeconds <= 0) return
        val day = day(nowMillis).toString()
        val was = days[day] ?: Day(0, 0.0)
        val byLine = if (shortPauses > 0) was.byLine + (server to (was.byLine[server] ?: 0) + shortPauses) else was.byLine
        days[day] = Day(was.short + shortPauses, was.watchedSeconds + watchedSeconds, byLine)
        trim(nowMillis)
        save()
    }

    /** Newest first. */
    @Synchronized
    fun since(fromMillis: Long, server: String? = null): List<LineBreak> = breaks.filter { it.atMillis >= fromMillis && (server == null || it.server == server) }.reversed()

    @Synchronized
    fun shortSince(fromMillis: Long): Int = day(fromMillis).toString().let { from -> days.filterKeys { it >= from }.values.sumOf(Day::short) }

    /** The short pauses of one line; null = some day does not say whose they were. */
    @Synchronized
    fun shortOf(fromMillis: Long, server: String): Int? {
        val from = day(fromMillis).toString()
        val told = days.filterKeys { it >= from }.values
        return if (told.any { it.short != it.byLine.values.sum() }) null else told.sumOf { it.byLine[server] ?: 0 }
    }

    private fun day(millis: Long): LocalDate = Instant.ofEpochMilli(millis).atZone(zone()).toLocalDate()

    private fun trim(nowMillis: Long) {
        val first = day(nowMillis).minusDays(DAYS - 1L)
        val from = first.atStartOfDay(zone()).toInstant().toEpochMilli()
        breaks.removeAll { it.atMillis < from }
        while (breaks.size > MOST) breaks.removeAt(0)
        days.keys.removeAll { it < first.toString() }
    }

    private fun save() {
        val json = buildJsonObject {
            put("v", 1)
            put("breaks", buildJsonArray { breaks.forEach { b -> add(buildJsonObject { put("at", b.atMillis); put("s", b.seconds); put("server", b.server); put("end", b.end.name); if (b.to.isNotEmpty()) put("to", b.to) }) } })
            put("days", buildJsonObject { days.forEach { (day, d) -> put(day, buildJsonObject { put("short", d.short); put("watched", d.watchedSeconds); if (d.byLine.isNotEmpty()) put("by", buildJsonObject { d.byLine.forEach { (line, n) -> put(line, n) } }) }) } })
        }
        try {
            file.parentFile?.mkdirs()
            val temp = File(file.path + ".tmp")
            temp.writeText(json.toString())
            if (!temp.renameTo(file)) {
                file.delete()
                temp.renameTo(file)
            }
        } catch (_: IOException) {
            // the next break writes the file again
        }
    }

    companion object {
        const val DAYS = 30
        const val MOST = 2000
        const val LISTED_FROM = 5.0
        const val JOIN_MILLIS = 3_000L

        /** What says more about the end: leaving for another server or a missing network over «it came back», everything over «unknown». */
        private fun weight(end: BreakEnd): Int = when (end) {
            BreakEnd.Unknown -> 0
            BreakEnd.CameBack -> 1
            else -> 2
        }
    }
}
