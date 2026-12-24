package io.github.zapretkvn.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.zapretkvn.android.tailnet.TailnetDevice
import io.github.zapretkvn.android.tailnet.TailnetNames
import io.github.zapretkvn.android.tailnet.TailnetPhase
import io.github.zapretkvn.core.designsystem.CardTitle
import io.github.zapretkvn.core.designsystem.SettingsRow
import io.github.zapretkvn.core.designsystem.Spacing
import io.github.zapretkvn.core.designsystem.SwitchRow
import io.github.zapretkvn.core.designsystem.TextWithSide
import io.github.zapretkvn.core.designsystem.ZapretCard
import io.github.zapretkvn.core.designsystem.ZapretIcons

class TailscaleActions(
    val onEnabledChange: (Boolean) -> Unit,
    val onLogin: (url: String) -> Unit,
    val onLogout: () -> Unit,
    /** Deletes the login and asks for a new one. */
    val onLoginAgain: () -> Unit,
    /** Two empty words remove the name server. */
    val onHomeNames: (domain: String, dns: String) -> Unit,
    /** The list of the apps that use the VPN: the home opens only in them. */
    val onApps: () -> Unit,
)

/**
 * «Tailscale» (owner 2026-12-24): Android gives the VPN to one app, so the Tailscale app cannot work beside this one. The node lives inside
 * the VPN of this app: one login by a link, and the person's own computers open from the phone.
 */
@Composable
fun TailscaleScreen(contentPadding: PaddingValues, ui: TailscaleUi, actions: TailscaleActions) {
    var confirmLogout by rememberSaveable { mutableStateOf(false) }
    var editNames by rememberSaveable { mutableStateOf(false) }
    if (confirmLogout) {
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text("Выйти из Tailscale?") },
            text = { Text("Телефон пропадёт из вашей сети Tailscale, домашние устройства перестанут открываться. VPN перезапустится. Войти снова можно в любой момент.") },
            confirmButton = { TextButton(onClick = { confirmLogout = false; actions.onLogout() }) { Text("Выйти") } },
            dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text("Отмена") } },
        )
    }
    if (editNames) HomeNamesDialog(ui, onDismiss = { editNames = false }, onSave = { domain, dns -> editNames = false; actions.onHomeNames(domain, dns) })
    val phase = ui.state.phase
    val steps = tailscaleSteps(ui)
    val running = ui.enabled && ui.connected && phase == TailnetPhase.Running
    SettingsPageList(contentPadding, tag = "settings-page-tailscale") {
        item(key = "switch", contentType = "rows") {
            RowsCard {
                SwitchRow(
                    title = "Домашние устройства через Tailscale",
                    subtitle = "Домашний компьютер или сервер открывается с телефона откуда угодно. Приложение Tailscale здесь не нужно. Переключение перезапускает VPN.",
                    icon = ZapretIcons.Home,
                    checked = ui.enabled,
                    onCheckedChange = actions.onEnabledChange,
                    modifier = Modifier.testTag("tailscale-enabled"),
                    switchDescription = "Домашние устройства через Tailscale",
                )
            }
        }
        tailscaleNote(ui)?.let { note ->
            item(key = "state", contentType = "card") {
                ZapretCard {
                    Text(note, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("tailscale-note"))
                    val url = ui.state.loginUrl
                    if (ui.connected && phase == TailnetPhase.NeedsLogin && url != null) {
                        Button(onClick = { actions.onLogin(url) }, modifier = Modifier.fillMaxWidth().testTag("tailscale-login")) { Text("Войти в Tailscale") }
                    }
                    if (ui.connected && phase == TailnetPhase.Failed) {
                        Button(onClick = actions.onLoginAgain, modifier = Modifier.fillMaxWidth().testTag("tailscale-login-again")) { Text("Войти заново") }
                    }
                }
            }
        }
        if (running) {
            item(key = "devices", contentType = "card") {
                ZapretCard {
                    CardTitle("Ваши устройства", icon = ZapretIcons.Servers)
                    if (ui.state.devices.isEmpty()) {
                        HintText("В сети пока только этот телефон. Поставьте Tailscale на домашний компьютер и войдите в тот же аккаунт.")
                    } else {
                        HintText("Впишите имя или адрес в браузере или в нужном приложении. Долгое нажатие выделяет текст.")
                        ui.state.devices.take(MAX_DEVICES).forEach { TailnetDeviceRow(it) }
                        if (ui.state.devices.size > MAX_DEVICES) HintText("И ещё ${ui.state.devices.size - MAX_DEVICES}.")
                    }
                    if (ui.state.selfAddress.isNotEmpty()) HintText("Этот телефон в сети: ${ui.state.selfName}, ${ui.state.selfAddress}")
                }
            }
        } else if (steps.isNotEmpty()) {
            item(key = "steps", contentType = "card") {
                ZapretCard {
                    CardTitle("Как подключить", icon = ZapretIcons.Info)
                    steps.forEachIndexed { index, step -> StepRow(index + 1, step) }
                }
            }
        }
        if (ui.enabled && ui.strictPrivateDns) {
            item(key = "private-dns", contentType = "card") {
                ZapretCard {
                    HintText("В настройках Android указан частный DNS-сервер, поэтому устройства не откроются по имени. Выберите там «Автоматически» или открывайте их по адресу.")
                }
            }
        }
        if (ui.enabled) {
            item(key = "more", contentType = "rows") {
                RowsCard {
                    SettingsRow(
                        title = "Приложения для VPN",
                        subtitle = "Домашние устройства открываются только в них. Проверьте, что нужное приложение включено",
                        icon = ZapretIcons.Apps,
                        onClick = actions.onApps,
                        modifier = Modifier.testTag("tailscale-apps"),
                    )
                    RowDivider()
                    SettingsRow(
                        title = "Домашние имена",
                        subtitle = if (ui.homeDomain.isEmpty()) "Если дома свой DNS-сервер, например AdGuard Home, и у устройств свои имена"
                        else "Имена ${ui.homeDomain} спрашиваются у ${ui.homeDns}",
                        icon = ZapretIcons.Edit,
                        onClick = { editNames = true },
                        modifier = Modifier.testTag("tailscale-names"),
                    )
                    if (running) {
                        RowDivider()
                        SettingsRow(
                            title = "Выйти из Tailscale",
                            subtitle = "Убрать этот телефон из вашей сети",
                            icon = ZapretIcons.Close,
                            onClick = { confirmLogout = true },
                            showChevron = false,
                            modifier = Modifier.testTag("tailscale-logout"),
                        )
                    }
                }
            }
        }
        item(key = "facts", contentType = "card") {
            ZapretCard {
                HintText("Остальной интернет идёт как раньше. Другие ваши устройства не могут зайти на этот телефон.")
            }
        }
    }
}

