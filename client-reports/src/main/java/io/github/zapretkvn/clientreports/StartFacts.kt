package io.github.zapretkvn.clientreports

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** The way from the press to the first data (client-reports schema 11, agreed with the intake 2027-01-01). Every key is optional. */
data class StartFacts(
    /** From the press, or from the decision of the app to start by itself, to the beginning of this attempt. */
    val pressMs: Long? = null,
    /** The way the names really went, not the setting: `node` (through the line), `android`, `json`. */
    val dnsWay: String = "",
    /** 0 = the first attempt of a start, 1.. = the app began again by itself. */
    val repeat: Int? = null,
    /** How many times the silent connections of this attempt were opened anew, when first, and whether data came after it. */
    val fresh: Int? = null,
    val freshMs: Long? = null,
    val freshWon: Boolean? = null,
) {
    val isEmpty: Boolean get() = this == NONE
    val isValid: Boolean
        get() = listOf(pressMs, freshMs).all { it == null || it in 0..ClientReportContract.MAX_ELAPSED_MS } && listOf(repeat, fresh).all { it == null || it in 0..9 } && (dnsWay.isEmpty() || dnsWay in WAYS)

    fun putInto(json: JsonObjectBuilder) {
        pressMs?.let { json.put("press_ms", it) }
        if (dnsWay.isNotEmpty()) json.put("dns_way", dnsWay)
        repeat?.let { json.put("repeat", it) }
        fresh?.let { json.put("fresh", it) }
        freshMs?.let { json.put("fresh_ms", it) }
        freshWon?.let { json.put("fresh_won", it) }
    }

    companion object {
        const val NODE = "node"
        const val ANDROID = "android"
        const val JSON = "json"
        private val WAYS = setOf(NODE, ANDROID, JSON)
        val NONE = StartFacts()

        fun parse(json: JsonObject?): StartFacts {
            fun number(key: String) = (json?.get(key) as? JsonPrimitive)?.longOrNull
            return StartFacts(
                number("press_ms"), (json?.get("dns_way") as? JsonPrimitive)?.contentOrNull.orEmpty(), number("repeat")?.toInt(), number("fresh")?.toInt(), number("fresh_ms"),
                (json?.get("fresh_won") as? JsonPrimitive)?.booleanOrNull,
            )
        }
    }
}
