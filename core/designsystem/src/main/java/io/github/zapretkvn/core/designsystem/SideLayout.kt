package io.github.zapretkvn.core.designsystem

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * When a text and something beside it may share one line. Plain numbers, no Compose, so the rule has unit tests.
 *
 * A Row measures the child WITHOUT a weight first and gives the text only what is left: a long phrase on the right («не отвечал
 * 1 д назад · было 144 мс») turned the server name into a column of single letters (owner 2026-12-13 in the list, 2026-12-22 on Home).
 * Here the text is asked first.
 */
object SideRule {
    /** The least part of the width the text keeps when it does not fit in one line anyway. */
    const val MIN_TEXT_SHARE = 0.55f

    /**
     * @param textMin the widest single word of the text: with less room the word breaks in the middle
     * @param textMax the text in one line
     * @param side the width of what stands beside the text
     */
    fun fits(width: Int, gap: Int, textMin: Int, textMax: Int, side: Int): Boolean {
        if (side <= 0) return true
        val left = width - gap - side
        return left >= textMax || (left >= textMin && left >= width * MIN_TEXT_SHARE)
    }

    /** How many equal tiles fit in a line so that no tile breaks a word: from all of them down to one. */
    fun columns(width: Int, gap: Int, tileMins: List<Int>): Int {
        val widest = tileMins.maxOrNull() ?: return 1
        return (tileMins.size downTo 2).firstOrNull { (width - gap * (it - 1)) / it >= widest } ?: 1
    }
}

/**
 * Text with something of a VARIABLE width beside it: a phrase, a badge, a button. They share a line while the text keeps enough room
 * ([SideRule]); otherwise [side] goes under the text. Takes the whole width it is given.
 *
 * Use it instead of `Row { Text(Modifier.weight(1f)); … }` whenever the right part is a text or a button. A plain Row stays right for
 * things of a constant size (icon, switch, check box).
 */
@Composable
fun TextWithSide(
    modifier: Modifier = Modifier,
    gap: Dp = Spacing.m,
    lineGap: Dp = Spacing.xs,
    verticalAlignment: Alignment.Vertical = Alignment.CenterVertically,
    side: @Composable RowScope.() -> Unit,
    text: @Composable ColumnScope.() -> Unit,
) {
    Layout(
        content = {
            Column(content = text)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.s),
                content = side,
            )
        },
        modifier = modifier,
        measurePolicy = TextWithSidePolicy(gap, lineGap, verticalAlignment),
    )
}

private data class TextWithSidePolicy(
    private val gap: Dp,
    private val lineGap: Dp,
    private val alignment: Alignment.Vertical,
) : MeasurePolicy {
    override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
        val (text, side) = measurables
        val gapPx = gap.roundToPx()
        val sideWidth = side.maxIntrinsicWidth(Constraints.Infinity)
        val width = if (constraints.hasBoundedWidth) {
            constraints.maxWidth
        } else {
            maxOf(constraints.minWidth, text.maxIntrinsicWidth(Constraints.Infinity) + if (sideWidth > 0) gapPx + sideWidth else 0)
        }
        val loose = Constraints(maxWidth = width)
        if (fits(text, sideWidth, width, gapPx)) {
            val sidePlaceable = side.measure(loose)
            val taken = if (sidePlaceable.width > 0) gapPx + sidePlaceable.width else 0
            val textPlaceable = text.measure(Constraints(maxWidth = (width - taken).coerceAtLeast(0)))
            val height = maxOf(textPlaceable.height, sidePlaceable.height, constraints.minHeight)
            return layout(width, height) {
                textPlaceable.placeRelative(0, alignment.align(textPlaceable.height, height))
                sidePlaceable.placeRelative(width - sidePlaceable.width, alignment.align(sidePlaceable.height, height))
            }
        }
        val textPlaceable = text.measure(loose)
        val sidePlaceable = side.measure(loose)
        val sideTop = textPlaceable.height + lineGap.roundToPx()
        return layout(width, maxOf(sideTop + sidePlaceable.height, constraints.minHeight)) {
            textPlaceable.placeRelative(0, 0)
            sidePlaceable.placeRelative(0, sideTop)
        }
    }

    private fun fits(text: IntrinsicMeasurable, sideWidth: Int, width: Int, gapPx: Int) = SideRule.fits(
        width = width,
        gap = gapPx,
        textMin = text.minIntrinsicWidth(Constraints.Infinity),
        textMax = text.maxIntrinsicWidth(Constraints.Infinity),
        side = sideWidth,
    )

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int =
        measurables.maxOf { it.minIntrinsicWidth(height) }

    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int {
        val (text, side) = measurables
        val sideWidth = side.maxIntrinsicWidth(height)
        return text.maxIntrinsicWidth(height) + if (sideWidth > 0) gap.roundToPx() + sideWidth else 0
    }

    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
        heightAt(measurables, width) { room -> minIntrinsicHeight(room) }

    override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
        heightAt(measurables, width) { room -> maxIntrinsicHeight(room) }

    private fun IntrinsicMeasureScope.heightAt(
        measurables: List<IntrinsicMeasurable>,
        width: Int,
        heightOf: IntrinsicMeasurable.(Int) -> Int,
    ): Int {
        val (text, side) = measurables
        val gapPx = gap.roundToPx()
        val sideWidth = side.maxIntrinsicWidth(Constraints.Infinity)
        if (width == Constraints.Infinity || fits(text, sideWidth, width, gapPx)) {
            val room = if (width == Constraints.Infinity) width else (width - if (sideWidth > 0) gapPx + sideWidth else 0).coerceAtLeast(0)
            return maxOf(text.heightOf(room), side.heightOf(sideWidth))
        }
        return text.heightOf(width) + lineGap.roundToPx() + side.heightOf(width)
    }
}

