package io.github.zapretkvn.android.ui.servers

import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.zapretkvn.core.designsystem.FlagAwareText
import io.github.zapretkvn.core.designsystem.FlagBadge
import io.github.zapretkvn.core.designsystem.FlagSmall
import io.github.zapretkvn.core.designsystem.Motion
import io.github.zapretkvn.core.designsystem.Spacing
import io.github.zapretkvn.core.designsystem.TextWithSide
import io.github.zapretkvn.core.designsystem.ZapretCard
import io.github.zapretkvn.core.designsystem.ZapretIcons
import io.github.zapretkvn.core.designsystem.splitFlagStrip

/** Действия списка серверов; все лямбды стабильны (создаются через `remember` в Route). */
@Stable
class ServerListActions(
    val onSelect: (groupTag: String, serverTag: String) -> Unit,
    /** Проверка группы: [only] — только эти серверы (страна, найденные); пусто — вся группа. */
    val onMeasure: ((groupTag: String, only: List<String>) -> Unit)? = null,
    val onStopMeasure: ((groupTag: String) -> Unit)? = null,
    /** «Скорость»: the speed check of the group ([only]: the found servers); null = no button. */
    val onMeasureSpeed: ((groupTag: String, only: List<String>) -> Unit)? = null,
    val onToggleGroup: (groupTag: String) -> Unit = {},
    val onToggleSection: (sectionKey: String, expand: Boolean) -> Unit = { _, _ -> },
    val onChangeProfile: (() -> Unit)? = null,
    /** ⟳ of the subscription line: refresh the active subscription in one tap. */
    val onRefreshProfile: (() -> Unit)? = null,
    /** Opens a provider page (support chat, web page) in the browser or Telegram. */
    val onOpenUrl: ((String) -> Unit)? = null,
    /** Долгое нажатие на строку: добавить в избранное или убрать; null — избранного нет. */
    val onFavorite: ((serverTag: String, favorite: Boolean) -> Unit)? = null,
    /** «⋮» of a line of our service ([ServerLineSheet]); null = no button. */
    val onMore: ((row: ServerRowUi) -> Unit)? = null,
)

/**
 * Состояние фильтров над списком. Ничего не закреплено: чипы прокручиваются вместе
 * со списком. [onQuery] == null — строка поиска живёт снаружи (в шапке экрана),
 * в списке остаются только чипы.
 */
@Stable
class ServerTools(
    val filter: ServerFilter,
    val chips: ServerChips,
    val onQuery: ((String) -> Unit)?,
    val onChip: (ServerChip) -> Unit,
    val onReset: () -> Unit,
    /** Подсказать про избранное: оно есть, но звёздочек ещё нет. */
    val favoritesHint: Boolean = false,
)

const val SERVER_LIST_TAG = "profile-servers-sheet"

/**
 * Список серверов: профиль → группы → (секции по странам) → строки. Один `LazyColumn`
 * с `key` и `contentType`; чипы и поиск не закреплены. Ничего не считает сам —
 * рисует готовую [ServerListModel].
 */
@Composable
fun ServerList(
    model: ServerListModel,
    actions: ServerListActions,
    tools: ServerTools?,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(horizontal = Spacing.screen, vertical = Spacing.s),
    testTag: String = SERVER_LIST_TAG,
    leading: (@Composable () -> Unit)? = null,
    /** Компактные строки серверов (настройка вкладки «Серверы»); по умолчанию обычные. */
    compact: Boolean = false,
) {
    LazyColumn(
        state = listState,
        modifier = modifier.testTag(testTag),
        contentPadding = contentPadding,
    ) {
        if (leading != null) item(key = "leading", contentType = "leading") { leading() }
        serverItems(model.items, actions, tools, compact)
    }
}

/** Сдвиг вправо на каждый уровень вложенной папки. */
private val FOLDER_INDENT = 14.dp

