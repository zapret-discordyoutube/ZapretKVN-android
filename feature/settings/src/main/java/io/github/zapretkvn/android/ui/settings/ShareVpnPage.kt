package io.github.zapretkvn.android.ui.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.zapretkvn.core.designsystem.CardTitle
import io.github.zapretkvn.core.designsystem.SettingsRow
import io.github.zapretkvn.core.designsystem.Spacing
import io.github.zapretkvn.core.designsystem.SwitchRow
import io.github.zapretkvn.core.designsystem.TextWithSide
import io.github.zapretkvn.core.designsystem.ZapretCard
import io.github.zapretkvn.core.designsystem.ZapretIcons

/**
 * «Раздать VPN» (owner 2026-12-21): other devices of the home network use the VPN of this phone. The person picks the device, reads
 * the steps for it, sees what has to be typed there and whether the device came. The app never writes to the clipboard: the values can
 * be selected by a long press, the link goes through the system «Поделиться».
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ShareVpnScreen(
    contentPadding: PaddingValues,
    ui: ShareUi,
    /** The picture of [ShareUi.link]; the camera library lives in the app module. */
    qr: ImageBitmap?,
    nowMillis: Long,
    onEnabledChange: (Boolean) -> Unit,
    onOpenChange: (Boolean) -> Unit,
    onRenewLogin: () -> Unit,
    onSendLink: (link: String) -> Unit,
    onRefreshDevices: () -> Unit,
) {
    var kindId by rememberSaveable { mutableStateOf(ShareKind.Phone.id) }
    var confirmRenew by rememberSaveable { mutableStateOf(false) }
    val kind = ShareKind.fromId(kindId)
    if (confirmRenew) {
        AlertDialog(
            onDismissRequest = { confirmRenew = false },
            title = { Text("Сменить логин и пароль?") },
            text = { Text("Устройства со старым логином перестанут подключаться: на них нужно будет вписать новый или снова навести камеру на код. VPN перезапустится.") },
            confirmButton = { TextButton(onClick = { confirmRenew = false; onRenewLogin() }) { Text("Сменить") } },
            dismissButton = { TextButton(onClick = { confirmRenew = false }) { Text("Отмена") } },
        )
    }
    SettingsPageList(contentPadding, tag = "settings-page-share") {
        item(key = "switch", contentType = "rows") {
            RowsCard {
                SwitchRow(
                    title = "Раздавать VPN",
                    subtitle = "Телефоны, компьютер, телевизор и приставка в той же домашней сети выходят в интернет через VPN этого телефона. Включение перезапускает VPN.",
                    icon = ZapretIcons.Wifi,
                    checked = ui.enabled,
                    onCheckedChange = onEnabledChange,
                    modifier = Modifier.testTag("share-enabled"),
                    switchDescription = "Раздавать VPN",
                )
            }
        }
        shareObstacle(ui)?.let { text ->
            item(key = "obstacle", contentType = "card") {
                ZapretCard {
                    CardTitle("Сейчас раздать не получится", icon = ZapretIcons.Warning)
                    Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("share-obstacle"))
                }
            }
        }
        item(key = "steps", contentType = "card") {
            ZapretCard {
                CardTitle("Что подключаем", icon = ZapretIcons.Apps)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    ShareKind.entries.forEach { option ->
                        FilterChip(
                            selected = option == kind,
                            onClick = { kindId = option.id },
                            label = { Text(option.title) },
                            modifier = Modifier.testTag("share-kind-${option.id}"),
                        )
                    }
                }
                shareSteps(kind, ui).forEachIndexed { index, step -> StepRow(index + 1, step) }
            }
        }
        if (ui.enabled && ui.address != null) {
            if (kind == ShareKind.Phone) {
                item(key = "code", contentType = "card") {
                    ZapretCard {
                        CardTitle("Код для второго телефона", icon = ZapretIcons.Code)
                        if (qr != null) {
                            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                // White around the code in every theme: a camera does not read it on a dark ground.
                                Box(Modifier.background(Color.White, RoundedCornerShape(12.dp)).padding(12.dp)) {
                                    Image(qr, contentDescription = "QR-код для подключения второго телефона", modifier = Modifier.size(240.dp))
                                }
                            }
                        }
                        HintText("В коде адрес этого телефона, логин и пароль. Показывайте его только своим.")
                        ui.link?.let { link ->
                            OutlinedButton(onClick = { onSendLink(link) }, modifier = Modifier.testTag("share-send-link")) { Text("Отправить ссылку") }
                        }
                    }
                }
            } else {
                item(key = "data", contentType = "rows") {
                    val withoutPassword = kind == ShareKind.Tv
                    if (!withoutPassword || ui.open) {
                        RowsCard {
                            ValueRow("Адрес (сервер, хост)", ui.address)
                            RowDivider()
                            ValueRow("Порт", (if (withoutPassword) ui.openPort else ui.port).toString())
                            if (!withoutPassword) {
                                RowDivider()
                                ValueRow("Логин", ui.user)
                                RowDivider()
                                ValueRow("Пароль", ui.password)
                            }
                        }
                    }
                }
            }
        }
        if (ui.enabled) {
            item(key = "devices", contentType = "card") {
                ZapretCard {
                    CardTitle("Кто подключён", icon = ZapretIcons.Servers)
                    val devices = ui.devices
                    when {
                        !ui.connected -> HintText("Список появится, когда VPN подключён.")
                        devices.isNullOrEmpty() -> HintText("Пока никто не выходил в интернет через этот телефон. Откройте на устройстве любой сайт и нажмите «Проверить».")
                        else -> devices.forEach { device -> DeviceRow(device, nowMillis) }
                    }
                    if (ui.connected) {
                        OutlinedButton(onClick = onRefreshDevices, modifier = Modifier.testTag("share-refresh")) { Text("Проверить") }
                    }
                }
            }
        }
        item(key = "access", contentType = "rows") {
            RowsCard {
                SwitchRow(
                    title = "Без пароля в домашней сети",
                    subtitle = "Для телевизоров и консолей, которые не умеют вводить пароль. Отдельный порт ${ui.openPort} открыт всем устройствам вашей домашней сети, поэтому не включайте в чужом Wi‑Fi: в кафе, гостинице или общежитии.",
                    icon = ZapretIcons.Warning,
                    checked = ui.open,
                    enabled = ui.enabled,
                    onCheckedChange = onOpenChange,
                    modifier = Modifier.testTag("share-open"),
                    switchDescription = "Без пароля в домашней сети",
                )
                if (ui.enabled) {
                    RowDivider()
                    SettingsRow(
                        title = "Сменить логин и пароль",
                        subtitle = "Если их узнал кто-то лишний",
                        icon = ZapretIcons.Refresh,
                        onClick = { confirmRenew = true },
                        modifier = Modifier.testTag("share-renew"),
                    )
                }
            }
        }
    }
}

@Composable
internal fun StepRow(number: Int, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m), modifier = Modifier.fillMaxWidth()) {
        Box(
            // as high as the line of the number and a little more: with a fixed size a large system font was cut by the circle
            Modifier.size(with(LocalDensity.current) { MaterialTheme.typography.labelLarge.lineHeight.toDp() } + 6.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(number.toString(), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onPrimaryContainer)
        }
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f).padding(top = 3.dp))
    }
}

@Composable
private fun ValueRow(label: String, value: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.l, vertical = Spacing.m)) {
        SelectionContainer { Text(value, style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace) }
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun DeviceRow(device: ShareDevice, nowMillis: Long) {
    TextWithSide(
        modifier = Modifier.fillMaxWidth(),
        lineGap = 0.dp,
        side = {
            Text(
                shareSeen(device, nowMillis) + if (device.withoutPassword) ", без пароля" else "",
                style = MaterialTheme.typography.bodyMedium,
                color = if (device.active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
    ) {
        Text(device.address, style = MaterialTheme.typography.bodyLarge, fontFamily = FontFamily.Monospace)
    }
}
