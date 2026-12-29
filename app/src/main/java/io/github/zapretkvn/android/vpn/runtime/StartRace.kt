package io.github.zapretkvn.android.vpn.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The selected line of a start against the lines that could replace it.
 *
 * Until 0.7.40 a line with others behind it was dropped after 5 s of silence. Field, a week to 2026-12-29 (95 127 starts): 29 % of all failed
 * Android starts ended at 4.8-7 s, while one in ten GOOD starts takes longer than 5 s, and the line taken instead failed more often than the
 * same one tried again. Silence alone says nothing about whose fault it is; another line that answers does. So after the head start the spare
 * lines are asked beside it (the core's test through one server, no traffic moves), and the selected line is left only when one of them has
 * answered and it still has not. When nobody answers, it is the network, and the selected line keeps its whole time.
 */
internal object StartRace {
    /** The owner's 5 s of 2026-11-29: a dead line is still left within seconds, now with a proof. */
    const val HEAD_START_MILLIS = 5_000L

    sealed interface Outcome<out T> {
        data class Finished<T>(val result: Result<T>) : Outcome<T>

        /** The line [by] answered while the selected one was silent. */
        data class Overtaken(val by: String) : Outcome<Nothing>
    }

    /**
     * @param answering the selected line has brought something back, so it is slow and not silent.
     * @param spare the first spare line that answers; null = none did.
     */
    suspend fun <T> run(
        headStartMillis: Long = HEAD_START_MILLIS,
        answering: () -> Boolean,
        spare: suspend () -> String?,
        selected: suspend () -> T,
    ): Outcome<T> = coroutineScope {
        val own = async {
            try {
                Result.success(selected())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Result.failure(error)
            }
        }
        if (withTimeoutOrNull(headStartMillis) { own.join() } != null) return@coroutineScope Outcome.Finished(own.await())
        val other = async { spare() }
        val by = select<String?> {
            own.onJoin { null }
            other.onAwait { it }
        }
        if (by == null || answering()) {
            // The selected line has ended, is slow but alive, or nobody else answered either.
            val result = own.await()
            other.cancel()
            return@coroutineScope Outcome.Finished(result)
        }
        own.cancel(OvertakenBySpare())
        own.join()
        Outcome.Overtaken(by)
    }

    /** All of [lines] are asked at once; the first that answers wins and the others are dropped. */
    suspend fun firstAlive(lines: List<String>, ask: suspend (String) -> Boolean): String? = coroutineScope {
        if (lines.isEmpty()) return@coroutineScope null
        val answered = Channel<String>(Channel.CONFLATED)
        val asking = lines.map { line -> async { if (ask(line)) answered.trySend(line) } }
        val end = launch {
            asking.awaitAll()
            answered.close()
        }
        val winner = answered.receiveCatching().getOrNull()
        asking.forEach { it.cancel() }
        end.cancel()
        winner
    }
}

/** The check of the selected line was ended because another line had answered: a failure of the line, not a cancelled attempt. */
internal class OvertakenBySpare : CancellationException("Другая линия ответила раньше.")
