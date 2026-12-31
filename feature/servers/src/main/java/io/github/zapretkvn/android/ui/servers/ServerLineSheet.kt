package io.github.zapretkvn.android.ui.servers

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.zapretkvn.core.designsystem.Spacing
import io.github.zapretkvn.core.designsystem.Tone
import io.github.zapretkvn.core.designsystem.ZapretIcons
import io.github.zapretkvn.core.designsystem.toneColor

/** One thing the person can say is wrong. [choices]: what exactly, asked next; [typed]: a free line may be added. */
data class ComplaintChoiceUi(val code: String, val word: String, val choices: List<ComplaintChoiceUi> = emptyList(), val typed: Boolean = false)

/** Where the complaint is after the choice. */
enum class ComplaintProgressUi { Sending, Accepted, Waiting, Refused }

/** What the person reads after the choice; pure, so the words are tested. */
data class ComplaintAnswerUi(val title: String, val text: String?, val tone: Tone)

fun complaintAnswer(progress: ComplaintProgressUi, note: ServiceNoteUi?): ComplaintAnswerUi = when (progress) {
    ComplaintProgressUi.Sending -> ComplaintAnswerUi("Отправляем…", null, Tone.Neutral)
    ComplaintProgressUi.Accepted -> ComplaintAnswerUi(
        "Жалоба принята",
        note?.marks?.firstOrNull()?.let { "Мы уже знаем: ${it.known}" } ?: "Сбоев на этом сервере пока не видим, проверим",
        Tone.Good,
    )
    ComplaintProgressUi.Waiting -> ComplaintAnswerUi("Отправим, когда появится связь", "Жалоба сохранена на этом устройстве", Tone.Warning)
    ComplaintProgressUi.Refused -> ComplaintAnswerUi("Отправить не получилось", "Напишите об этом в поддержку", Tone.Bad)
}

/**
 * «⋮» of a line of our service (owner 2026-12-25): what the service says about it, when that was checked, and the complaint in two
 * taps: «⋮» and the reason. Lives inside a `ModalBottomSheet` of the route.
 */
