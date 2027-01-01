package io.github.zapretkvn.android.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.zapretkvn.core.designsystem.Spacing
import io.github.zapretkvn.core.designsystem.Tone
import io.github.zapretkvn.core.designsystem.toneColor

@Immutable
data class BreakLineUi(val moment: String, val length: String, val server: String, val end: String)

/** [days]: breaks of every day, the oldest first. [facts]: «Чаще всего на Playge: 14 из 21». */
@Immutable
data class BreaksUi(val total: Int, val days: List<Int>, val firstDay: String, val lastDay: String, val facts: List<String>, val lines: List<BreakLineUi>, val note: String)

/** What became of the history the person sent. */
@Immutable
data class BreaksAnswerUi(val title: String, val text: String?, val tone: Tone)

/** The person's own history of breaks (owner 2026-12-31, the pictures approved): thirty days, on this phone until the person sends it. */
@Composable
fun BreaksScreen(
    ui: BreaksUi,
    contentPadding: PaddingValues,
    /** null = nothing was sent from this page yet. */
    answer: BreaksAnswerUi? = null,
    /** null = no break on a line of our service: there is nobody to send it to. */
    onSend: (() -> Unit)? = null,
) {
    // the last ten first: with a long list «Отправить в поддержку» would lie a hundred rows below
    var all by rememberSaveable { mutableStateOf(false) }
    val lines = if (all) ui.lines else ui.lines.take(FEW)
    LazyColumn(
        modifier = Modifier.testTag("breaks-screen"),
        contentPadding = PaddingValues(start = Spacing.screen, end = Spacing.screen, top = contentPadding.calculateTopPadding() + Spacing.s, bottom = contentPadding.calculateBottomPadding() + Spacing.l),
    ) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Spacing.l), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("За 30 дней", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        Text("${ui.total}", style = MaterialTheme.typography.headlineSmall)
                    }
                    if (ui.total > 0) DayBars(ui)
                    ui.facts.forEach { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        }
        item { Box(Modifier.height(Spacing.cardGap)) }
        if (ui.lines.isEmpty()) item { Text("Обрывов не было", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(Spacing.m)) }
        itemsIndexed(lines) { index, line ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = if (index == 0) 16.dp else 0.dp, topEnd = if (index == 0) 16.dp else 0.dp, bottomStart = if (index == lines.lastIndex) 16.dp else 0.dp, bottomEnd = if (index == lines.lastIndex) 16.dp else 0.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainer)
                    .padding(horizontal = Spacing.l),
            ) {
                if (index > 0) HorizontalDivider()
                Row(Modifier.padding(top = Spacing.m)) {
                    Text(line.moment, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    Text(line.length, style = MaterialTheme.typography.titleMedium)
                }
                Text("${line.server} · ${line.end}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = Spacing.m))
            }
        }
        if (lines.size < ui.lines.size) item { TextButton(onClick = { all = true }, modifier = Modifier.testTag("breaks-all")) { Text("Показать все (${ui.lines.size})") } }
        item { Text(ui.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = Spacing.s, vertical = Spacing.m)) }
        if (answer != null) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs), modifier = Modifier.padding(horizontal = Spacing.s).testTag("breaks-answer")) {
                    Text(answer.title, style = MaterialTheme.typography.titleMedium, color = if (answer.tone == Tone.Neutral) MaterialTheme.colorScheme.onSurface else toneColor(answer.tone))
                    answer.text?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
            }
        } else if (onSend != null) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    Button(onClick = onSend, modifier = Modifier.fillMaxWidth().testTag("breaks-send")) { Text("Отправить в поддержку") }
                    Text(
                        "Уйдут время, длительность, сервер и чем кончилось. Сайты и приложения не отправляются.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = Spacing.s),
                    )
                }
            }
        }
    }
}

private const val FEW = 10

@Composable
private fun DayBars(ui: BreaksUi) {
    val most = ui.days.maxOrNull()?.coerceAtLeast(1) ?: 1
    Column(Modifier.semantics { contentDescription = "Обрывы по дням, больше всего за день: $most" }) {
        Row(Modifier.fillMaxWidth().height(72.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            ui.days.forEach { count ->
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight(if (count == 0) 0.03f else maxOf(0.12f, count.toFloat() / most))
                        .clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp))
                        .background(if (count == 0) MaterialTheme.colorScheme.outlineVariant else MaterialTheme.colorScheme.primary),
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = Spacing.xs)) {
            Text(ui.firstDay, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            Text(ui.lastDay, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