private fun LazyListScope.serverItems(
    list: List<ServerListItem>,
    actions: ServerListActions,
    tools: ServerTools?,
    compact: Boolean,
) {
    items(list, key = { it.key }, contentType = { it.contentType }) { item ->
        when (item) {
            is ServerListItem.Profile -> ProfileHeaderCard(item.header, actions.onChangeProfile, actions.onRefreshProfile, actions.onOpenUrl)
            ServerListItem.Tools -> if (tools != null) ServerToolsBar(tools)
            is ServerListItem.Group -> GroupCard(item, actions)
            is ServerListItem.Section -> SectionRow(
                item = item,
                modifier = Modifier.padding(start = FOLDER_INDENT * item.depth),
                onToggle = actions.onToggleSection,
                onMeasure = actions.onMeasure?.takeIf { item.measurable }?.let { measure ->
                    { measure(item.groupTag, item.section.rows.map { it.tag }) }
                },
            )
            is ServerListItem.Server -> ServerRow(
                row = item.row,
                position = item.position,
                onClick = if (item.readOnly) null else {
                    { actions.onSelect(item.row.groupTag, item.row.tag) }
                },
                onFavorite = actions.onFavorite?.let { toggle -> { toggle(item.row.tag, !item.row.favorite) } },
                modifier = (if (item.animate) Modifier.animateItem(fadeInSpec = tween(Motion.QUICK), placementSpec = null) else Modifier)
                    .padding(start = FOLDER_INDENT * (item.depth - 1).coerceAtLeast(0)),
                compact = compact,
                onMore = actions.onMore?.takeIf { item.row.ours }?.let { more -> { more(item.row) } },
            )
            is ServerListItem.FoundProbe -> FoundProbeBar(item, actions)
            is ServerListItem.Note -> Text(
                item.text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.xs, vertical = Spacing.s),
            )
            ServerListItem.EmptyFilter -> Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = Spacing.xl),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("Ничего не найдено", style = MaterialTheme.typography.titleMedium)
                if (tools != null) TextButton(onClick = tools.onReset) { Text("Сбросить фильтры") }
            }
        }
    }
}

/**
 * The subscription line at the top of the list (owner 2026-12-13: the big «Профиль» card with flags and «Сменить» was «too many
 * actions»): protocols · servers · updated and a one-tap ⟳; then what the provider said — traffic with a thin bar, paid-until, a
 * notice, a support button, a move. The name and the switch live in the top bar; the countries are the chips right below.
 */
@Composable
fun ProfileHeaderCard(
    header: ProfileHeaderUi,
    onChange: (() -> Unit)?,
    onRefresh: (() -> Unit)? = null,
    onOpenUrl: ((String) -> Unit)? = null,
    /** The name line: only where the top bar does not show the name (a profile without servers). */
    showName: Boolean = false,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = Spacing.s)
            .testTag("servers-subscription-line"),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        if (showName) {
            TextWithSide(
                gap = 0.dp,
                lineGap = 0.dp,
                side = { if (onChange != null) TextButton(onClick = onChange) { Text("Подписки") } },
            ) { Text(header.name, style = MaterialTheme.typography.titleMedium) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                val facts = listOfNotNull(header.protocols, header.counts).joinToString(" · ")
                if (facts.isNotEmpty()) Text(facts, style = MaterialTheme.typography.bodyMedium)
                Text(header.updated, style = MaterialTheme.typography.bodySmall, color = muted)
                header.marksFrom?.let {
                    Text("Отметки серверов: данные от $it", style = MaterialTheme.typography.bodySmall, color = muted, modifier = Modifier.testTag("servers-marks-from"))
                }
            }
            header.provider?.supportUrl?.let { url ->
                if (onOpenUrl != null) {
                    IconButton(onClick = { onOpenUrl(url) }, modifier = Modifier.testTag("servers-support")) {
                        Icon(ZapretIcons.Chat, contentDescription = "Поддержка провайдера")
                    }
                }
            }
            if (header.refreshable && onRefresh != null) {
                IconButton(onClick = onRefresh, modifier = Modifier.testTag("servers-refresh")) {
                    Icon(ZapretIcons.Refresh, contentDescription = "Обновить подписку")
                }
            }
        }
        header.provider?.let { provider -> ProviderBlock(provider, onOpenUrl) }
    }
}

