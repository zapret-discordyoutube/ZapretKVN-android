package io.github.zapretkvn.android.ui.servers

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.zapretkvn.core.designsystem.Spacing
import io.github.zapretkvn.core.designsystem.ZapretIcons

/**
 * The sheet behind the subscription switcher of the Servers tab (owner 2026-12-13): every profile with a radio mark — a tap makes it
 * active and closes the sheet — a pencil that opens its edit window, and «Добавить подписку» at the bottom. Replaces the «Профили» screen.
 */
@Composable
fun SubscriptionsSheet(
    sections: List<ProfileSectionUi>,
    busy: Boolean,
    onSelect: (id: String) -> Unit,
    onEdit: (ProfileCardUi) -> Unit,
    onAdd: () -> Unit,
) {
    Column(modifier = Modifier.navigationBarsPadding().testTag("subscriptions-sheet")) {
        Text(
            "Подписки",
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(horizontal = Spacing.screen, vertical = Spacing.s),
        )
        LazyColumn(contentPadding = PaddingValues(bottom = Spacing.s)) {
            sections.forEach { section ->
                if (sections.size > 1) {
                    item(key = "title-${section.title}") {
                        Text(
                            section.title,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = Spacing.screen, vertical = Spacing.xs),
                        )
                    }
                }
                items(section.cards, key = { it.id }) { card ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !busy, role = Role.RadioButton, onClickLabel = "Выбрать") { onSelect(card.id) }
                            .padding(start = Spacing.s, end = Spacing.xs, top = Spacing.xs, bottom = Spacing.xs)
                            .testTag("subscriptions-row-${card.id}"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = card.active, onClick = null, modifier = Modifier.padding(Spacing.m).clearAndSetSemantics {})
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(card.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(
                                listOfNotNull(card.counts, card.meta).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(onClick = { onEdit(card) }, enabled = !busy, modifier = Modifier.testTag("subscriptions-edit-${card.id}")) {
                            Icon(ZapretIcons.Edit, contentDescription = "Изменить ${card.name}")
                        }
                    }
                }
            }
        }
        HorizontalDivider()
        TextButton(
            onClick = onAdd,
            enabled = !busy,
            modifier = Modifier.padding(horizontal = Spacing.s, vertical = Spacing.xs).testTag("subscriptions-add"),
        ) {
            Icon(ZapretIcons.Add, contentDescription = null)
            Text("Добавить подписку", modifier = Modifier.padding(start = Spacing.s))
        }
    }
}
