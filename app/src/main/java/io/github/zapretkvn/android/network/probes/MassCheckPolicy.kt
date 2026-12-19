package io.github.zapretkvn.android.network.probes

import io.github.zapretkvn.android.vpn.LatencyProbeState
import io.github.zapretkvn.android.vpn.RuntimeOutboundItem

/**
 * Правила массовой проверки серверов (владелец 2026-12-02, по отчёту «после массовой проверки пинг есть, через
 * несколько минут пропадает»). Чистые функции: координатор только исполняет решение.
 *
 * Проверка идёт по 4 сервера сразу в случайном порядке, без двух проверок одного хоста одновременно ([ParallelProbePlan],
 * с 0.6.120; до того по одному с паузой 10–20 с, патч ядра 0002). Здесь два дополнения, чтобы на провод
 * уходило как можно меньше запросов (запросы с одного адреса к одним и тем же серверам заметны оборудованию провайдера
 * и самому серверу; ограничение скорости запросов у части серверов включается от повторов):
 *
 * 1. Повторное нажатие не меряет заново то, что проверено меньше [SKIP_WITHIN_MILLIS] назад (ответившие и молчащие
 *    одинаково): оно продолжает с непроверенных. Поэтому остановленная проверка не тупик и не начинается с тех же
 *    самых мёртвых серверов.
 * 2. Проверка останавливается, когда [SILENT_STREAK_STOPS] серверов подряд не ответили: остальные не трогаем, а в
 *    интерфейсе говорим, что случилось ([SilentStreakWatch]).
 *
 * Те же числа на Windows (app/core/PingFreshness.cs): серия 8 молчащих совпадает, окно пропуска там короче (60 с).
 */
internal object MassCheckPolicy {
    /** Столько живёт результат проверки, который повторное нажатие не перемеряет (правило «не чаще раза в 10 минут»). */
    const val SKIP_WITHIN_MILLIS = 10 * 60 * 1_000L

    /** Столько серверов подряд без ответа останавливают проверку. */
    const val SILENT_STREAK_STOPS = 8

    /** Что проверять: [tags] в порядке группы, [skipped] — сколько серверов пропущено как свежие. */
    data class Plan(val tags: List<String>, val skipped: Int)

    fun plan(
        items: List<RuntimeOutboundItem>,
        only: Set<String>?,
        networkIdentity: String,
        nowEpochMillis: Long,
    ): Plan {
        val inScope = items.filter { only == null || it.tag in only }.filterNot(::isNestedGroup)
        val toProbe = inScope.filterNot { isRecent(it.relay, networkIdentity, nowEpochMillis) }
        return Plan(toProbe.map(RuntimeOutboundItem::tag), inScope.size - toProbe.size)
    }

    /** Результат моложе окна и снят в этой же сети (замер без сети, из файла, считается снятым здесь). */
    internal fun isRecent(state: LatencyProbeState, networkIdentity: String, nowEpochMillis: Long): Boolean = when (state) {
        is LatencyProbeState.Success -> nowEpochMillis - state.sample.measuredAtEpochMillis < SKIP_WITHIN_MILLIS &&
            (state.sample.networkIdentity == null || state.sample.networkIdentity == networkIdentity)
        is LatencyProbeState.Failed -> state.failedAtEpochMillis
            ?.let { nowEpochMillis - it < SKIP_WITHIN_MILLIS } == true
        else -> false
    }

    private fun isNestedGroup(item: RuntimeOutboundItem): Boolean =
        item.type.equals("selector", ignoreCase = true) || item.type.equals("urltest", ignoreCase = true)
}

/**
 * Следит за серией ответов одной проверки. Ядро зовёт обработчик из своих потоков, поэтому состояние под замком.
 * [onResult] отвечает «остановить»: [limit] серверов подряд без ответа и ещё остались непроверенные.
 */
internal class SilentStreakWatch(private val limit: Int = MassCheckPolicy.SILENT_STREAK_STOPS) {
    private val lock = Any()
    private var answeredCount = 0
    private var silentRun = 0
    private var tripped = false

    /** Сколько серверов ответило в этой проверке. */
    val answered: Int get() = synchronized(lock) { answeredCount }

    /** Длина последней серии без ответа. */
    val silent: Int get() = synchronized(lock) { silentRun }

    val isTripped: Boolean get() = synchronized(lock) { tripped }

    fun onResult(answeredNow: Boolean, remaining: Int): Boolean = synchronized(lock) {
        if (tripped) return false
        if (answeredNow) {
            answeredCount++
            silentRun = 0
        } else {
            silentRun++
        }
        if (silentRun >= limit && remaining > 0) tripped = true
        tripped
    }
}
