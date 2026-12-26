package io.github.zapretkvn.android.ui.servers

import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.zapretkvn.core.designsystem.FlagBadge
import io.github.zapretkvn.core.designsystem.Monogram
import io.github.zapretkvn.core.designsystem.Spacing
import io.github.zapretkvn.core.designsystem.Tone
import io.github.zapretkvn.core.designsystem.ZapretIcons
import io.github.zapretkvn.core.designsystem.toneColor

/**
 * Одна строка сервера на все места: вкладка «Серверы», быстрый выбор на Главной.
 *
 * Компактная: флаг 28 dp, название (переносится, без «…»), под ним мелко протокол
 * (и адрес, только если пользователь отключил скрытие адресов), справа задержка:
 * число и маленькое слово цветом тона. Высота одиночной строки ~56 dp.
 * Выбранный сервер: тональный фон и галочка на флаге.
 * [onClick] == null — строка справочная (группа выбирается автоматически).
 * [onFavorite] — долгое нажатие добавляет в избранное или убирает (звёздочка у имени);
 * для TalkBack то же самое — отдельным действием строки.
 *
 * [compact] — одна строка до ~44 dp: название в одну строку (с «…»), метка вроде «★ Лучший»
 * рядом с ним, справа только задержка. Протокол и адрес не показываются; озвучка для
 * TalkBack ([ServerRowUi.a11y]) остаётся полной.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun ServerRow(
    row: ServerRowUi,
    position: RowPosition,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onFavorite: (() -> Unit)? = null,
    compact: Boolean = false,
    /** «⋮»: what the service says about the line and «Сообщить о проблеме»; null = no button. */
    onMore: (() -> Unit)? = null,
) {
    val shape = cardShape(position)
    val container = if (row.selected) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val favoriteLabel = if (row.favorite) "Убрать из избранного" else "В избранное"
    val semanticsModifier = Modifier.semantics(mergeDescendants = true) {
        contentDescription = row.a11y
        if (row.selected) stateDescription = "выбран"
        if (onFavorite != null) {
            customActions = listOf(CustomAccessibilityAction(favoriteLabel) { onFavorite(); true })
        }
    }
    val haptics = LocalHapticFeedback.current
    val clickModifier = when {
        onFavorite != null -> Modifier
            .semantics { selected = row.selected }
            .combinedClickable(
                role = Role.RadioButton,
                onClickLabel = if (onClick != null) "Выбрать" else null,
                onLongClickLabel = favoriteLabel,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onFavorite()
                },
                onClick = onClick ?: {},
            )
        onClick != null -> Modifier.selectable(selected = row.selected, role = Role.RadioButton, onClick = onClick)
        else -> Modifier
    }
    val wide = LocalDensity.current.fontScale > WIDE_FONT_SCALE

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(container)
            .then(clickModifier)
            .then(semanticsModifier),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = if (compact) COMPACT_ROW_MIN_HEIGHT else ROW_MIN_HEIGHT)
                .padding(
                    start = Spacing.l,
                    end = if (onMore != null) Spacing.xs else Spacing.l,
                    top = if (compact) Spacing.xs else Spacing.s,
                    bottom = if (compact) Spacing.xs else Spacing.s,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.m),
        ) {
            Leading(row)
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (row.favorite) {
                        Icon(
                            ZapretIcons.Star,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .padding(end = Spacing.xs)
                                .size(14.dp)
                                .testTag("server-favorite-star"),
                        )
                    }
                    Text(
                        row.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = if (row.selected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = if (compact) 1 else 3,
                        overflow = if (compact) TextOverflow.Ellipsis else TextOverflow.Clip,
                        modifier = if (compact) Modifier.weight(1f, fill = false) else Modifier,
                    )
                    if (compact) {
                        row.badge?.let {
                            Text(
                                it,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                modifier = Modifier.padding(start = Spacing.s),
                            )
                        }
                    }
                }
                row.note?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("server-line-note"),
                    )
                }
                if (!compact) FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Spacing.s),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        row.kind,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    row.endpoint?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    row.speedText?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (row.speedBps != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = if (row.speedBps != null) FontWeight.SemiBold else FontWeight.Normal,
                            modifier = Modifier.testTag("server-speed"),
                        )
                    }
                    row.badge?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    if (wide) LatencyInline(row.latency)
                }
                // The latency word ("не проверен", "не отвечал 11 д назад · ответил 15 д назад") is a line of its own under the name and address:
                // beside them on the right a long word took the whole width and squeezed the name into a one-letter column (owner 2026-12-13).
                // The service's marks stand beside our own word: both are short, and a row does not grow while there is room for them.
                if (!compact) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s), itemVerticalAlignment = Alignment.CenterVertically) {
                        if (!wide) LatencyWord(row.latency)
                        row.service?.marks?.forEach { ServiceMark(it.word, it.tone) }
                        row.service?.leaving?.let { ServiceMark(it.text, Tone.Warning, ZapretIcons.Hourglass) }
                    }
                }
            }
            // One line has room for the worst trouble only; all of them are behind «⋮».
            if (compact) row.service?.let { note ->
                val worst = note.marks.firstOrNull()
                if (worst != null) ServiceMark(worst.word, worst.tone) else note.leaving?.let { ServiceMark(it.word, Tone.Warning, ZapretIcons.Hourglass) }
            }
            if (compact) LatencyCompact(row.latency) else if (!wide) LatencyNumber(row.latency)
            if (onMore != null) {
                IconButton(onClick = onMore, modifier = Modifier.size(MORE_SIZE).testTag("server-more")) {
                    Icon(
                        ZapretIcons.More,
                        contentDescription = "Состояние сервера и жалоба: ${row.title}",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
        if (position == RowPosition.First || position == RowPosition.Middle) RowDivider()
    }
}

private const val WIDE_FONT_SCALE = 1.5f
private val ROW_MIN_HEIGHT = 56.dp
private val COMPACT_ROW_MIN_HEIGHT = 44.dp
private val MORE_SIZE = 40.dp

/** One trouble the service names, with its own word: colour alone says nothing to many people. */
@Composable
private fun ServiceMark(word: String, tone: Tone, icon: ImageVector = ZapretIcons.Warning) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier.testTag("server-mark"),
    ) {
        Icon(icon, contentDescription = null, tint = toneColor(tone), modifier = Modifier.size(12.dp))
        Text(word, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = toneColor(tone), maxLines = 1)
    }
}

