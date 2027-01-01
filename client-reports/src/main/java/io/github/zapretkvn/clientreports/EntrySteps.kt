package io.github.zapretkvn.clientreports

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The steps of an attempt between «TCP is open» and «the line carries» (client-reports schema 9, agreed with the intake 2027-01-01): on one entry the
 * first attempt of a phone after a pause failed 13 to 16 points more often, TCP opened, and no report said what followed. The clock is the one of
 * `entry_answer_ms`; everything is about ONE connection, the first that opened. No address and no name is in here. Same as Windows `EntrySteps`.
 */
data class EntrySteps(
    /** TCP sockets started for the entry, the spare ones of a silent connect included. */
    val dials: Int? = null,
    /** The attempt went over a connection that was open before: then there are no other steps. */
    val reused: Boolean? = null,
    val tcpOpenMs: Long? = null,
    /** What the client sent before the first answer. */
    val helloBytes: Long? = null,
    val tlsFirstMs: Long? = null,
    /** Seen from outside: the moment the client spoke again after the first answer. */
    val tlsDoneMs: Long? = null,
    val helloKind: String = "",
) {
    val isEmpty: Boolean get() = this == NONE

    val isValid: Boolean
        get() = listOf(tcpOpenMs, tlsFirstMs, tlsDoneMs).all { it == null || it in 0..ClientReportContract.MAX_ELAPSED_MS } && (dials == null || dials in 1..MAX_DIALS) &&
            (helloBytes == null || helloBytes in 1..MAX_HELLO) && (helloKind.isEmpty() || helloKind in KINDS) && (reused != true || this == REUSED)

    /** One line for the runtime log of the phone. */
    fun say(): String = if (reused == true) "по прежнему соединению" else
        "TCP ${tcpOpenMs?.let { "за $it мс" } ?: "не открылся"}, сокетов ${dials ?: "?"}, приветствие ${helloBytes?.let { "$it байт" } ?: "не ушло"}, ответ ${tlsFirstMs?.let { "за $it мс" } ?: "не пришёл"}, TLS ${tlsDoneMs?.let { "за $it мс" } ?: "не закончен"}"

    fun putInto(json: JsonObjectBuilder) {
        dials?.let { json.put("dials", it) }
        reused?.let { json.put("reused", it) }
        tcpOpenMs?.let { json.put("tcp_open_ms", it) }
        helloBytes?.let { json.put("hello_bytes", it) }
        tlsFirstMs?.let { json.put("tls_first_ms", it) }
        tlsDoneMs?.let { json.put("tls_done_ms", it) }
        if (helloKind.isNotEmpty()) json.put("hello_kind", helloKind)
    }

    companion object {
        const val MAX_DIALS = 20
        const val MAX_HELLO = 65_535L
        const val CHROME = "chrome"
        const val OTHER = "other"
        val KINDS = setOf(CHROME, "firefox", "safari", "edge", "random", OTHER)
        val NONE = EntrySteps()
        val REUSED = EntrySteps(reused = true)

        /** The word for the fingerprint a config names (`utls.fingerprint`); [named] empty = the config says none. */
        fun kindOf(named: String): String = when (val word = named.trim().lowercase()) {
            "" -> ""
            "randomized", "randomizedalpn", "randomizednoalpn" -> "random"
            in KINDS -> word
            else -> KINDS.firstOrNull { it != OTHER && it != "random" && word.startsWith("hello$it") } ?: OTHER
        }

        /** The answer of the core (`CommandServer.entrySteps`): sockets, 1 = an old connection, ms to TCP, bytes of the hello, ms to the first answer, ms to the end of the hello; -1 = did not come. */
        fun ofCore(text: String, kind: String): EntrySteps {
            val n = text.trim().split(' ').map { it.toLongOrNull() ?: return NONE }
            if (n.size != 6) return NONE
            if (n[1] == 1L) return REUSED
            fun ms(value: Long) = value.takeIf { it >= 0 }?.coerceAtMost(ClientReportContract.MAX_ELAPSED_MS)
            if (n[0] <= 0 && n[2] < 0) return NONE   // nobody dialled: nothing is known
            return EntrySteps(
                n[0].takeIf { it > 0 }?.coerceAtMost(MAX_DIALS.toLong())?.toInt(), false, ms(n[2]), n[3].takeIf { it > 0 }?.coerceAtMost(MAX_HELLO), ms(n[4]), ms(n[5]),
                if (n[3] > 0) kind else "",
            )
        }

        fun parse(json: JsonObject?): EntrySteps {
            fun number(key: String) = (json?.get(key) as? JsonPrimitive)?.longOrNull
            return EntrySteps(
                number("dials")?.toInt(), (json?.get("reused") as? JsonPrimitive)?.booleanOrNull, number("tcp_open_ms"), number("hello_bytes"), number("tls_first_ms"), number("tls_done_ms"),
                (json?.get("hello_kind") as? JsonPrimitive)?.contentOrNull.orEmpty(),
            )
        }
    }
}
