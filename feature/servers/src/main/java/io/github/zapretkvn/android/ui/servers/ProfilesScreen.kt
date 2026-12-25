package io.github.zapretkvn.android.ui.servers

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.zapretkvn.core.designsystem.EmptyState
import io.github.zapretkvn.core.designsystem.FlagSmall
import io.github.zapretkvn.core.designsystem.SectionHeader
import io.github.zapretkvn.core.designsystem.Spacing
import io.github.zapretkvn.core.designsystem.ZapretCard
import io.github.zapretkvn.core.designsystem.ZapretIcons

/** Действия меню ⋮ на карточке профиля. */
class ProfileActions(
    val onSelect: (id: String) -> Unit,
    val onServers: (id: String) -> Unit,
    val onRefresh: (id: String) -> Unit,
    val onRename: (ProfileCardUi) -> Unit,
    val onSubscriptionSettings: (id: String) -> Unit,
    val onRawJson: (id: String) -> Unit,
    val onDelete: (ProfileCardUi) -> Unit,
    /** The ⟳ on a card: refresh and apply at once (the menu item «Обновить (без кэша)» shows the preview first). */
    val onRefreshNow: (id: String) -> Unit = onRefresh,
    /** The provider's support or web page from the subscription line. */
    val onOpenUrl: (String) -> Unit = {},
    /** «Продлить» of an ended subscription: the bot, or the cabinet without Telegram; the caller then looks by itself whether it was paid. */
    val onRenew: (id: String, renew: RenewUi) -> Unit = { _, _ -> },
)

/**
 * The «Подписки» tab (owner 2026-12-19: subscriptions got a tab of their own, not mixed with the servers): sections of cards, the
 * active one marked; each subscription shows what its provider said (traffic, paid-until, notice, support) and refreshes in one tap.
 * The empty state offers the same four sources.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ProfilesScreen(
    sections: List<ProfileSectionUi>,
    busy: Boolean,
    importer: ProfileImporter,
    actions: ProfileActions,
    contentPadding: PaddingValues,
    /** The provider line of each profile by id (only subscriptions whose provider sent something). */
    providers: Map<String, ProviderLineUi> = emptyMap(),
) {
    Column(modifier = Modifier.fillMaxSize().padding(contentPadding)) {
        if (busy) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = "Операция с профилем выполняется" },
            )
        }
        if (sections.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .testTag("profiles-empty"),
            ) {
                EmptyState(
                    title = "Подписок пока нет",
                    body = "Добавьте подписку, файл или ссылку. Её серверы появятся на вкладке «Серверы».",
                    icon = ZapretIcons.Servers,
                ) {
                    ImportSourceButtons(importer, enabled = !busy)
                }
            }
            return@Column
        }
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .testTag("profiles-list"),
            // Снизу запас под «Добавить», чтобы он не закрывал последнюю карточку.
            contentPadding = PaddingValues(
                start = Spacing.screen,
                end = Spacing.screen,
                top = Spacing.xs,
                bottom = FAB_CLEARANCE,
            ),
            verticalArrangement = Arrangement.spacedBy(Spacing.cardGap),
        ) {
            sections.forEach { section ->
                // One section only: its title would repeat the tab's («Подписки» under «Подписки»).
                if (sections.size > 1) {
                    stickyHeader(key = "section-${section.title}", contentType = "section") {
                        Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
                            SectionHeader(section.title)
                        }
                    }
                }
                items(section.cards, key = { it.id }, contentType = { "profile" }) { card ->
                    ProfileCard(card, busy, actions, providers[card.id])
                }
            }
        }
    }
}

private val FAB_CLEARANCE = 88.dp

@Composable
private fun ProfileCard(card: ProfileCardUi, busy: Boolean, actions: ProfileActions, provider: ProviderLineUi?) {
    ZapretCard(
        modifier = Modifier.semantics {
            contentDescription = card.a11y
            stateDescription = if (card.active) "активный" else "не выбран"
        },
        onClick = { if (!busy) actions.onSelect(card.id) },
        contentPadding = PaddingValues(start = Spacing.s, top = Spacing.xs, bottom = Spacing.xs, end = Spacing.xs),
        verticalSpacing = 0.dp,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Радио-отметка только показывает активный профиль; нажатие обрабатывает карточка.
            RadioButton(selected = card.active, onClick = null, modifier = Modifier.padding(Spacing.m).clearAndSetSemantics {})
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Text(card.name, style = MaterialTheme.typography.titleSmall)
                card.counts?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium)
                }
                card.flags?.let { flags -> FlagStrip(flags, card.extraFlags, size = FlagSmall) }
                Text(
                    card.meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (provider?.renew != null) {
                    Text(
                        "Подписка закончилась",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("subscriptions-ended-${card.id}"),
                    )
                    Text("Серверы и избранное сохранены. После оплаты всё вернётся само.", style = MaterialTheme.typography.bodySmall)
                }
                provider?.let { ProviderBlock(it, actions.onOpenUrl) }
            }
            ProfileMenu(card, busy, actions)
        }
        // Labelled buttons under the text, not icons beside it: three icons squeezed the name and the date into a narrow column.
        val support = provider?.supportUrl
        if (support != null || card.refreshable || provider?.renew != null) {
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(start = RADIO_COLUMN, top = if (provider?.renew != null) Spacing.xs else 0.dp),
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                provider?.renew?.let { renew ->
                    Button(onClick = { actions.onRenew(card.id, renew) }, modifier = Modifier.padding(start = 12.dp).testTag("subscriptions-renew-${card.id}")) { Text("Продлить") }
                }
                if (card.refreshable) {
                    TextButton(onClick = { actions.onRefreshNow(card.id) }, enabled = !busy, modifier = Modifier.testTag("subscriptions-refresh-${card.id}")) {
                        Icon(ZapretIcons.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text("Обновить", modifier = Modifier.padding(start = Spacing.xs))
                    }
                }
                support?.let { url ->
                    TextButton(onClick = { actions.onOpenUrl(url) }, modifier = Modifier.testTag("subscriptions-support-${card.id}")) {
                        Icon(ZapretIcons.Chat, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text("Поддержка", modifier = Modifier.padding(start = Spacing.xs))
                    }
                }
            }
        }
    }
}

/** The radio mark (24 dp + 12 dp each side) less a text button's own 12 dp: the button icons line up with the card's text. */
private val RADIO_COLUMN = 36.dp

@Composable
private fun ProfileMenu(card: ProfileCardUi, busy: Boolean, actions: ProfileActions) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(ZapretIcons.More, contentDescription = "Действия с профилем ${card.name}")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (card.hasServers) {
                MenuItem("Серверы", !busy) { open = false; actions.onServers(card.id) }
            }
            if (card.refreshable) {
                MenuItem("Обновить (без кэша)", !busy) { open = false; actions.onRefresh(card.id) }
            }
            MenuItem("Переименовать", !busy) { open = false; actions.onRename(card) }
            if (card.refreshable) {
                MenuItem("Настройки подписки", !busy) { open = false; actions.onSubscriptionSettings(card.id) }
            }
            HorizontalDivider()
            MenuItem("Исходный JSON", !busy) { open = false; actions.onRawJson(card.id) }
            MenuItem("Удалить", !busy, danger = true) { open = false; actions.onDelete(card) }
        }
    }
}

@Composable
private fun MenuItem(text: String, enabled: Boolean, danger: Boolean = false, onClick: () -> Unit) {
    DropdownMenuItem(
        text = {
            Text(text, color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        },
        enabled = enabled,
        onClick = onClick,
    )
}