/**
 * Columns of a grid of short captions: up to [max], fewer when a caption that needs [caption] at the normal font would not fit in one
 * (a narrow phone, a large system font). The columns always fill the whole width.
 *
 * The font scale is read off a caption-sized text: since Android 14 it is not linear, and a width given in sp («98.sp») hardly grows.
 */
class CaptionCells(private val max: Int, private val caption: Dp) : GridCells {
    override fun Density.calculateCrossAxisCellSizes(availableSize: Int, spacing: Int): List<Int> {
        val scale = CAPTION_SP.sp.toPx() / CAPTION_SP.dp.toPx()
        val columns = SideRule.columns(availableSize, spacing, List(max) { (caption.toPx() * scale).toInt() })
        val room = availableSize - spacing * (columns - 1)
        return List(columns) { room / columns + if (it < room % columns) 1 else 0 }
    }

    override fun equals(other: Any?): Boolean = other is CaptionCells && other.max == max && other.caption == caption

    override fun hashCode(): Int = 31 * max + caption.hashCode()

    private companion object {
        const val CAPTION_SP = 14
    }
}

/**
 * Tiles of equal width and, within a line, of equal height. As many in a line as fit without breaking a word in any of them; the rest go
 * to the next line, and every line fills the whole width (no empty strip at the side).
 */
@Composable
fun EqualTiles(modifier: Modifier = Modifier, gap: Dp = Spacing.s, content: @Composable () -> Unit) {
    Layout(content = content, modifier = modifier) { tiles, constraints ->
        if (tiles.isEmpty()) return@Layout layout(constraints.minWidth, constraints.minHeight) {}
        val gapPx = gap.roundToPx()
        val width = constraints.maxWidth
        val columns = SideRule.columns(width, gapPx, tiles.map { it.minIntrinsicWidth(Constraints.Infinity) })
        val lines = tiles.chunked(columns).map { line ->
            val room = width - gapPx * (line.size - 1)
            // the pixels left over by the division go to the first tiles: the line ends exactly at the right edge
            val widths = line.indices.map { room / line.size + if (it < room % line.size) 1 else 0 }
            val height = line.indices.maxOf { line[it].maxIntrinsicHeight(widths[it]) }
            line.mapIndexed { index, tile -> tile.measure(Constraints(minWidth = widths[index], maxWidth = widths[index], minHeight = height)) }
        }
        val heights = lines.map { line -> line.maxOf { it.height } }
        layout(width, heights.sum() + gapPx * (lines.size - 1)) {
            var y = 0
            lines.forEachIndexed { index, line ->
                var x = 0
                line.forEach { tile ->
                    tile.placeRelative(x, y)
                    x += tile.width + gapPx
                }
                y += heights[index] + gapPx
            }
        }
    }
}
