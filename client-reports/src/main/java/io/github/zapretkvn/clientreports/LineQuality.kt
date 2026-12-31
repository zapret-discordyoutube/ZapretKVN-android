package io.github.zapretkvn.clientreports

import java.time.Instant
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * How the line does with everybody, in the numbers of the service (`quality` of a line in GET /v1/lines, agreed with c_m0ioo1n8ee 2026-12-31). Only [level]
 * (good | fair | poor) and [atMillis] always come; a word this app does not know is no word. The app counts none of it itself. [peoplePct] of the people on
 * this line had a break of five seconds or more within [peopleHours]. The same rules as Windows `LineQuality`.
 */
data class LineQuality(
    val level: String,
    val atMillis: Long,
    val peoplePct: Int? = null,
    val peopleHours: Int? = null,
    val delayMillis: Int? = null,
    val lossPct: Double? = null,
    val speedMbit: Int? = null,
    val video: String = "",
) {
    /** Older than an hour is told as «Нет свежих данных», never as the old word. */
    fun fresh(nowMillis: Long): Boolean = nowMillis - atMillis <= FRESH_MILLIS

    companion object {
        const val FRESH_MILLIS = 60 * 60_000L
        private val LEVELS = setOf("good", "fair", "poor")

        fun of(element: JsonElement?): LineQuality? {
            val fields = element as? JsonObject ?: return null
            fun number(key: String, most: Double) = (fields[key] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.takeIf { it in 0.0..most }
            fun word(key: String) = (fields[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf(LEVELS::contains).orEmpty()
            val at = (fields["at"] as? JsonPrimitive)?.let { value ->
                if (value.isString) runCatching { Instant.parse(value.content).toEpochMilli() }.getOrNull() else value.longOrNull?.times(1000)
            }?.takeIf { it > 0 } ?: return null
            return LineQuality(
                level = word("level").ifEmpty { return null },
                atMillis = at,
                peoplePct = number("people_pct", 100.0)?.toInt(),
                peopleHours = number("people_h", 720.0)?.toInt(),
                delayMillis = number("delay_ms", 60_000.0)?.toInt(),
                lossPct = number("loss_pct", 100.0),
                speedMbit = number("speed_mbit", 100_000.0)?.toInt(),
                video = word("video"),
            )
        }
    }
}
