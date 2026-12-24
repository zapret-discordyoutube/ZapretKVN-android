package io.github.zapretkvn.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import io.github.zapretkvn.core.designsystem.CardTitle
import io.github.zapretkvn.core.designsystem.SettingsRow
import io.github.zapretkvn.core.designsystem.Spacing
import io.github.zapretkvn.core.designsystem.SwitchRow
import io.github.zapretkvn.core.designsystem.ZapretCard
import io.github.zapretkvn.core.designsystem.ZapretIcons

data class DeviceUi(val id: String, val name: String, val online: Boolean, val picked: Boolean)
data class FoundUi(val id: String, val name: String, val address: String)
data class RemoteServerUi(val id: String, val name: String, val detail: String, val current: Boolean)
data class HotspotUi(val possible: Boolean, val on: Boolean, val name: String?, val password: String?, val busy: Boolean = false, /** The PC runs in the TUN mode: its network has the VPN at once. */ val vpn: Boolean = false)

/** The picked PC as its own state says it. */
data class RemoteUi(
    val name: String,
    val state: String,
    val server: String,
    val speed: String,
    /** «Подключить», «Отключить», «Отменить». */
    val button: String,
    val turnsOff: Boolean,
    val allowed: Boolean,
    /** Its VPN is on: this phone can go to the internet through it. */
    val usable: Boolean,
    /** The PC prepares the login for this phone. */
    val joining: Boolean,
    /** This phone goes to the internet through this PC now. */
    val through: Boolean,
    val share: Boolean,
    val hotspot: HotspotUi,
    /** Null: the list is on its way. */
    val servers: List<RemoteServerUi>?,
)

data class PairingUi(val name: String, val digits: String, val confirmed: Boolean)

data class DevicesUi(
    val allowControl: Boolean,
    val always: Boolean,
    val devices: List<DeviceUi>,
    val remote: RemoteUi?,
    val searching: Boolean,
    /** Null: nobody has searched yet. */
    val found: List<FoundUi>?,
    val pairing: PairingUi?,
    val busy: Boolean,
    val message: String?,
    /** The PC added a moment ago; null: nothing to offer. */
    val offer: String? = null,
    /** The name of the Wi-Fi network read from a code. */
    val wifi: String? = null,
    /** «Раздача VPN …»: the sharing of this phone in a few words. */
    val shareSummary: String = "",
    val tailscaleSummary: String = "",
)

class DevicesActions(
    val onAllowChange: (Boolean) -> Unit,
    val onAlwaysChange: (Boolean) -> Unit,
    val onPick: (String) -> Unit,
    val onForget: (String) -> Unit,
    val onScan: () -> Unit,
    val onSearch: () -> Unit,
    val onPair: (String) -> Unit,
    val onConfirm: () -> Unit,
    val onReject: () -> Unit,
    val onVpn: (on: Boolean) -> Unit,
    val onServer: (String) -> Unit,
    val onPing: () -> Unit,
    val onShare: (Boolean) -> Unit,
    val onHotspot: (Boolean) -> Unit,
    val onJoinHotspot: () -> Unit,
    val onUsePc: (Boolean) -> Unit,
    val onOffer: (accepted: Boolean) -> Unit,
    val onWifi: (join: Boolean) -> Unit,
    val onOpenShare: () -> Unit,
    val onOpenTailscale: () -> Unit,
    val onMessageShown: () -> Unit,
)

