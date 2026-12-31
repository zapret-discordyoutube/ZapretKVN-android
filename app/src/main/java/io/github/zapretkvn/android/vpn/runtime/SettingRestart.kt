package io.github.zapretkvn.android.vpn.runtime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A changed setting needs a new start of the connection, and a start cuts what goes through it. Owner 2026-12-31: «Да, нужно показывать, если есть
 * какие-то звонки или ещё что-то, что это их нарушит». Nothing goes through = applied at once and in silence; otherwise the person chooses between now
 * and a quiet minute. Several settings are one question and one start. What the app wants for itself never asks, it waits ([whenQuiet]). Fed by the
 * samples of the traffic, no timer of its own. The same rules as Windows `QuietMoment` and `MainVM.Settings`.
 */
internal class SettingRestart(private val restart: (reason: String) -> Unit) {
    data class Question(val reason: String, val call: Boolean)

    private val mutableQuestion = MutableStateFlow<Question?>(null)
    val question: StateFlow<Question?> = mutableQuestion.asStateFlow()

    /** A setting of the person waits for a quiet minute: the main page says so and has a button. */
    private val mutableWaiting = MutableStateFlow(false)
    val waiting: StateFlow<Boolean> = mutableWaiting.asStateFlow()

    private val samples = ArrayDeque<Pair<Long, Long>>()
    private var generation = -1L
    private var talkAt = Long.MIN_VALUE
    private var later: String? = null

    /** The person changed a setting. */
    fun setting(reason: String, now: Long) {
        val go = synchronized(this) {
            when {
                mutableQuestion.value != null || mutableWaiting.value -> false   // covered by the open question or by the wait
                !busy(now) -> true
                else -> {
                    mutableQuestion.value = Question(reason, call = talkAt != Long.MIN_VALUE && now - talkAt <= TALK_FRESH_MILLIS)
                    false
                }
            }
        }
        if (go) restart(reason)
    }

    /** The app wants the start for a reason of its own: no question, it comes with a quiet minute. */
    fun whenQuiet(reason: String, now: Long) {
        val go = synchronized(this) { if (quiet(now)) true else { if (later == null) later = reason; false } }
        if (go) restart(reason)
    }

    fun applyNow() {
        val reason = synchronized(this) {
            val asked = mutableQuestion.value?.reason ?: later
            clear()
            asked
        }
        reason?.let(restart)
    }

    fun applyLater() = synchronized(this) {
        later = mutableQuestion.value?.reason ?: return@synchronized
        mutableQuestion.value = null
        mutableWaiting.value = true
    }

    /** One reading of the counters of the running session, bytes through the VPN both ways. */
    fun onTraffic(session: Long, now: Long, total: Long) {
        val reason = synchronized(this) {
            if (session != generation || samples.lastOrNull()?.let { now < it.first || total < it.second } == true) {
                begin(session)   // a new session has every setting already
            }
            samples.addLast(now to total)
            while (samples.size > 2 && now - samples[1].first >= WINDOW_MILLIS) samples.removeFirst()
            if (later != null && quiet(now)) later.also { clear() } else null
        }
        reason?.let(restart)
    }

    /** A call or a game goes on through the VPN. */
    fun onTalk(now: Long) = synchronized(this) { talkAt = now }

    /** The connection is over. */
    fun ended() = synchronized(this) { begin(-1L) }

    private fun begin(session: Long) {
        generation = session
        samples.clear()
        talkAt = Long.MIN_VALUE
        clear()
    }

    private fun clear() {
        later = null
        mutableQuestion.value = null
        mutableWaiting.value = false
    }

    /** With the screen off nobody reads the counters: over a gap the sum is known all the same, only longer than a minute. */
    private fun moved(): Long = if (samples.size < 2) 0 else samples.last().second - samples.first().second

    private fun busy(now: Long): Boolean = samples.isNotEmpty() && now - samples.last().first <= FRESH_MILLIS && moved() > MAX_BYTES

    private fun quiet(now: Long): Boolean =
        samples.size >= 2 && now - samples.last().first <= FRESH_MILLIS && now - samples.first().first >= WINDOW_MILLIS && moved() <= MAX_BYTES

    companion object {
        const val WINDOW_MILLIS = 60_000L
        const val FRESH_MILLIS = 10_000L
        const val TALK_FRESH_MILLIS = 15_000L

        /** A call is 6 KB/s, 360 KB in a minute; notifications and the app's own checks stay under it. */
        const val MAX_BYTES = 160L * 1024

        const val TITLE = "Применить настройку?"
        const val NOW = "Применить сейчас"
        const val LATER = "Когда станет тихо"
        const val WAITING = "Новая настройка включится, когда через VPN минуту ничего не будет передаваться."

        fun text(question: Question): String = (if (question.call) "Похоже, у вас идёт звонок. " else "") +
            "Сейчас через VPN идут данные. Если применить настройку сразу, звонок, игра или загрузка прервётся."
    }
}
