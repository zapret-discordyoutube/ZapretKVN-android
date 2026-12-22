package io.github.zapretkvn.android.ui.servers

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import io.github.zapretkvn.core.designsystem.TextWithSide
import io.github.zapretkvn.android.importer.SubscriptionClientProfile
import io.github.zapretkvn.android.profiles.SubscriptionIdentityInput
import io.github.zapretkvn.android.profiles.SubscriptionSettingsState
import io.github.zapretkvn.core.uimodel.ScreenshotPrivacy

@Composable
fun UrlImportDialog(
    initialUrl: String,
    title: String = "Импорт по URL",
    hideServerAddresses: Boolean,
    onDismiss: () -> Unit,
    onImport: (String, SubscriptionIdentityInput) -> Unit,
) {
    var url by rememberSaveable(initialUrl) { mutableStateOf(initialUrl) }
    var revealed by rememberSaveable { mutableStateOf(false) }
    // null — профиль ещё не выбран: его подскажет сама ссылка (happ://add и подобные).
    var clientProfile by rememberSaveable { mutableStateOf<SubscriptionClientProfile?>(null) }
    var sendHwid by rememberSaveable { mutableStateOf(false) }
    var hwid by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it.take(4096) },
                    label = { Text("HTTPS URL подписки") },
                    singleLine = true,
                    visualTransformation = if (hideServerAddresses && !revealed) {
                        PasswordVisualTransformation(mask = '*')
                    } else {
                        VisualTransformation.None
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (hideServerAddresses) {
                    TextButton(onClick = { revealed = !revealed }) {
                        Text(if (revealed) "Скрыть URL" else "Показать URL")
                    }
                }
                Text(
                    "Открытые add/import-ссылки Happ, INCY и v2RayTun разворачиваются " +
                        "в адрес подписки автоматически.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SubscriptionIdentityFields(
                    clientProfile = clientProfile,
                    onClientProfile = { clientProfile = it },
                    sendHwid = sendHwid,
                    onSendHwid = { sendHwid = it },
                    hwid = hwid,
                    onHwid = { hwid = it },
                    hideSecrets = hideServerAddresses,
                    autoOption = true,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onImport(
                        url,
                        SubscriptionIdentityInput(clientProfile, sendHwid, hwid.trim()),
                    )
                },
                enabled = url.isNotBlank(),
            ) {
                Text("Загрузить preview")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

/**
 * One edit window for a subscription (owner 2026-12-13: «tap the three dots, Edit, fix a couple of letters of the domain — and that's
 * it»): name, the link itself, and under «Дополнительно» the client profile and HWID; the raw JSON and delete are here too. Saving a
 * changed link fetches it at once. The link is masked while «hide addresses» is on, until «Показать» is tapped.
 */
@Composable
fun SubscriptionSettingsDialog(
    settings: SubscriptionSettingsState,
    hideServerAddresses: Boolean,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSave: (SubscriptionIdentityInput) -> Unit,
    onRawJson: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
) {
    var name by remember(settings) { mutableStateOf(settings.profileName) }
    var url by remember(settings) { mutableStateOf(settings.url) }
    var revealed by rememberSaveable { mutableStateOf(!hideServerAddresses) }
    var more by rememberSaveable { mutableStateOf(false) }
    var clientProfile by remember(settings) {
        mutableStateOf<SubscriptionClientProfile?>(settings.clientProfile)
    }
    var sendHwid by remember(settings) { mutableStateOf(settings.sendHwid) }
    var hwid by remember(settings) { mutableStateOf(settings.hwid) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Подписка") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(80) },
                    label = { Text("Название") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("subscription-edit-name"),
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it.trim().take(4096) },
                    label = { Text("Ссылка подписки") },
                    singleLine = false,
                    maxLines = 4,
                    visualTransformation = if (revealed) VisualTransformation.None else PasswordVisualTransformation(mask = '*'),
                    modifier = Modifier.fillMaxWidth().testTag("subscription-edit-url"),
                )
                TextWithSide(
                    gap = 0.dp,
                    lineGap = 0.dp,
                    side = {
                        if (hideServerAddresses) {
                            TextButton(onClick = { revealed = !revealed }) { Text(if (revealed) "Скрыть" else "Показать") }
                        }
                    },
                ) {
                    Text(
                        if (revealed) "Измените адрес, если провайдер сменил домен." else "Ссылка скрыта. Нажмите «Показать», чтобы исправить адрес.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = { more = !more }, modifier = Modifier.testTag("subscription-edit-more")) {
                    Text(if (more) "Скрыть дополнительное" else "Дополнительно: профиль клиента, HWID")
                }
                if (more) {
                    SubscriptionIdentityFields(
                        clientProfile = clientProfile,
                        onClientProfile = { clientProfile = it },
                        sendHwid = sendHwid,
                        onSendHwid = { sendHwid = it },
                        hwid = hwid,
                        onHwid = { hwid = it },
                        hideSecrets = hideServerAddresses,
                    )
                }
                if (onRawJson != null || onDelete != null) {
                    HorizontalDivider()
                    FlowRow {
                        if (onRawJson != null) TextButton(onClick = onRawJson, enabled = !busy) { Text("Исходный JSON") }
                        if (onDelete != null) {
                            TextButton(onClick = onDelete, enabled = !busy) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        SubscriptionIdentityInput(
                            clientProfile, sendHwid, hwid.trim(),
                            url = url.trim().takeIf { it != settings.url },
                            name = name.trim().takeIf { it.isNotEmpty() && it != settings.profileName },
                        ),
                    )
                },
                enabled = !busy && name.isNotBlank() && url.isNotBlank(),
                modifier = Modifier.testTag("subscription-edit-save"),
            ) {
                Text("Сохранить")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

/**
 * Панели с лимитом устройств узнают клиента по User-Agent и `X-HWID`. Пустое поле
 * HWID означает постоянный идентификатор этой установки, а не отсутствие заголовка.
 */
@Composable
private fun SubscriptionIdentityFields(
    clientProfile: SubscriptionClientProfile?,
    onClientProfile: (SubscriptionClientProfile?) -> Unit,
    sendHwid: Boolean,
    onSendHwid: (Boolean) -> Unit,
    hwid: String,
    onHwid: (String) -> Unit,
    hideSecrets: Boolean,
    autoOption: Boolean = false,
) {
    var hwidRevealed by rememberSaveable { mutableStateOf(false) }
    Text(
        "Профиль клиента",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (autoOption) {
            FilterChip(
                selected = clientProfile == null,
                onClick = { onClientProfile(null) },
                label = { Text("Из ссылки") },
            )
        }
        SubscriptionClientProfile.entries.forEach { profile ->
            FilterChip(
                selected = profile == clientProfile,
                onClick = { onClientProfile(profile) },
                label = { Text(profile.displayName()) },
            )
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Передавать стабильный HWID", modifier = Modifier.weight(1f))
        Switch(checked = sendHwid, onCheckedChange = onSendHwid)
    }
    if (sendHwid) {
        OutlinedTextField(
            value = hwid,
            onValueChange = { onHwid(it.take(128)) },
            label = { Text("HWID") },
            placeholder = { Text("Пусто — постоянный ID этой установки") },
            singleLine = true,
            visualTransformation = if (hideSecrets && !hwidRevealed) {
                PasswordVisualTransformation(mask = '*')
            } else {
                VisualTransformation.None
            },
            modifier = Modifier.fillMaxWidth(),
        )
        if (hideSecrets) {
            TextButton(onClick = { hwidRevealed = !hwidRevealed }) {
                Text(if (hwidRevealed) "Скрыть HWID" else "Показать HWID")
            }
        }
    }
}

private fun SubscriptionClientProfile.displayName(): String = when (this) {
    SubscriptionClientProfile.Zapret -> "Zapret KVN"
    SubscriptionClientProfile.Happ -> "Happ"
    SubscriptionClientProfile.Incy -> "INCY"
    SubscriptionClientProfile.V2RayTun -> "v2RayTun"
    SubscriptionClientProfile.Custom -> "Другой"
}
@Composable
fun RenameDialog(
    initialName: String,
    onDismiss: () -> Unit,
    onRename: (String) -> Unit,
    /** The edit window of a profile without a link (file, single key): the raw JSON and delete live here too. */
    onRawJson: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
) {
    var name by remember(initialName) { mutableStateOf(initialName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (onRawJson != null || onDelete != null) "Профиль" else "Переименовать") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(80) },
                    label = { Text("Название") },
                    singleLine = true,
                )
                if (onRawJson != null || onDelete != null) {
                    FlowRow {
                        if (onRawJson != null) TextButton(onClick = onRawJson) { Text("Исходный JSON") }
                        if (onDelete != null) TextButton(onClick = onDelete) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onRename(name) }, enabled = name.isNotBlank()) {
                Text("Сохранить")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

