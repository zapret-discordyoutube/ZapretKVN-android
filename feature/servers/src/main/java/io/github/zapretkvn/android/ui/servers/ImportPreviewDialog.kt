package io.github.zapretkvn.android.ui.servers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.zapretkvn.android.profiles.ImportPreview
import io.github.zapretkvn.core.uimodel.ScreenshotPrivacy

@Composable
fun ImportPreviewDialog(
    preview: ImportPreview,
    hideServerAddresses: Boolean,
    busy: Boolean,
    onDismiss: () -> Unit,
    onCreate: (String) -> Unit,
    onSplit: (String) -> Unit,
    onAppend: (String) -> Unit,
    onRefresh: (Boolean) -> Unit,
) {
    var name by remember(preview) { mutableStateOf(preview.suggestedName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                when {
                    preview.isRefresh -> "Обновление подписки"
                    preview.hasSubscriptionUrl -> "Новая подписка"
                    preview.splittableServerCount > 1 -> "Новые серверы"
                    preview.serverCount > 0 -> "Новый сервер"
                    else -> "Новый профиль"
                },
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    if (preview.hasSubscriptionUrl) {
                        ScreenshotPrivacy.subscriptionSource(
                            preview.sourceDescription,
                            hideServerAddresses,
                        )
                    } else {
                        preview.sourceDescription
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    if (preview.serverCount > 0) "Серверов: ${preview.serverCount}" else "Готовый файл настроек sing-box",
                )
                if (preview.serverLabels.isNotEmpty()) {
                    Text(
                        if (hideServerAddresses) {
                            preview.serverLabels.joinToString(" • ") {
                                ScreenshotPrivacy.serverLabel(it, hidden = true)
                            }
                        } else {
                            preview.serverLabels.joinToString(" • ")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!preview.isRefresh) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it.take(80) },
                        label = { Text("Название") },
                        singleLine = true,
                    )
                }
                preview.activityWarning?.let {
                    Text(it, color = MaterialTheme.colorScheme.error)
                }
                preview.importWarnings.forEach {
                    Text(it, color = MaterialTheme.colorScheme.error)
                }
                if (preview.importNotes.isNotEmpty()) {
                    // Параметры, которые ядро не применяет, — справка, а не тревога: красный
                    // цвет пугал новичков, хотя сервер работает (15.10.2026).
                    var notesShown by remember(preview) { mutableStateOf(false) }
                    TextButton(onClick = { notesShown = !notesShown }) {
                        Text(
                            if (notesShown) {
                                "Скрыть технические заметки"
                            } else {
                                "Технические заметки (${preview.importNotes.size}) — на работу не влияют"
                            },
                        )
                    }
                    if (notesShown) {
                        preview.importNotes.forEach {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (preview.selectionChanged) {
                    Text(
                        "Выбранного сервера больше нет в подписке: будет выбран первый доступный.",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                preview.splitRefreshSummary?.let { summary ->
                    Text(
                        "Раздельные профили: ${summary.updated} обновится, " +
                            "${summary.added} добавится, ${summary.removed} удалится.",
                        color = if (summary.removed > 0) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    if (summary.connectedProfileRemoved) {
                        Text(
                            "Подключённый сервер удалён из подписки: после обновления VPN будет отключён.",
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                if (preview.activeRefresh) {
                    Text(
                        "Профиль сейчас подключён. Перезапуск возможен только отдельным подтверждением ниже.",
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (!preview.isRefresh && preview.splittableServerCount > 1) {
                    HorizontalDivider()
                    Text(
                        if (preview.splitSupported) {
                            "Серверы будут в одном списке, переключаться между ними можно одним нажатием. " +
                                "По отдельности их добавляют, когда каждому нужны свои маршруты и настройки" +
                                if (preview.hasSubscriptionUrl) "; обновляться они всё равно будут вместе." else "."
                        } else {
                            "Серверы будут в одном списке, переключаться между ними можно одним нажатием."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // In the text and not beside «Добавить»: three buttons in the button row ran into each other on a phone.
                    if (preview.splitSupported) {
                        TextButton(
                            onClick = { onSplit(name) },
                            enabled = name.isNotBlank() && !busy,
                            modifier = Modifier.testTag("import-split-profiles"),
                        ) {
                            Text("Каждый сервер отдельно: ${preview.splittableServerCount}")
                        }
                    }
                }
                if (!preview.isRefresh && preview.isSingleManaged && preview.appendTargets.isNotEmpty()) {
                    HorizontalDivider()
                    Text("Или добавить сервер в список:")
                    preview.appendTargets.take(4).forEach { profile ->
                        TextButton(onClick = { onAppend(profile.id) }, enabled = !busy) {
                            Text(profile.name)
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (preview.isRefresh) {
                Column(horizontalAlignment = Alignment.End) {
                    if (preview.activeRefresh) {
                        TextButton(onClick = { onRefresh(true) }, enabled = !busy) {
                            Text(
                                if (preview.splitRefreshSummary?.connectedProfileRemoved == true) {
                                    "Обновить и отключить"
                                } else {
                                    "Сохранить и переподключить"
                                },
                            )
                        }
                    }
                    if (preview.splitRefreshSummary?.connectedProfileRemoved != true) {
                        TextButton(onClick = { onRefresh(false) }, enabled = !busy) {
                            Text(if (preview.activeRefresh) "Сохранить без перезапуска" else "Обновить")
                        }
                    }
                }
            } else {
                Button(
                    onClick = { onCreate(name) },
                    enabled = name.isNotBlank() && !busy,
                    modifier = Modifier.testTag("import-confirm"),
                ) {
                    Text("Добавить")
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Отмена") } },
    )
}
