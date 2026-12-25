package io.github.zapretkvn.android.ui.servers

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import io.github.zapretkvn.core.designsystem.EmptyState
import io.github.zapretkvn.core.designsystem.Spacing
import io.github.zapretkvn.core.designsystem.ZapretIcons
import io.github.zapretkvn.core.designsystem.ZapretTopBar

/** Действия вкладки «Серверы»; создаются один раз в Route. */
class ServersScreenActions(
    val onSelect: (groupTag: String, serverTag: String) -> Unit,
    /** [only] — только эти серверы (страна, найденные); пусто — вся группа. */
    val onMeasure: (groupTag: String, only: List<String>) -> Unit,
    val onStopMeasure: (groupTag: String) -> Unit,
    /** «Скорость» of a group: the speed check inside the core, the traffic is not switched. */
    val onMeasureSpeed: (groupTag: String, only: List<String>) -> Unit = { _, _ -> },
    /** The switcher in the top bar: the sheet with all subscriptions (owner 2026-12-13: one button at the top). */
    val onOpenProfiles: () -> Unit,
    val onOpenEditor: (profileId: String) -> Unit,
    /** ⟳ of the subscription line: refresh in one tap. */
    val onRefreshProfile: (profileId: String) -> Unit = {},
    /** Opens a provider page (support chat, web page). */
    val onOpenUrl: (String) -> Unit = {},
    /** Звёздочка: сервер активного профиля в избранное или из него. */
    val onFavorite: (serverTag: String, favorite: Boolean) -> Unit,
    /** «⋮» of a line of our service: its state and the complaint. */
    val onMore: (row: ServerRowUi) -> Unit = {},
    /** Выбрана сортировка: сохраняется в настройках и переживает перезапуск. */
    val onSort: (ServerSort) -> Unit = {},
    /** Переключён «Компактные строки»: сохраняется в настройках. */
    val onCompact: (Boolean) -> Unit = {},
    /** Выбрана группировка («auto», «none» или уровни через «+»): сохраняется в настройках. */
    val onGrouping: (String) -> Unit = {},
)

/**
 * Вкладка «Серверы»: профиль → группы → (секции по странам) → строки. Экран ничего не
 * читает из хранилищ: получает готовую [ServersUi] и лямбды. Локальное UI-состояние —
 * поиск, чип, сортировка, раскрытые группы и секции.
 *
 * Поиск не занимает места: иконка лупы в шапке раскрывает поле прямо в шапке
 * (список остаётся на весь экран); чипы — обычный элемент списка и уезжают вверх.
 */
@Composable
fun ServersScreen(
    ui: ServersUi,
    busy: Boolean,
    importer: ProfileImporter,
    actions: ServersScreenActions,
    contentPadding: PaddingValues,
    /** Растёт при повторном нажатии на вкладку «Серверы»: список уезжает наверх. */
    scrollToTop: Int = 0,
    /** Сохранённая сортировка; настройки читаются асинхронно, поэтому может прийти позже. */
    savedSort: ServerSort = ServerSort.Subscription,
    /** Сохранённый вид строк: компактные или обычные. */
    compactRows: Boolean = false,
    /** Сохранённая группировка списка; настройки читаются асинхронно, поэтому может прийти позже. */
    savedGrouping: String = ServerGrouping.AUTO,
) {
    var sort by rememberSaveable(savedSort) { mutableStateOf(savedSort) }
    var grouping by rememberSaveable(savedGrouping) { mutableStateOf(savedGrouping) }
    var groupingOpen by rememberSaveable { mutableStateOf(false) }
    // Порядок фиксируется в момент выбора сортировки: замеры строку не переставляют.
    var order by rememberSaveable { mutableStateOf(ArrayList<String>()) }
    val content = ui as? ServersUi.Content
    // Восстановленная сортировка: порядок фиксируется на первом содержимом, как при выборе.
    LaunchedEffect(sort, content != null) {
        if (content != null && sort != ServerSort.Subscription && order.isEmpty()) {
            order = ArrayList(frozenOrder(content.groups, sort))
        }
    }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var filter by rememberSaveable(content?.profileId, stateSaver = FilterSaver) { mutableStateOf(ServerFilter()) }
    val canSearch = content != null && content.groups.flatMap { it.rows }.distinctBy { it.tag }.size > FILTER_THRESHOLD
    val searching = canSearch && searchOpen

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .consumeWindowInsets(contentPadding),
    ) {
        if (searching) {
            SearchBar(
                query = filter.query,
                onQuery = { filter = filter.copy(query = it.take(MAX_QUERY)) },
                onClose = {
                    searchOpen = false
                    filter = filter.copy(query = "")
                },
            )
        } else {
            val activeName = when (ui) {
                is ServersUi.Content -> ui.header.name
                is ServersUi.NoServers -> ui.header.name
                else -> null
            }
            ZapretTopBar(
                title = "Серверы",
                titleContent = activeName?.let { name -> { ServersTitle(listOfNotNull(content?.header?.marksFrom?.let { "Отметки от $it" }, name).joinToString(" · "), actions.onOpenProfiles) } },
                actions = {
                    if (canSearch) {
                        IconButton(onClick = { searchOpen = true }, modifier = Modifier.testTag("servers-search-toggle")) {
                            Icon(ZapretIcons.Search, contentDescription = "Поиск серверов")
                        }
                    }
                    if (content != null && content.groups.sumOf { it.rows.size } > 1) {
                        SortMenu(
                            current = sort,
                            compact = compactRows,
                            onCompact = actions.onCompact,
                            grouping = grouping,
                            onGrouping = { groupingOpen = true },
                        ) { chosen ->
                            sort = chosen
                            order = ArrayList(frozenOrder(content.groups, chosen))
                            actions.onSort(chosen)
                        }
                    }
                },
            )
        }
        if (busy) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = "Операция с профилем выполняется" },
            )
        }
        when (ui) {
            ServersUi.Empty -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .testTag("profiles-empty"),
            ) {
                EmptyState(
                    title = "Пока нет серверов",
                    body = "Добавьте подписку, файл или ссылку. Серверы появятся здесь.",
                    icon = ZapretIcons.Servers,
                ) {
                    ImportSourceButtons(importer, enabled = !busy)
                }
            }
            ServersUi.NoActive -> EmptyState(
                title = "Подписка не выбрана",
                body = "Выберите подписку на вкладке «Подписки», чтобы увидеть её серверы.",
                icon = ZapretIcons.Servers,
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                Button(onClick = actions.onOpenProfiles) { Text("Открыть подписки") }
            }
            is ServersUi.NoServers -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Spacing.screen, vertical = Spacing.s),
            ) {
                EmptyState(
                    title = "В профиле нет списка серверов",
                    body = "Это свой JSON без группы серверов. Подключение идёт по его собственным " +
                        "правилам, выбирать здесь нечего.",
                    icon = ZapretIcons.Code,
                ) {
                    OutlinedButton(onClick = { actions.onOpenEditor(ui.profileId) }) { Text("Исходный JSON") }
                }
            }
            is ServersUi.Content -> key(ui.profileId) {
                ServersBody(ui, order, sort, filter, { filter = it }, actions, scrollToTop, compactRows, grouping)
            }
        }
    }
    if (groupingOpen) {
        GroupingDialog(
            current = grouping,
            onChoose = { mode ->
                groupingOpen = false
                grouping = mode
                actions.onGrouping(mode)
            },
            onDismiss = { groupingOpen = false },
        )
    }
}