@Composable
fun ServerLineSheet(
    row: ServerRowUi,
    reasons: List<ComplaintChoiceUi>,
    /** null = nothing was sent from this sheet yet. */
    progress: ComplaintProgressUi?,
    onComplain: (problem: String, resource: String?, words: String) -> Unit,
    onSupport: () -> Unit,
    /** How the server does with everybody and what the person had on it; null = nothing to show. */
    quality: LineQualityUi? = null,
    own: OwnBreaksUi? = null,
    onAllBreaks: () -> Unit = {},
) {
    // The code of the reason whose [ComplaintChoiceUi.choices] are open, then the one that asks for words.
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    var typing by rememberSaveable { mutableStateOf<String?>(null) }
    var words by rememberSaveable { mutableStateOf("") }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(start = Spacing.l, end = Spacing.l, bottom = Spacing.l)
            .testTag("server-line-sheet"),
        verticalArrangement = Arrangement.spacedBy(Spacing.m),
    ) {
        Column {
            Text(row.title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            Text(row.kind, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        row.noteFull?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("server-line-note-full")) }
        row.packets?.let { goes ->
            Text(
                if (goes) "UDP проходит: звонки и игры идут через этот сервер."
                else "UDP не проходит. Сайты и видео открываются по TCP, а звонки и игры могут не соединиться.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("server-line-udp"),
            )
        }
        // «Хорошо» only says that there is no mark: beside the word of the quality it would argue with it.
        row.service?.takeIf { quality == null || it.marks.isNotEmpty() || it.leaving != null }?.let { ServiceState(it) }
        quality?.let { q ->
            Column(modifier = Modifier.testTag("line-quality")) {
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Text("Качество сервера:", style = MaterialTheme.typography.titleMedium)
                    Text(q.word, style = MaterialTheme.typography.titleMedium, color = if (q.tone == Tone.Neutral) MaterialTheme.colorScheme.onSurfaceVariant else toneColor(q.tone))
                }
                q.rows.forEach { (name, value) -> FactLine(name, value) }
                q.from?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
        own?.let { mine ->
            Column(modifier = Modifier.testTag("line-own-breaks")) {
                Text("У вас на этом сервере", style = MaterialTheme.typography.titleMedium)
                Text(mine.title, style = MaterialTheme.typography.bodyMedium)
                mine.rows.forEach { (name, value) -> FactLine(name, value) }
                TextButton(onClick = onAllBreaks, contentPadding = FLAT) { Text("Все обрывы") }
            }
        }
        if (progress != null) {
            val answer = complaintAnswer(progress, row.service)
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs), modifier = Modifier.testTag("complaint-answer")) {
                Text(answer.title, style = MaterialTheme.typography.titleMedium, color = if (answer.tone == Tone.Neutral) MaterialTheme.colorScheme.onSurface else toneColor(answer.tone))
                answer.text?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
        } else {
            val parent = reasons.firstOrNull { it.code == opened }
            Text(
                parent?.word ?: "Сообщить о проблеме",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            Column {
                (parent?.choices ?: reasons).forEach { choice ->
                    ChoiceLine(choice, chosen = typing == choice.code) {
                        when {
                            choice.choices.isNotEmpty() -> opened = choice.code
                            choice.typed -> typing = choice.code
                            parent != null -> onComplain(parent.code, choice.code, "")
                            else -> onComplain(choice.code, null, "")
                        }
                    }
                }
            }
            if (parent != null && typing != null) {
                OutlinedTextField(
                    value = words,
                    onValueChange = { words = it.take(MAX_WORDS) },
                    label = { Text("Сайт или приложение, можно не писать") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("complaint-words"),
                )
                Button(
                    onClick = { onComplain(parent.code, typing, words) },
                    modifier = Modifier.fillMaxWidth().testTag("complaint-send"),
                ) { Text("Отправить") }
            }
            if (parent != null) TextButton(onClick = { opened = null; typing = null }, contentPadding = FLAT) { Text("Назад") }
        }
        TextButton(onClick = onSupport, contentPadding = FLAT, modifier = Modifier.testTag("complaint-support")) { Text("Написать в поддержку") }
    }
}

/** [word]: «среднее», «нет свежих данных»; [from]: «По данным сервиса, 3 мин назад». */
@androidx.compose.runtime.Immutable
data class LineQualityUi(val word: String, val tone: Tone, val rows: List<Pair<String, String>>, val from: String?)

@androidx.compose.runtime.Immutable
data class OwnBreaksUi(val title: String, val rows: List<Pair<String, String>>)

@Composable
private fun FactLine(name: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth().heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
        Text(name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ServiceState(note: ServiceNoteUi) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs), modifier = Modifier.testTag("server-state")) {
        if (note.known && note.marks.isEmpty()) StateLine(ZapretIcons.Ok, "Хорошо", Tone.Good)
        note.marks.forEach { StateLine(ZapretIcons.Warning, it.word, it.tone) }
        note.leaving?.let {
            StateLine(ZapretIcons.Hourglass, it.text, Tone.Warning)
            Text(it.advice, style = MaterialTheme.typography.bodyMedium)
        }
        Text(
            "По данным сервиса, проверено ${note.checked}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun StateLine(icon: ImageVector, word: String, tone: Tone) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
        Icon(icon, contentDescription = null, tint = toneColor(tone), modifier = Modifier.size(18.dp))
        Text(word, style = MaterialTheme.typography.titleSmall, color = toneColor(tone))
    }
}

@Composable
private fun ChoiceLine(choice: ComplaintChoiceUi, chosen: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp)
            .testTag("complaint-${choice.code}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.m),
    ) {
        Text(choice.word, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        if (choice.choices.isNotEmpty()) Icon(ZapretIcons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        if (chosen) Icon(ZapretIcons.Ok, contentDescription = "выбрано", tint = MaterialTheme.colorScheme.primary)
    }
}

private const val MAX_WORDS = 100

/** Text buttons start where the text above them starts. */
private val FLAT = PaddingValues(vertical = Spacing.s)
