package io.github.zapretkvn.android.network.probes

import io.github.zapretkvn.android.vpn.LatencyProbeState
import io.github.zapretkvn.android.vpn.RuntimeOutboundItem

/**
 * Правила массовой проверки серверов (владелец 2026-12-02, по отчёту «после массовой проверки пинг есть, через
 * несколько минут пропадает»). Чистые функции: координатор только исполняет решение.
 *
 * Проверка идёт по нескольку серверов сразу в случайном порядке, без двух проверок одного хоста одновременно ([ParallelProbePlan],
 * с 0.6.120; до того по одному с паузой 10–20 с, патч ядра 0002). Здесь дополнение, чтобы на провод
 * уходило как можно меньше запросов (запросы с одного адреса к одним и тем же серверам заметны оборудованию провайдера
 * и самому серверу; ограничение скорости запросов у части серверов включается от повторов):
 *
 * Повторное нажатие не меряет заново то, что проверено меньше [SKIP_WITHIN_MILLIS] назад (ответившие и молчащие
 * одинаково): оно продолжает с непроверенных.
 *
 * Молчание серверов проверку НЕ останавливает (владелец 2026-12-25: «если у пользователя белые списки, там почти все
 * сервера могут не работать, так что проверку прекращать нельзя»). По 0.7.20 включительно её обрывали 8 молчащих подряд, и человек
 * с белыми списками не доходил до тех немногих серверов, что у него работают. Останавливают её только сам человек,
 * смена сети и подключение. То же правило на Windows (app/core/PingFreshness.cs).
 */
internal object MassCheckPolicy {
    /** Столько живёт результат проверки, который повторное нажатие не перемеряет (правило «не чаще раза в 10 минут»). */
    const val SKIP_WITHIN_MILLIS = 10 * 60 * 1_000L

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

    /** Итог проверки: сколько ответило и сколько молчит, без внутренних слов. */
    fun doneMessage(answered: Int, silent: Int, unsupported: Int, skipped: Int): String = buildString {
        append("Проверка закончена: ответили $answered, не ответили $silent")
        if (unsupported > 0) append(", не проверяются $unsupported")
        if (skipped > 0) append(". Пропущено $skipped: проверены меньше 10 минут назад")
    }

    private fun isNestedGroup(item: RuntimeOutboundItem): Boolean =
        item.type.equals("selector", ignoreCase = true) || item.type.equals("urltest", ignoreCase = true)
}