/**
 * The top-bar title of the Servers tab: «Серверы» and, small and muted under it, whose servers these are (owner 2026-12-19: subscriptions
 * have a tab of their own and are not mixed with servers). A tap opens «Подписки», where a subscription is chosen, refreshed or edited.
 */
@Composable
private fun ServersTitle(subscription: String, onOpenSubscriptions: () -> Unit) {
    Column(
        modifier = Modifier
            .clip(MaterialTheme.shapes.small)
            .clickable(onClickLabel = "Открыть подписки", role = Role.Button, onClick = onOpenSubscriptions)
            .padding(vertical = 2.dp, horizontal = Spacing.xs)
            .testTag("servers-subscription-name"),
    ) {
        Text("Серверы", style = MaterialTheme.typography.titleLarge, maxLines = 1)
        Text(
            subscription,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Поиск в шапке: стрелка закрывает и очищает, крестик стирает текст. */
@Composable
private fun SearchBar(query: String, onQuery: (String) -> Unit, onClose: () -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .padding(horizontal = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onClose) {
            Icon(ZapretIcons.Back, contentDescription = "Закрыть поиск")
        }
        TextField(
            value = query,
            onValueChange = onQuery,
            placeholder = { Text("Название или страна") },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onQuery("") }) {
                        Icon(ZapretIcons.Close, contentDescription = "Очистить поиск")
                    }
                }
            },
            singleLine = true,
            colors = TextFieldDefaults.colors(
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent,
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
            ),
            modifier = Modifier
                .weight(1f)
                .focusRequester(focus)
                .testTag("profile-servers-filter"),
        )
    }
}

/** Меню «⋮» вкладки «Серверы»: сортировка и вид строк. */
@Composable
private fun SortMenu(
    current: ServerSort,
    compact: Boolean,
    onCompact: (Boolean) -> Unit,
    grouping: String,
    onGrouping: () -> Unit,
    onChoose: (ServerSort) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }) {
        Icon(ZapretIcons.More, contentDescription = "Сортировка и вид")
    }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        ServerSort.entries.forEach { sort ->
            DropdownMenuItem(
                text = { Text(sort.label) },
                onClick = {
                    open = false
                    onChoose(sort)
                },
                trailingIcon = {
                    if (sort == current) Icon(ZapretIcons.Ok, contentDescription = "выбрано")
                },
                modifier = Modifier.testTag(
                    if (sort == ServerSort.Fastest) "servers-sort-fastest" else "servers-sort-${sort.name}",
                ),
            )
        }
        HorizontalDivider()
        DropdownMenuItem(
            text = { Text("Группировка: ${ServerGrouping.title(grouping)}") },
            onClick = {
                open = false
                onGrouping()
            },
            modifier = Modifier.testTag("servers-grouping-open"),
        )
        DropdownMenuItem(
            text = { Text("Компактные строки") },
            onClick = {
                open = false
                onCompact(!compact)
            },
            trailingIcon = {
                if (compact) Icon(ZapretIcons.Ok, contentDescription = "включено")
            },
            modifier = Modifier.testTag("servers-compact-toggle"),
        )
    }
}