/** Скругления карточки по положению строки; соседние строки склеиваются в одну карточку. */
@Composable
fun cardShape(position: RowPosition): CornerBasedShape {
    val base = MaterialTheme.shapes.large
    val zero = CornerSize(0.dp)
    return when (position) {
        RowPosition.Only -> base
        RowPosition.First -> base.copy(bottomStart = zero, bottomEnd = zero)
        RowPosition.Middle -> base.copy(topStart = zero, topEnd = zero, bottomStart = zero, bottomEnd = zero)
        RowPosition.Last -> base.copy(topStart = zero, topEnd = zero)
    }
}

@Composable
private fun Leading(row: ServerRowUi) {
    Box(modifier = Modifier.size(LEADING_SIZE), contentAlignment = Alignment.Center) {
        if (row.flag != null) {
            FlagBadge(row.flag, size = LEADING_SIZE)
        } else {
            Monogram(row.monogram, Modifier.size(26.dp))
        }
        if (row.selected) {
            Icon(
                ZapretIcons.Ok,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(14.dp)
                    .background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
            )
        }
    }
}

private val LEADING_SIZE = 28.dp

/** The latency number on the right (tone colour); nothing while the server was never measured. Always short, so it never squeezes the name. */
@Composable
private fun LatencyNumber(latency: LatencyDisplay) {
    if (latency.value == DASH && !latency.failed) return
    Text(
        latency.value,
        style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
        color = if (latency.value == DASH) MaterialTheme.colorScheme.onSurfaceVariant else toneColor(latency.tone),
        textAlign = TextAlign.End,
        maxLines = 1,
    )
}

