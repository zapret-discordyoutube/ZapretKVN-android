package io.github.zapretkvn.android.engines.failover

import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The word of the service that a server has no room (`state` = "full"): when this case began and the servers with room, in the order meant for this person. */
data class FullLine(val at: Long, val to: List<String>)

/**
 * «Сервер сейчас переполнен, скорость может быть низкой. Перейти на Hosilang (Финляндия)?» (owner 2026-12-31 23:51: «Да, один раз»; the words and «не чаще
 * раза в день» are the owner's card). Once for a case and once a day at most, whatever the server; it counts as asked from the moment it is shown, so a
 * restart of the app does not ask again. The app counts nothing itself and leaves nothing by itself. The same rules as Windows `FullHint`.
 */
class FullHint(private val file: File) {
    data class Offer(val line: String, val at: Long, val to: String)

    private val mutableOffer = MutableStateFlow<Offer?>(null)
    val offer: StateFlow<Offer?> = mutableOffer

    private var askedCase = ""
    private var askedAtMillis = 0L

    init {
        try {
            if (file.exists()) file.readLines().let { askedCase = it[0]; askedAtMillis = it[1].toLong() }
        } catch (_: IOException) {
            // asked once more
        } catch (_: RuntimeException) {
            // a file of another form
        }
    }

    @Synchronized
    fun mayAsk(line: String, at: Long, nowMillis: Long): Boolean =
        mutableOffer.value == null && case(line, at) != askedCase && (askedAtMillis == 0L || nowMillis - askedAtMillis >= DAY_MILLIS || nowMillis < askedAtMillis)

    @Synchronized
    fun show(offer: Offer, nowMillis: Long) {
        askedCase = case(offer.line, offer.at)
        askedAtMillis = nowMillis
        try {
            file.parentFile?.mkdirs()
            file.writeText("$askedCase\n$askedAtMillis\n")
        } catch (_: IOException) {
            // asked once more after a restart of the app
        }
        mutableOffer.value = offer
    }

    /** The line in use now and its case, 0 = the service does not call it full: a hint about anything else is over. */
    fun settle(line: String?, at: Long) {
        mutableOffer.value?.let { if (it.line != line || it.at != at) mutableOffer.value = null }
    }

    fun answered() {
        mutableOffer.value = null
    }

    companion object {
        const val DAY_MILLIS = 24L * 60 * 60 * 1000

        private fun case(line: String, at: Long) = "$at $line"

        fun text(server: String, country: String?): String =
            "Сервер сейчас переполнен, скорость может быть низкой. Перейти на $server${if (country.isNullOrEmpty()) "" else " ($country)"}?"
    }
}
