package io.github.zapretkvn.android.ui.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** The modules of a QR code, row by row, without the empty margin. */
@Immutable
class QrMatrix(val size: Int, private val dark: BooleanArray) {
    init { require(size > 0 && dark.size == size * size) }
    fun isDark(x: Int, y: Int): Boolean = dark[y * size + x]
}

/** A code for the camera of another phone. Black on white in both themes, with the margin of four modules: cameras do not read the reverse. */
@Composable
fun QrPicture(matrix: QrMatrix, description: String, modifier: Modifier = Modifier) {
    Canvas(modifier.widthIn(max = 260.dp).fillMaxWidth().aspectRatio(1f).background(Color.White).semantics { contentDescription = description }) {
        val module = size.width / (matrix.size + 2 * QUIET_ZONE)
        for (y in 0 until matrix.size) {
            var x = 0
            while (x < matrix.size) {
                if (!matrix.isDark(x, y)) { x++; continue }
                val from = x
                while (x < matrix.size && matrix.isDark(x, y)) x++
                // One rectangle a run and a hair of overlap: neighbours drawn one by one show light seams.
                drawRect(Color.Black, Offset((from + QUIET_ZONE) * module, (y + QUIET_ZONE) * module), Size((x - from) * module, module + 0.5f))
            }
        }
    }
}

private const val QUIET_ZONE = 4