/** The latency word under the name and address, in the same tone as the number; wraps within the text column. */
@Composable
private fun LatencyWord(latency: LatencyDisplay) {
    Text(
        latency.word,
        style = MaterialTheme.typography.labelSmall,
        color = if (latency.tone == Tone.Neutral) MaterialTheme.colorScheme.onSurfaceVariant else toneColor(latency.tone),
    )
}

/**
 * Задержка компактной строки: одно число цветом тона; пока замера нет или он не удался,
 * вместо числа короткое слово. Слово для озвучки уже есть в [ServerRowUi.a11y].
 */
@Composable
private fun LatencyCompact(latency: LatencyDisplay) {
    val color = if (latency.tone == Tone.Neutral) MaterialTheme.colorScheme.onSurfaceVariant else toneColor(latency.tone)
    if (latency.value == DASH) {
        Text(latency.brief, style = MaterialTheme.typography.labelSmall, color = color, textAlign = TextAlign.End, maxLines = 1)
    } else {
        Text(
            latency.value,
            style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
            color = color,
            textAlign = TextAlign.End,
            maxLines = 1,
        )
    }
}

/** Задержка в одну строку для крупного шрифта: число и слово рядом с протоколом. */
@Composable
private fun LatencyInline(latency: LatencyDisplay) {
    val text = if (latency.value == DASH) latency.word else "${latency.value} · ${latency.word}"
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = if (latency.tone == io.github.zapretkvn.core.designsystem.Tone.Neutral) {
            MaterialTheme.colorScheme.onSurfaceVariant
        } else {
            toneColor(latency.tone)
        },
    )
}

/**
 * Заголовок секции «страна»: флаг, название, «8 серверов · лучший 84 мс» и шеврон.
 * Развёрнутая секция — верх общей карточки со строками под ней.
 */
@Composable
fun SectionRow(
    item: ServerListItem.Section,
    onToggle: (key: String, expand: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    /** Проверить только серверы этой секции (страны или избранных); null — кнопки нет. */
    onMeasure: (() -> Unit)? = null,
) {
    val section = item.section
    val shape = cardShape(if (item.expanded) RowPosition.First else RowPosition.Only)
    Column(
        modifier = modifier
            .padding(top = Spacing.s)
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .clickable(onClickLabel = if (item.expanded) "Свернуть" else "Развернуть", role = Role.Button) {
                onToggle(section.key, !item.expanded)
            }
            .semantics(mergeDescendants = true) {
                contentDescription = "${section.title}, ${item.meta}"
                stateDescription = if (item.expanded) "развёрнуто" else "свёрнуто"
            }
            .testTag("server-section-${section.code ?: if (section.favorites) "favorites" else "other"}"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = ROW_MIN_HEIGHT)
                .padding(start = Spacing.l, end = Spacing.s, top = Spacing.xs, bottom = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.m),
        ) {
            if (section.favorites) {
                Icon(
                    ZapretIcons.Star,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(LEADING_SIZE).padding(2.dp),
                )
            } else if (section.flag != null) {
                FlagBadge(section.flag, size = LEADING_SIZE)
            } else {
                Icon(
                    ZapretIcons.Globe,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(LEADING_SIZE).padding(2.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(section.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    item.meta,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (onMeasure != null) {
                // Проверка одной страны: только её серверы, по 4 сразу.
                IconButton(
                    onClick = onMeasure,
                    enabled = !item.measuring,
                    modifier = Modifier.testTag("server-section-measure-${section.code ?: if (section.favorites) "favorites" else "other"}"),
                ) {
                    Icon(
                        ZapretIcons.Bolt,
                        contentDescription = "Проверить: ${section.title}",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Icon(
                if (item.expanded) ZapretIcons.ExpandLess else ZapretIcons.ExpandMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(Spacing.s),
            )
        }
        if (item.expanded) RowDivider()
    }
}

/** Тонкий разделитель между строками одной карточки (между строками с общим фоном). */
@Composable
fun RowDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = Spacing.l),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
    )
}