@Composable
private fun TailnetDeviceRow(device: TailnetDevice) {
    TextWithSide(
        modifier = Modifier.fillMaxWidth(),
        lineGap = 0.dp,
        side = {
            Text(
                if (device.online) "в сети" else "не в сети",
                style = MaterialTheme.typography.bodyMedium,
                color = if (device.online) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
    ) {
        SelectionContainer {
            Column {
                Text(device.name, style = MaterialTheme.typography.bodyLarge)
                Text(device.address, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun HomeNamesDialog(ui: TailscaleUi, onDismiss: () -> Unit, onSave: (String, String) -> Unit) {
    var domain by rememberSaveable { mutableStateOf(ui.homeDomain) }
    var dns by rememberSaveable { mutableStateOf(ui.homeDns) }
    val empty = domain.isBlank() && dns.isBlank()
    val goodDomain = TailnetNames.domain(domain)
    val goodDns = TailnetNames.dnsAddress(dns)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Домашние имена") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                OutlinedTextField(
                    value = domain, onValueChange = { domain = it }, label = { Text("Домен, например home.arpa") }, singleLine = true,
                    isError = domain.isNotBlank() && goodDomain == null, modifier = Modifier.fillMaxWidth().testTag("tailscale-domain"),
                )
                OutlinedTextField(
                    value = dns, onValueChange = { dns = it }, label = { Text("Адрес DNS в Tailscale") }, singleLine = true,
                    isError = dns.isNotBlank() && goodDns == null, modifier = Modifier.fillMaxWidth().testTag("tailscale-dns"),
                )
                HintText(
                    if (dns.isNotBlank() && goodDns == null) "Нужен адрес домашнего DNS в сети Tailscale, он начинается со 100. Адрес вида 192.168 отсюда не виден."
                    else "Имена этого домена будет искать ваш домашний DNS-сервер. Оставьте поля пустыми, если его нет.",
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (empty) onSave("", "") else onSave(goodDomain.orEmpty(), goodDns.orEmpty()) },
                enabled = empty || (goodDomain != null && goodDns != null),
            ) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

private const val MAX_DEVICES = 40