@Composable
private fun ServersBody(
    content: ServersUi.Content,
    order: List<String>,
    sort: ServerSort,
    filter: ServerFilter,
    onFilter: (ServerFilter) -> Unit,
    actions: ServersScreenActions,
    scrollToTop: Int,
    compact: Boolean,
    grouping: String,
) {
    val levels = remember(grouping) { ServerGrouping.levels(grouping) }
    var toggled by rememberSaveable(stateSaver = StringSetSaver) { mutableStateOf(emptySet<String>()) }
    var sections by rememberSaveable(stateSaver = SectionStateSaver) { mutableStateOf(SectionState()) }
    val pinned = rememberPinnedTags(content.groups)
    val chips = remember(content.groups) { serverChips(content.groups) }
    val model = remember(content.groups, content.header, filter, order, toggled, sections, sort, pinned, levels) {
        buildServerList(
            // Owner 2026-12-19: subscriptions are not mixed into the server list; their line (traffic, paid-until, ⟳) lives on «Подписки».
            content.groups, null, filter, order, toggled,
            sections = sections, sort = sort, pinnedTags = pinned, grouping = levels,
        )
    }
    val currentFilter by rememberUpdatedState(filter)
    val tools = remember(model.showTools, chips, filter) {
        if (model.showTools) {
            ServerTools(
                filter = filter,
                chips = chips,
                onQuery = null,
                onChip = { onFilter(currentFilter.copy(chip = it)) },
                onReset = { onFilter(ServerFilter()) },
                favoritesHint = chips.primary.none { it.chip == ServerChip.Favorites },
            )
        } else {
            null
        }
    }
    val listActions = remember(actions) {
        ServerListActions(
            onSelect = actions.onSelect,
            onMeasure = actions.onMeasure,
            onStopMeasure = actions.onStopMeasure,
            onMeasureSpeed = actions.onMeasureSpeed,
            onToggleGroup = { tag -> toggled = if (tag in toggled) toggled - tag else toggled + tag },
            onToggleSection = { key, expand -> sections = sections.with(key, expand) },
            onChangeProfile = actions.onOpenProfiles,
            onRefreshProfile = { actions.onRefreshProfile(content.profileId) },
            onOpenUrl = actions.onOpenUrl,
            onFavorite = actions.onFavorite,
            onMore = actions.onMore,
        )
    }
    val listState = rememberLazyListState()
    // Первый показ: прокрутка к выбранному серверу без анимации.
    var scrolled by rememberSaveable { mutableStateOf(false) }
    val selectedIndex by rememberUpdatedState(model.selectedIndex)
    LaunchedEffect(Unit) {
        if (!scrolled) {
            scrolled = true
            val index = selectedIndex
            if (index > SCROLL_MIN_INDEX) listState.scrollToItem(index - 1)
        }
    }
    // Поиск/фильтр сменился: результаты показываем с самого верха.
    var seenFilter by remember { mutableStateOf(filter) }
    LaunchedEffect(filter) {
        if (filter != seenFilter) {
            seenFilter = filter
            listState.scrollToItem(0)
        }
    }
    val scope = rememberCoroutineScope()
    // Повторное нажатие на вкладку «Серверы» — наверх (первое значение — уже бывшие нажатия).
    var seenScrollToTop by rememberSaveable { mutableStateOf(scrollToTop) }
    LaunchedEffect(scrollToTop) {
        if (scrollToTop != seenScrollToTop) {
            seenScrollToTop = scrollToTop
            listState.animateScrollToItem(0)
        }
    }
    val farDown by remember { derivedStateOf { listState.firstVisibleItemIndex >= TOP_BUTTON_INDEX } }
    Box(modifier = Modifier.fillMaxSize()) {
        ServerList(
            model = model,
            actions = listActions,
            tools = tools,
            listState = listState,
            modifier = Modifier.fillMaxSize(),
            compact = compact,
        )
        if (farDown) {
            SmallFloatingActionButton(
                onClick = { scope.launch { listState.scrollToItem(0) } },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(Spacing.l)
                    .testTag("servers-scroll-top"),
            ) {
                Icon(ZapretIcons.ExpandLess, contentDescription = "Наверх")
            }
        }
    }
}

private const val MAX_QUERY = 80

/** Выбранная строка в первых экранах списка не требует прокрутки. */
private const val SCROLL_MIN_INDEX = 6

/**
 * «Наверх» появляется, когда список прокручен дальше этой позиции: шапка профиля,
 * чипы и первая карточка уже за краем экрана. Раньше было 10 — в списке из свёрнутых
 * стран до кнопки часто не доходило вовсе.
 */
private const val TOP_BUTTON_INDEX = 4
