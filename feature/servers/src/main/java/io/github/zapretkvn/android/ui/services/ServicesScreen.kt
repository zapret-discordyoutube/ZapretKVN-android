package io.github.zapretkvn.android.ui.services

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.zapretkvn.core.designsystem.FlagBadge
import io.github.zapretkvn.core.designsystem.Spacing
import io.github.zapretkvn.core.designsystem.SwitchRow
import io.github.zapretkvn.core.designsystem.TextWithSide
import io.github.zapretkvn.core.designsystem.Tone
import io.github.zapretkvn.core.designsystem.toneColor
import io.github.zapretkvn.core.designsystem.ZapretCard
import io.github.zapretkvn.core.designsystem.ZapretIcons

/** More servers than this (over all profiles) and the chooser shows a search field. */
private const val SEARCH_THRESHOLD = 8

/**
 * The «Сервисы» tab (owner 2026-12-18: «сделаем отдельные сервисы для ИИ и на андроид как на виндовс»): ready-made settings per service,
 * grouped. A switch turns a service on with its own default; then it goes through the main server, a server of its own (with «Авто»,
 * a pinned server and a country «Авто» picks from) or straight past the tunnel. The main server is chosen on the «Серверы» tab.
 */
@Composable
fun ServicesScreen(
    ui: ServicesUi,
    contentPadding: PaddingValues,
    onPin: (serviceId: String, ref: String?) -> Unit,
    onEnabledChange: (Boolean) -> Unit = {},
    onMode: (serviceId: String, mode: String) -> Unit = { _, _ -> },
    onCountry: (serviceId: String, flag: String?) -> Unit = { _, _ -> },
    onAddApp: () -> Unit = {},
    onRemoveApp: (serviceId: String) -> Unit = {},
) {
    var expandedId by rememberSaveable { mutableStateOf<String?>(null) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .consumeWindowInsets(contentPadding)
            .testTag("services-screen"),
    ) {
        LazyColumn(
            contentPadding = PaddingValues(horizontal = Spacing.l, vertical = Spacing.s),
            verticalArrangement = Arrangement.spacedBy(Spacing.s),
        ) {
            item(key = "intro") {
                Text(
                    "Готовые настройки для приложений и сайтов: каждый сервис может идти через основной сервер, через свой отдельный сервер " +
                        "или напрямую, мимо VPN. Всё, что здесь не включено, идёт как обычно. Изменение перезапускает VPN.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val (own, ready) = ui.services.partition { it.ownApp }
            item(key = "own-title") {
                Text("Мои приложения", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = Spacing.s))
            }
            items(own, key = { it.id }) { service ->
                ServiceCard(
                    service = service,
                    connected = ui.connected,
                    expanded = expandedId == service.id,
                    onToggle = { expandedId = if (expandedId == service.id) null else service.id },
                    onPin = { ref -> onPin(service.id, ref) },
                    onMode = { mode -> onMode(service.id, mode) },
                    onCountry = { flag -> onCountry(service.id, flag) },
                    onRemove = { onRemoveApp(service.id) },
                )
            }
            item(key = "own-add") {
                ZapretCard(verticalSpacing = Spacing.s) {
                    Text(
                        "Любое приложение телефона может идти через выбранный вами сервер, например игра через одну страну, а браузер через другую.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    androidx.compose.material3.FilledTonalButton(onClick = onAddApp, modifier = Modifier.testTag("service-add-app")) {
                        Icon(ZapretIcons.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text("Добавить приложение", modifier = Modifier.padding(start = Spacing.s))
                    }
                }
            }
            ready.groupBy { it.group }.forEach { (group, services) ->
                if (group.isNotEmpty()) {
                    item(key = "group-$group") {
                        Text(group, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = Spacing.s))
                    }
                }
                items(services, key = { it.id }) { service ->
                    ServiceCard(
                        service = service,
                        connected = ui.connected,
                        expanded = expandedId == service.id,
                        onToggle = { expandedId = if (expandedId == service.id) null else service.id },
                        onPin = { ref -> onPin(service.id, ref) },
                        onMode = { mode -> onMode(service.id, mode) },
                        onCountry = { flag -> onCountry(service.id, flag) },
                    )
                }
            }
            item(key = "rest") {
                ZapretCard {
                    Text("Остальные приложения", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                    Text(
                        (ui.mainServerTitle?.let { "Через $it. " }.orEmpty()) + "Сервер для них выбирается на вкладке «Серверы».",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private val MODES = listOf("main" to "Основной", "own" to "Свой сервер", "direct" to "Напрямую")

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun ServiceCard(
    service: ServiceUi,
    connected: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    onPin: (String?) -> Unit,
    onMode: (String) -> Unit,
    onCountry: (String?) -> Unit,
    onRemove: () -> Unit = {},
) {
    val on = service.mode != "off"
    ZapretCard(verticalSpacing = Spacing.s, modifier = Modifier.testTag("service-${service.id}")) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            Column(modifier = Modifier.weight(1f)) {
                Text(service.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                if (service.covers.isNotEmpty()) {
                    Text(service.covers, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            androidx.compose.material3.Switch(
                checked = on,
                onCheckedChange = { onMode(if (it) service.defaultMode else "off") },
                modifier = Modifier.testTag("service-switch-${service.id}").semantics { contentDescription = service.title },
            )
        }
        if (service.ownApp) {
            if (on && service.outsideVpn) {
                TextWithSide(
                    lineGap = 0.dp,
                    side = { androidx.compose.material3.TextButton(onClick = { onMode(service.mode) }) { Text("Вернуть в VPN") } },
                ) {
                    Text("Сейчас это приложение не идёт через VPN", style = MaterialTheme.typography.bodySmall, color = toneColor(Tone.Warning))
                }
            }
        }
        if (!on) {
            RemoveOwnApp(service, onRemove)
            return@ZapretCard
        }
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
            MODES.forEach { (id, label) ->
                androidx.compose.material3.FilterChip(
                    selected = service.mode == id,
                    onClick = { if (service.mode != id) onMode(id) },
                    label = { Text(label) },
                    modifier = Modifier.testTag("service-mode-${service.id}-$id"),
                )
            }
        }
        if (service.note.isNotEmpty()) {
            Text(service.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (service.mode != "own") {
            RemoveOwnApp(service, onRemove)
            return@ZapretCard
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .selectable(selected = expanded, role = Role.Button, onClick = onToggle)
                .semantics {
                    contentDescription = "Сервер для «${service.title}»"
                    stateDescription = if (expanded) "Развёрнуто" else "Свёрнуто"
                },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.m),
        ) {
            if (service.flag != null) {
                Box(modifier = Modifier.size(28.dp), contentAlignment = Alignment.Center) {
                    FlagBadge(service.flag, size = 24.dp)
                }
            }
            // The mode can be a phrase («Закреплённый сервер не отвечал»): it goes under the server name instead of squeezing it.
            TextWithSide(
                modifier = Modifier.weight(1f),
                lineGap = 0.dp,
                side = {
                    Text(service.modeLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                },
            ) {
                Text(
                    listOfNotNull(
                        service.serverTitle ?: if (connected) null else "Сервер виден при подключении",
                        service.profileName,
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Icon(if (expanded) ZapretIcons.ExpandLess else ZapretIcons.ExpandMore, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (service.countries.size > 1) {
            Text("Страна для «Авто»", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                androidx.compose.material3.FilterChip(selected = service.country == null, onClick = { onCountry(null) }, label = { Text("Любая") })
                service.countries.forEach { flag ->
                    androidx.compose.material3.FilterChip(
                        selected = service.country == flag,
                        onClick = { onCountry(if (service.country == flag) null else flag) },
                        label = { FlagBadge(flag, size = 20.dp) },
                        modifier = Modifier.semantics { contentDescription = "Страна $flag" },
                    )
                }
            }
        }
        if (expanded) {
            Chooser(service, onPin)
        }
        RemoveOwnApp(service, onRemove)
    }
}

/** The last line of the card of an app the person added; a ready service has none. */
@Composable
private fun RemoveOwnApp(service: ServiceUi, onRemove: () -> Unit) {
    if (!service.ownApp) return
    androidx.compose.material3.TextButton(
        onClick = onRemove,
        contentPadding = PaddingValues(0.dp),
        modifier = Modifier.testTag("service-remove-${service.id}"),
    ) { Text("Убрать") }
}

@Composable
private fun Chooser(service: ServiceUi, onPin: (String?) -> Unit) {
    var query by rememberSaveable(service.id) { mutableStateOf("") }
    // Which profiles the user opened; the one holding the current or pinned server is open from the start.
    var opened by rememberSaveable(service.id) { mutableStateOf("") }
    val total = service.profiles.sumOf { it.servers.size }
    val visible = filterServiceServers(service.profiles, query)
    val searching = query.isNotBlank()
    HorizontalDivider()
    ChoiceRow("Автоматически", flag = null, detail = null, selected = service.pinnedRef == null, current = false) { onPin(null) }
    if (total > SEARCH_THRESHOLD) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it.take(40) },
            modifier = Modifier.fillMaxWidth().testTag("service-search-${service.id}"),
            singleLine = true,
            label = { Text("Поиск сервера") },
        )
    }
    visible.forEach { profile ->
        val holdsChoice = profile.servers.any { it.current || it.pinned }
        // A lone profile has nothing to hide behind a header, so it is open from the start.
        val open = searching || holdsChoice || service.profiles.size == 1 || profile.profileId in opened.split(',')
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button) {
                    val ids = opened.split(',').filter { it.isNotEmpty() }.toMutableSet()
                    if (!ids.add(profile.profileId)) ids.remove(profile.profileId)
                    opened = ids.joinToString(",")
                }
                .testTag("service-profile-${service.id}-${profile.profileId.take(8)}"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
        ) {
            Icon(if (open) ZapretIcons.ExpandLess else ZapretIcons.ExpandMore, contentDescription = null)
            Text(
                profile.name + if (profile.active) " · активный" else "",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            Text("${profile.servers.size}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (open) {
            profile.servers.forEach { server ->
                ChoiceRow(server.title, server.flag, server.protocol, selected = server.pinned, current = server.current) {
                    onPin(server.ref)
                }
            }
        }
    }
    if (searching && visible.isEmpty()) {
        Text("Такого сервера нет.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ChoiceRow(title: String, flag: String?, detail: String?, selected: Boolean, current: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.m),
    ) {
        RadioButton(selected = selected, onClick = null)
        Box(modifier = Modifier.size(28.dp), contentAlignment = Alignment.Center) {
            if (flag != null) FlagBadge(flag, size = 24.dp)
        }
        TextWithSide(
            modifier = Modifier.weight(1f),
            lineGap = 0.dp,
            side = { if (current) Text("сейчас", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary) },
        ) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) {
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
