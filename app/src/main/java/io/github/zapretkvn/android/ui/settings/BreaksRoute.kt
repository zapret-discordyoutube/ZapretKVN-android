package io.github.zapretkvn.android.ui.settings

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.github.zapretkvn.android.ui.AppDependencies
import io.github.zapretkvn.clientreports.BreakEnd
import io.github.zapretkvn.clientreports.BreakHistory
import io.github.zapretkvn.clientreports.BreakWords
import io.github.zapretkvn.core.uimodel.ServerName
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** The history is read when the page opens: a break is told a minute after it at the earliest. */
@Composable
internal fun BreaksRoute(deps: AppDependencies, padding: PaddingValues) {
    BreaksScreen(remember(deps.breaks) { breaksUi(deps.breaks, LocalDate.now(), ZoneId.systemDefault()) }, padding)
}

internal fun breaksUi(history: BreakHistory, today: LocalDate, zone: ZoneId): BreaksUi {
    val first = today.minusDays(BreakHistory.DAYS - 1L)
    val from = first.atStartOfDay(zone).toInstant().toEpochMilli()
    val all = history.since(from)
    val byDay = all.groupingBy { Instant.ofEpochMilli(it.atMillis).atZone(zone).toLocalDate() }.eachCount()
    fun day(date: LocalDate) = "%02d.%02d".format(java.util.Locale.ROOT, date.dayOfMonth, date.monthValue)
    return BreaksUi(
        total = all.size,
        days = (0L until BreakHistory.DAYS).map { byDay[first.plusDays(it)] ?: 0 },
        firstDay = day(first),
        lastDay = day(today),
        facts = if (all.isEmpty()) emptyList() else listOfNotNull(
            all.groupingBy { it.server }.eachCount().maxByOrNull { it.value }?.let { "Чаще всего на «${ServerName.parse(it.key).title}»: ${it.value} из ${all.size}." },
            "Самый долгий: ${BreakWords.length(all.maxOf { it.seconds })}.",
            "Из-за вашего интернета: ${all.count { it.end == BreakEnd.OwnNetwork }} из ${all.size}.",
        ),
        lines = all.take(SHOWN).map { BreakLineUi(BreakWords.moment(it.atMillis, zone), BreakWords.length(it.seconds), ServerName.parse(it.server).title, BreakWords.end(it)) },
        note = "Здесь обрывы от 5 секунд. Пауз на 2–5 секунд за 30 дней: ${history.shortSince(from)}. История хранится только на этом телефоне.",
    )
}

private const val SHOWN = 200