@Composable
internal fun ProviderBlock(provider: ProviderLineUi, onOpenUrl: ((String) -> Unit)?) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    provider.moved?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.testTag("servers-moved"))
    }
    if (provider.traffic != null || provider.expires != null) {
        FlowRow(itemVerticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
            provider.traffic?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            provider.expires?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (provider.expiresWarn) MaterialTheme.colorScheme.error else muted,
                )
            }
        }
        provider.trafficShare?.let { share ->
            LinearProgressIndicator(
                progress = { share },
                modifier = Modifier.fillMaxWidth().height(4.dp),
                color = if (share >= 0.9f) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                drawStopIndicator = {},
            )
        }
    }
    provider.announce?.let { text ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.medium)
                .background(MaterialTheme.colorScheme.secondaryContainer)
                .then(provider.webPageUrl?.takeIf { onOpenUrl != null }?.let { url -> Modifier.clickable { onOpenUrl!!(url) } } ?: Modifier)
                .padding(horizontal = Spacing.m, vertical = Spacing.s)
                .testTag("servers-announce"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
        ) {
            Icon(ZapretIcons.Info, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
            Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
}

@Composable
private fun GroupCard(item: ServerListItem.Group, actions: ServerListActions) {
    val group = item.group
    ZapretCard(
        modifier = Modifier.padding(top = Spacing.cardGap, bottom = Spacing.s),
        verticalSpacing = Spacing.s,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Text(group.title, style = MaterialTheme.typography.titleMedium)
                group.explanation?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (item.collapsible) {
                IconButton(onClick = { actions.onToggleGroup(group.tag) }) {
                    Icon(
                        if (item.expanded) ZapretIcons.ExpandLess else ZapretIcons.ExpandMore,
                        contentDescription = if (item.expanded) "Свернуть группу" else "Развернуть группу",
                    )
                }
            }
        }
        if (!item.expanded) {
            group.currentLine?.let { FlagAwareText(it, style = MaterialTheme.typography.bodyMedium) }
            TextButton(onClick = { actions.onToggleGroup(group.tag) }) {
                Text("Показать ${group.rows.size}")
            }
            return@ZapretCard
        }
        val measure = actions.onMeasure
        if (item.showControls && measure != null && group.probeLine != null) {
            // Two buttons in a row and the hint UNDER them: beside two buttons the hint was squeezed into a word-breaking column (2026-12-13).
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                itemVerticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.m),
            ) {
                val stop = actions.onStopMeasure
                if (group.measuring && stop != null) {
                    OutlinedButton(
                        onClick = { stop(group.tag) },
                        modifier = Modifier.testTag("servers-measure-stop"),
                    ) { Text("Остановить") }
                } else {
                    // Идёт поиск или фильтр — проверяются только найденные, как в v2rayNG.
                    val found = item.found?.takeIf { it.size < group.rows.size }
                    FilledTonalButton(
                        onClick = { measure(group.tag, found.orEmpty()) },
                        enabled = group.live && !group.measuring && found?.isEmpty() != true,
                        modifier = Modifier.testTag(if (found != null) "servers-measure-found" else "servers-measure-all"),
                    ) {
                        Text(
                            when {
                                group.measuring -> "Проверяем…"
                                found != null -> "Проверить найденные · ${found.size}"
                                else -> "Проверить все"
                            },
                        )
                    }
                }
                actions.onMeasureSpeed?.let { speed ->
                    val found = item.found?.takeIf { it.size < group.rows.size }
                    OutlinedButton(
                        onClick = { speed(group.tag, found.orEmpty()) },
                        enabled = group.live && !group.measuring && found?.isEmpty() != true,
                        modifier = Modifier.testTag("servers-measure-speed"),
                    ) { Text("Скорость") }
                }
            }
            Text(
                group.probeLine,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            group.progressFraction?.let {
                LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth())
            }
        }
        group.better?.let { hint ->
            TextWithSide(
                gap = 0.dp,
                lineGap = 0.dp,
                side = { TextButton(onClick = { actions.onSelect(group.tag, hint.serverTag) }) { Text("Переключить") } },
            ) { Text(hint.text, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

/**
 * Поиск или фильтр в единственной группе: «Найдено N» и «Проверить найденные». Проверяются
 * только результаты — удобно найти серверы одного узла в длинном списке и проверить их.
 */
@Composable
private fun FoundProbeBar(item: ServerListItem.FoundProbe, actions: ServerListActions) {
    val group = item.group
    val measure = actions.onMeasure ?: return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = Spacing.s),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        TextWithSide(
            modifier = Modifier.fillMaxWidth(),
            side = {
                val stop = actions.onStopMeasure
                if (group.measuring && stop != null) {
                    OutlinedButton(onClick = { stop(group.tag) }, modifier = Modifier.testTag("servers-measure-stop")) {
                        Text("Остановить")
                    }
                } else {
                    FilledTonalButton(
                        onClick = { measure(group.tag, item.found) },
                        enabled = group.live,
                        modifier = Modifier.testTag("servers-measure-found"),
                    ) { Text("Проверить найденные") }
                }
            },
        ) {
            Text(
                group.probeLine?.takeIf { group.measuring } ?: "Найдено ${item.found.size}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!group.live) {
            Text(
                "Проверка доступна после подключения",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        group.progressFraction?.let {
            LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth())
        }
    }
}

/** Ряд флагов профиля (декоративный: страны названы в строках серверов). */
@Composable
fun FlagStrip(strip: String, extra: Int, modifier: Modifier = Modifier, size: Dp = FlagSmall) {
    val flags = remember(strip) { splitFlagStrip(strip) }
    Row(
        modifier = modifier.clearAndSetSemantics {},
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        flags.forEach { FlagBadge(it, size = size) }
        if (extra > 0) {
            Text(
                "+$extra",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Чипы (и, если задан [ServerTools.onQuery], поле поиска) — обычный элемент списка, не закреплён. */
@Composable
private fun ServerToolsBar(tools: ServerTools) {
    var moreOpen by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = Spacing.s),
        verticalArrangement = Arrangement.spacedBy(Spacing.s),
    ) {
        tools.onQuery?.let { onQuery ->
            ServerSearchField(
                query = tools.filter.query,
                onQuery = onQuery,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
        ) {
            tools.chips.primary.forEach { chip ->
                FilterChip(
                    selected = tools.filter.chip == chip.chip,
                    onClick = { tools.onChip(chip.chip) },
                    label = { FlagAwareText(chip.label, style = MaterialTheme.typography.labelLarge) },
                )
            }
            if (tools.chips.more.isNotEmpty()) {
                FilterChip(
                    selected = tools.chips.more.any { it.chip == tools.filter.chip },
                    onClick = { moreOpen = true },
                    label = { Text("Ещё") },
                )
                DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                    tools.chips.more.forEach { chip ->
                        DropdownMenuItem(
                            text = { FlagAwareText(chip.label) },
                            onClick = {
                                moreOpen = false
                                tools.onChip(chip.chip)
                            },
                        )
                    }
                }
            }
        }
        if (tools.favoritesHint) {
            Text(
                "Удерживайте сервер, чтобы добавить его в избранное",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Компактное поле поиска серверов (одна строка, 48 dp). */
@Composable
fun ServerSearchField(
    query: String,
    onQuery: (String) -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
) {
    OutlinedTextField(
        value = query,
        onValueChange = onQuery,
        placeholder = { Text("Название или страна") },
        leadingIcon = { Icon(ZapretIcons.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQuery("") }) {
                    Icon(ZapretIcons.Close, contentDescription = "Очистить поиск")
                }
            }
        },
        singleLine = true,
        modifier = modifier
            .let { if (focusRequester != null) it.focusRequester(focusRequester) else it }
            .testTag("profile-servers-filter"),
    )
}

/**
 * Готовый список для шторки «Быстрый выбор» (Главная) и аналогичных мест:
 * группы → строки [ServerRow], поиск и чипы появляются при >8 серверах.
 *
 * [onMeasure] != null добавляет в карточку группы «Проверить все» (доступна, если
 * [ServerGroupUi.live]). Модели групп строят [liveServerGroups] / [offlineServerGroups].
 */
@Composable
fun ServerPickerContent(
    groups: List<ServerGroupUi>,
    onSelect: (groupTag: String, serverTag: String) -> Unit,
    modifier: Modifier = Modifier,
    onMeasure: ((groupTag: String, only: List<String>) -> Unit)? = null,
    testTag: String = SERVER_LIST_TAG,
    leading: (@Composable () -> Unit)? = null,
) {
    var filter by rememberSaveable(stateSaver = FilterSaver) { mutableStateOf(ServerFilter()) }
    var toggled by rememberSaveable(stateSaver = StringSetSaver) { mutableStateOf(emptySet<String>()) }
    var sections by rememberSaveable(stateSaver = SectionStateSaver) { mutableStateOf(SectionState()) }
    val chips = remember(groups) { serverChips(groups) }
    val cards = groups.size > 1 || onMeasure != null
    val pinned = rememberPinnedTags(groups)
    val model = remember(groups, filter, toggled, cards, sections, pinned) {
        buildServerList(
            groups, header = null, filter = filter, toggledGroups = toggled, compact = true,
            groupCards = cards, sections = sections, pinnedTags = pinned,
        )
    }
    val tools = remember(model.showTools, chips, filter) {
        if (model.showTools) {
            ServerTools(
                filter = filter,
                chips = chips,
                onQuery = { filter = filter.copy(query = it.take(80)) },
                onChip = { filter = filter.copy(chip = it) },
                onReset = { filter = ServerFilter() },
            )
        } else {
            null
        }
    }
    val actions = remember(onSelect, onMeasure) {
        ServerListActions(
            onSelect = onSelect,
            onMeasure = onMeasure,
            onToggleGroup = { tag -> toggled = if (tag in toggled) toggled - tag else toggled + tag },
            onToggleSection = { key, expand -> sections = sections.with(key, expand) },
        )
    }
    ServerList(
        model = model,
        actions = actions,
        tools = tools,
        modifier = modifier,
        testTag = testTag,
        contentPadding = PaddingValues(start = Spacing.screen, end = Spacing.screen, bottom = Spacing.xl),
        leading = leading,
    )
}

/** Теги, выбранные при первом показе: их секции остаются раскрытыми, даже когда выбор переехал. */
@Composable
fun rememberPinnedTags(groups: List<ServerGroupUi>): Set<String> {
    val initial = rememberSaveable { ArrayList(groups.flatMap { g -> g.rows.filter { it.selected }.map { it.tag } }) }
    return remember(initial) { initial.toSet() }
}

val StringSetSaver = androidx.compose.runtime.saveable.Saver<Set<String>, ArrayList<String>>(
    save = { ArrayList(it) },
    restore = { it.toSet() },
)

val SectionStateSaver = androidx.compose.runtime.saveable.Saver<SectionState, ArrayList<String>>(
    save = { it.save() },
    restore = { SectionState.restore(it) },
)

/** Строка поиска переживает поворот экрана; чип — нет (сбрасывается на «Все»). */
val FilterSaver = androidx.compose.runtime.saveable.Saver<ServerFilter, String>(
    save = { it.query },
    restore = { ServerFilter(query = it) },
)