/**
 * «Устройства» (owner 2026-12-22): the PCs paired with this phone, the control of the picked one, the way to add another. Since 2026-12-24 the one page
 * for everything between devices: the internet through a PC and the VPN share of this phone start here too.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DevicesScreen(contentPadding: PaddingValues, ui: DevicesUi, actions: DevicesActions) {
    var forget by remember { mutableStateOf<DeviceUi?>(null) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    if (choosing) ui.remote?.takeIf { it.allowed }?.let { ServerSheet(it, ui.busy, actions, onClose = { choosing = false }) }
    ui.pairing?.let { PairingDialog(it, actions) }
    ui.offer?.let { name -> OfferDialog(name, actions) }
    ui.wifi?.let { name ->
        AlertDialog(
            onDismissRequest = { actions.onWifi(false) },
            title = { Text("Подключиться к Wi‑Fi «$name»?") },
            text = { Text("Это сеть компьютера. Когда телефон подключится к ней, вернитесь сюда: здесь можно управлять компьютером и выходить через него в интернет.") },
            confirmButton = { TextButton(onClick = { actions.onWifi(true) }) { Text("Подключиться") } },
            dismissButton = { TextButton(onClick = { actions.onWifi(false) }) { Text("Отмена") } },
        )
    }
    ui.message?.let { text ->
        AlertDialog(onDismissRequest = actions.onMessageShown, text = { Text(text) }, confirmButton = { TextButton(onClick = actions.onMessageShown) { Text("Понятно") } })
    }
    forget?.let { device ->
        AlertDialog(
            onDismissRequest = { forget = null },
            title = { Text("Забыть «${device.name}»?") },
            text = { Text("Компьютер и телефон больше не смогут управлять друг другом, пока вы не добавите его заново.") },
            confirmButton = { TextButton(onClick = { forget = null; actions.onForget(device.id) }) { Text("Забыть") } },
            dismissButton = { TextButton(onClick = { forget = null }) { Text("Отмена") } },
        )
    }
    val list = rememberLazyListState()
    // The card of a PC that has come on line appears above what was the first item: the list would stay on that item and hide it.
    LaunchedEffect(ui.remote != null) { if (ui.remote != null) list.animateScrollToItem(0) }
    SettingsPageList(contentPadding, tag = "settings-page-devices", state = list) {
        // one PC on line says its name in its own card
        if (ui.devices.size > 1 || ui.devices.any { !it.online }) item(key = "devices", contentType = "rows") {
            RowsCard {
                ui.devices.forEachIndexed { index, device ->
                    if (index > 0) RowDivider()
                    SettingsRow(
                        title = device.name,
                        subtitle = if (device.online) "На связи" else "Не на связи: включите на нём Zapret KVN в той же сети",
                        icon = ZapretIcons.Servers,
                        onClick = { actions.onPick(device.id) },
                        showChevron = false,
                        trailing = if (device.picked && device.online) ({ Icon(ZapretIcons.Ok, contentDescription = "Выбран", tint = MaterialTheme.colorScheme.primary) }) else null,
                        modifier = Modifier.testTag("device-${device.name}"),
                    )
                }
            }
        }
        ui.remote?.let { remote ->
            item(key = "remote", contentType = "card") { RemoteCard(remote, ui.busy, actions, onServers = { choosing = true }) }
            if (remote.allowed) {
                item(key = "home", contentType = "rows") { HomeSharing(remote, ui.busy, actions) }
            }
        }
        item(key = "add", contentType = "card") {
            ZapretCard {
                CardTitle("Добавить компьютер", icon = ZapretIcons.Add)
                HintText("Откройте на компьютере Zapret KVN, страницу «Устройства», и наведите камеру на код. Одно подключение даёт и управление, и интернет через компьютер. Нужна одна сеть: домашняя или Wi‑Fi самого компьютера.")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    Button(onClick = actions.onScan, modifier = Modifier.testTag("device-scan")) { Text("Сканировать QR-код") }
                    OutlinedButton(onClick = actions.onSearch, enabled = !ui.searching, modifier = Modifier.testTag("device-search")) { Text(if (ui.searching) "Ищу…" else "Найти в сети") }
                }
                ui.found?.let { found ->
                    if (found.isEmpty()) HintText("Никого не видно. Проверьте, что телефон и компьютер в одной сети и на компьютере открыта страница «Устройства».")
                    found.forEach { pc -> SettingsRow(title = pc.name, subtitle = pc.address, onClick = { actions.onPair(pc.id) }) }
                }
            }
        }
        item(key = "share", contentType = "rows") {
            RowsCard {
                SettingsRow(
                    title = SettingsPage.Share.title,
                    subtitle = ui.shareSummary + ". Другой телефон, компьютер, телевизор или приставка выходят в интернет через этот телефон",
                    icon = ZapretIcons.Share, onClick = actions.onOpenShare, modifier = Modifier.testTag("device-share"),
                )
                RowDivider()
                SettingsRow(
                    title = "Домашние устройства через Tailscale",
                    subtitle = ui.tailscaleSummary,
                    icon = ZapretIcons.Home, onClick = actions.onOpenTailscale, modifier = Modifier.testTag("device-tailscale"),
                )
            }
        }
        item(key = "rights", contentType = "rows") {
            RowsCard {
                SwitchRow(
                    title = "Разрешить управлять этим устройством",
                    subtitle = "Добавленный компьютер может включать и выключать здесь VPN и менять сервер",
                    icon = ZapretIcons.Shield, checked = ui.allowControl, onCheckedChange = actions.onAllowChange, modifier = Modifier.testTag("device-allow"),
                )
                RowDivider()
                SwitchRow(
                    title = "Всегда доступен",
                    subtitle = "Без этого компьютер видит телефон, пока на нём включён VPN или открыто приложение. С этим видит всегда, но в шторке висит постоянное уведомление",
                    icon = ZapretIcons.Wifi, checked = ui.always, onCheckedChange = actions.onAlwaysChange, modifier = Modifier.testTag("device-always"),
                )
            }
        }
        if (ui.devices.isNotEmpty()) item(key = "forget", contentType = "rows") {
            RowsCard {
                ui.devices.forEachIndexed { index, device ->
                    if (index > 0) RowDivider()
                    SettingsRow(title = "Забыть «${device.name}»", icon = ZapretIcons.Delete, onClick = { forget = device }, showChevron = false)
                }
            }
        }
    }
}

@Composable
private fun PairingDialog(pairing: PairingUi, actions: DevicesActions) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Добавить «${pairing.name}»?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                if (pairing.digits.isEmpty()) Text("Жду ответа компьютера…") else {
                    Text(pairing.digits, style = MaterialTheme.typography.displaySmall, fontFamily = FontFamily.Monospace, modifier = Modifier.testTag("device-digits"))
                    Text(if (pairing.confirmed) "Теперь подтвердите на компьютере" else "На компьютере должны быть те же цифры. Если они отличаются, нажмите «Отмена».")
                }
            }
        },
        confirmButton = { TextButton(onClick = actions.onConfirm, enabled = pairing.digits.isNotEmpty() && !pairing.confirmed) { Text("Совпадают") } },
        dismissButton = { TextButton(onClick = actions.onReject) { Text("Отмена") } },
    )
}

@Composable
private fun OfferDialog(name: String, actions: DevicesActions) {
    AlertDialog(
        onDismissRequest = { actions.onOffer(false) },
        title = { Text("«$name» добавлен") },
        text = { Text("Теперь телефон и компьютер могут управлять друг другом. Телефон может ещё и выходить в интернет через VPN этого компьютера: свой ключ не нужен. Если на телефоне включён VPN, он переключится на компьютер. Это же есть на странице «Устройства».") },
        confirmButton = { TextButton(onClick = { actions.onOffer(true) }, modifier = Modifier.testTag("device-offer-use")) { Text("Выходить через компьютер") } },
        dismissButton = { TextButton(onClick = { actions.onOffer(false) }) { Text("Не сейчас") } },
    )
}

@Composable
private fun RemoteCard(remote: RemoteUi, busy: Boolean, actions: DevicesActions, onServers: () -> Unit) {
    ZapretCard(modifier = Modifier.testTag("device-remote")) {
        CardTitle(remote.name, icon = ZapretIcons.Power)
        Text(remote.state, style = MaterialTheme.typography.titleMedium)
        Text(remote.server, style = MaterialTheme.typography.bodyMedium)
        if (remote.speed.isNotEmpty()) HintText(remote.speed)
        if (remote.allowed) {
            Button(onClick = { actions.onVpn(!remote.turnsOff) }, enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("device-vpn")) { Text(remote.button) }
            OutlinedButton(onClick = onServers, modifier = Modifier.fillMaxWidth().testTag("device-servers")) { Text("Сменить сервер") }
        } else {
            HintText("Управление запрещено: включите на компьютере «Разрешить управлять этим компьютером».")
        }
    }
}

/** The servers of the PC over the page: the list may hold hundreds, the page stays short. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ServerSheet(remote: RemoteUi, busy: Boolean, actions: DevicesActions, onClose: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val words = query.split(' ').filter(String::isNotBlank)
    val shown = remote.servers.orEmpty().filter { s -> words.all { "${s.name} ${s.detail}".contains(it, ignoreCase = true) } }
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(horizontal = Spacing.screen), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
            CardTitle("Серверы: ${remote.name}", icon = ZapretIcons.Globe)
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().testTag("device-server-search"), label = { Text("Найти сервер") }, singleLine = true)
            OutlinedButton(onClick = actions.onPing, enabled = !busy) { Text("Проверить пинг") }
            if (remote.servers == null) HintText("Список загружается…") else if (shown.isEmpty()) HintText("Ничего не найдено")
        }
        LazyColumn(Modifier.fillMaxWidth().testTag("device-server-list"), contentPadding = PaddingValues(bottom = Spacing.l)) {
            items(shown, key = { it.id }, contentType = { "server" }) { server ->
                SettingsRow(
                    title = server.name, subtitle = server.detail, onClick = { actions.onServer(server.id); onClose() }, showChevron = false,
                    trailing = if (server.current) ({ Icon(ZapretIcons.Ok, contentDescription = "Выбран", tint = MaterialTheme.colorScheme.primary) }) else null,
                )
            }
        }
    }
}

@Composable
private fun HomeSharing(remote: RemoteUi, busy: Boolean, actions: DevicesActions) {
    val hotspot = remote.hotspot
    RowsCard {
        // a switch, not a button: the person must see that the phone already goes through the PC (owner 2026-12-24: «ничего не делает»)
        if (remote.usable || remote.through) {
            SwitchRow(
                title = "Выходить в интернет через этот компьютер",
                subtitle = if (remote.joining) "Компьютер готовит вход…" else if (remote.through) "Включено: интернет телефона идёт через VPN этого компьютера" else "Телефон возьмёт VPN компьютера, свой ключ не нужен. Работает в одной сети и через его точку доступа",
                icon = ZapretIcons.Globe, checked = remote.through || remote.joining, enabled = !busy, onCheckedChange = actions.onUsePc, modifier = Modifier.testTag("device-use"),
            )
            RowDivider()
        }
        SwitchRow(
            title = "Раздача VPN на компьютере", subtitle = "Другие устройства дома выходят в интернет через его VPN",
            icon = ZapretIcons.Share, checked = remote.share, enabled = !busy, onCheckedChange = actions.onShare,
        )
        if (hotspot.possible) {
            RowDivider()
            SwitchRow(
                title = "Точка доступа Wi‑Fi на компьютере",
                subtitle = if (hotspot.busy) "Компьютер переключает сеть, это до 20 секунд…" else if (hotspot.on && hotspot.vpn) "Сеть включена, и VPN в ней есть сразу: просто подключитесь к ней" else if (hotspot.on) "Сеть включена. Для VPN подключитесь к ней и включите «Выходить в интернет через этот компьютер»" else "Телефон подключается к Wi‑Fi компьютера, даже если вы в разных домашних сетях",
                icon = ZapretIcons.Wifi, checked = hotspot.on, enabled = !busy, onCheckedChange = actions.onHotspot, modifier = Modifier.testTag("device-hotspot"),
            )
            if (hotspot.name != null) {
                RowDivider()
                SettingsRow(title = "Подключиться к «${hotspot.name}»", subtitle = "Android спросит, сохранить ли эту сеть", icon = ZapretIcons.Wifi, onClick = actions.onJoinHotspot, modifier = Modifier.testTag("device-join"))
                SelectionContainer { HintText("Пароль сети: ${hotspot.password.orEmpty()}", Modifier.padding(horizontal = Spacing.l, vertical = Spacing.s)) }
            }
        }
    }
}
