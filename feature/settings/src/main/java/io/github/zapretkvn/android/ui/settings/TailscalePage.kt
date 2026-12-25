package io.github.zapretkvn.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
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
    /** Lets the apps in for the home devices only; restarts the VPN. */
    val onAllowApps: (packages: Set<String>) -> Unit,
    /** The person does not need the home in these apps. */
    val onSkipApps: (packages: Set<String>) -> Unit,
    val onHomeApps: () -> Unit,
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
                        ui.loginCode?.let { LoginElsewhere(it) }
                    }
                    if (ui.connected && phase == TailnetPhase.Failed) {
                        Button(onClick = actions.onLoginAgain, modifier = Modifier.fillMaxWidth().testTag("tailscale-login-again")) { Text("Войти заново") }
                    }
                }
            }
        }
        if (running && ui.askApps.isNotEmpty()) {
            item(key = "ask-apps", contentType = "card") { AskAppsCard(ui.askApps, actions) }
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
                        subtitle = "Весь их интернет идёт через VPN, и домашние устройства в них открываются",
                        icon = ZapretIcons.Apps,
                        onClick = actions.onApps,
                        modifier = Modifier.testTag("tailscale-apps"),
                    )
                    RowDivider()
                    SettingsRow(
                        title = "Только домашние устройства",
                        subtitle = homeAppsSummary(ui.homeApps),
                        icon = ZapretIcons.Home,
                        onClick = actions.onHomeApps,
                        modifier = Modifier.testTag("tailscale-home-apps"),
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

/**
 * The login confirmed on another phone or a computer (owner 2026-12-25: a phone that is not one's own, the account must not be typed there).
 * The link names only this node: whoever opens it signs in with their own account and lets the node in.
 */
@Composable
private fun LoginElsewhere(code: QrMatrix) {
    var shown by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { shown = !shown }, modifier = Modifier.fillMaxWidth().testTag("tailscale-login-elsewhere")) {
        Text(if (shown) "Скрыть код" else "Войти с другого устройства")
    }
    if (shown) {
        Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            QrPicture(code, "Код для входа в Tailscale с другого устройства", Modifier.testTag("tailscale-login-code"))
        }
        HintText("Наведите на код камеру телефона, где вы уже вошли в Tailscale, и подтвердите. Аккаунт на этом телефоне вводить не нужно.")
        HintText("После этого домашние устройства откроются и здесь. Закрыть доступ можно в любой момент: удалите этот телефон из списка устройств на сайте Tailscale.")
    }
}

private const val ASK_SHOWN = 4

/** Apps past the VPN do not see the home, and Android tells nobody about it: the person says which of them need it. */
@Composable
private fun AskAppsCard(apps: List<HomeAppUi>, actions: TailscaleActions) {
    val packages = apps.map { it.packageName }
    // One app: the question is about it, nothing to tick.
    var ticked by rememberSaveable(packages) { mutableStateOf(if (packages.size == 1) packages else emptyList()) }
    // The state of the network stands below: a list of twenty would push it off the screen.
    var all by rememberSaveable(packages) { mutableStateOf(apps.size <= ASK_SHOWN + 1) }
    ZapretCard {
        CardTitle(if (apps.size == 1) "«${apps[0].label}» не видит домашние устройства" else "Кому ещё нужны домашние устройства?", icon = ZapretIcons.Warning)
        HintText(
            if (apps.size == 1) "Приложение идёт мимо VPN, а Tailscale работает внутри него. Обычный интернет в приложении не изменится. VPN перезапустится."
            else "Эти приложения идут мимо VPN и домашних устройств не видят. Отметьте нужные: обычный интернет в них не изменится. VPN перезапустится.",
        )
        if (apps.size > 1) {
            (if (all) apps else apps.take(ASK_SHOWN)).forEach { app ->
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("tailscale-ask-${app.packageName}").toggleable(
                        value = app.packageName in ticked, role = Role.Checkbox,
                        onValueChange = { on -> ticked = if (on) ticked + app.packageName else ticked - app.packageName },
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.m),
                ) {
                    Checkbox(checked = app.packageName in ticked, onCheckedChange = null)
                    Text(app.label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                }
            }
            if (!all) TextButton(onClick = { all = true }, modifier = Modifier.fillMaxWidth().testTag("tailscale-ask-all")) { Text("Показать все: ${apps.size}") }
        }
        Button(
            // The rest was seen and not chosen: it is not asked about again.
            onClick = { actions.onSkipApps(packages.toSet()); actions.onAllowApps(ticked.toSet()) },
            enabled = ticked.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().testTag("tailscale-allow-apps"),
        ) { Text("Пустить к домашним устройствам") }
        TextButton(onClick = { actions.onSkipApps(packages.toSet()) }, modifier = Modifier.fillMaxWidth().testTag("tailscale-skip-apps")) { Text("Не нужно") }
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
