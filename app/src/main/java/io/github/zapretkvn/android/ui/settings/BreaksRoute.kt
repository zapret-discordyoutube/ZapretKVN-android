package io.github.zapretkvn.android.ui.settings

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.zapretkvn.android.clientreports.BreaksOfLine
import io.github.zapretkvn.android.ui.AppDependencies
import io.github.zapretkvn.android.vpn.VpnConnectionState
import io.github.zapretkvn.clientreports.BreakEnd
import io.github.zapretkvn.clientreports.BreakHistory
import io.github.zapretkvn.clientreports.BreakWords
import io.github.zapretkvn.clientreports.ComplaintBreak
import io.github.zapretkvn.clientreports.ComplaintRecord
import io.github.zapretkvn.clientreports.ComplaintState
import io.github.zapretkvn.core.designsystem.Tone
import io.github.zapretkvn.core.uimodel.ServerName
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

/** The history is read when the page opens: a break is told a minute after it at the earliest. */
@Composable
internal fun BreaksRoute(deps: AppDependencies, padding: PaddingValues) {
    val profiles by deps.profiles.state.collectAsStateWithLifecycle()
    val states by deps.serviceLines.complaintState.collectAsStateWithLifecycle()
    var sent by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    val activeId = profiles.settings.activeProfileId
    val lines = remember(deps.breaks, profiles.serverSummaries, activeId) {
        // The lines of the profile in use first: one name can be a line of two subscriptions.
        val known = profiles.serverSummaries.entries.sortedByDescending { it.key == activeId }.flatMap { (_, summary) -> summary.groups.flatMap { group -> group.options.map { it.tag to it.type } } }
        val live = (deps.vpn.state.value as? VpnConnectionState.Connected)?.profileId == activeId
        val chosen = if (live) deps.vpn.selectorGroups.value.map { it.selected }.toSet() else emptySet()
        breaksToSend(deps.breaks, System.currentTimeMillis(), chosen) { tag -> known.firstOrNull { (name, type) -> name == tag && deps.serviceLines.isOurs(tag, type) }?.second }
    }
    BreaksScreen(
        ui = remember(deps.breaks) { breaksUi(deps.breaks, LocalDate.now(), ZoneId.systemDefault()) },
        contentPadding = padding,
        answer = if (sent.isEmpty()) null else breaksAnswer(sent.map { states[it] }),
        onSend = if (lines.isEmpty()) null else ({ sent = deps.serviceLines.sendBreaks(lines).ifEmpty { listOf(NOT_TAKEN) } }),
    )
}

/**
 * What «Отправить в поддержку» sends: for each line of ours its breaks of 30 days, the lines with the most of them first. A line where only the
 * network of the person was missing is left out: a complaint about it would not be true. [typeOf]: null = not a line of ours.
 */
internal fun breaksToSend(history: BreakHistory, now: Long, connected: Set<String>, typeOf: (String) -> String?): List<BreaksOfLine> {
    val from = now - BreakHistory.DAYS * 24L * 60 * 60_000
    return history.since(from).groupBy { it.server }.entries
        .filter { (_, breaks) -> breaks.any { it.end != BreakEnd.OwnNetwork } }
        .sortedByDescending { it.value.size }
        .mapNotNull { (tag, breaks) ->
            val type = typeOf(tag) ?: return@mapNotNull null
            BreaksOfLine(tag, type, breaks.take(ComplaintRecord.MAX_BREAKS).map { ComplaintBreak(it.atMillis, it.seconds.roundToInt().coerceIn(5, 86_400), it.end) }, history.shortOf(from, tag), tag in connected)
        }
        .take(LINES_SENT)
}

/** Several complaints, one answer: the worst news that asks something of the person comes first. */
internal fun breaksAnswer(states: List<ComplaintState?>): BreaksAnswerUi = when {
    states.any { it == ComplaintState.Sending } -> BreaksAnswerUi("Отправляем…", null, Tone.Neutral)
    states.all { it == ComplaintState.Refused } -> BreaksAnswerUi("Отправить не получилось", "Напишите об этом в поддержку", Tone.Bad)
    states.any { it == ComplaintState.Accepted } && states.none { it == ComplaintState.Waiting } -> BreaksAnswerUi("История отправлена", "Сверим её со своими проверками этих серверов", Tone.Good)
    // null = not known any more: the program was restarted, the history is on disk or already gone.
    else -> BreaksAnswerUi("Отправим, когда появится связь", "История сохранена на этом устройстве", Tone.Warning)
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
        note = "Здесь обрывы от 5 секунд. Пауз на 2–5 секунд за 30 дней: ${history.shortSince(from)}. История хранится на этом телефоне.",
    )
}

private const val SHOWN = 200

/** A person with a long list of servers sends the worst of them, not a hundred complaints. */
private const val LINES_SENT = 10

/** Nothing could be written: read as refused. */
private const val NOT_TAKEN = ""
