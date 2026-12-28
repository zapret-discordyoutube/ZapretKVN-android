package io.github.zapretkvn.android.ui

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.MainActivity
import io.github.zapretkvn.android.ui.servers.ComplaintChoiceUi
import io.github.zapretkvn.android.ui.servers.ComplaintProgressUi
import io.github.zapretkvn.android.ui.servers.LatencyDisplay
import io.github.zapretkvn.android.ui.servers.LatencyIcon
import io.github.zapretkvn.android.ui.servers.RowPosition
import io.github.zapretkvn.android.ui.servers.ServerLineSheet
import io.github.zapretkvn.android.ui.servers.ServerRow
import io.github.zapretkvn.android.ui.servers.ServerRowUi
import io.github.zapretkvn.android.ui.servers.ServiceLeavingUi
import io.github.zapretkvn.android.ui.servers.ServiceMarkUi
import io.github.zapretkvn.android.ui.servers.ServiceNoteUi
import io.github.zapretkvn.android.ui.servers.serverRowUi
import io.github.zapretkvn.clientreports.ComplaintProblem
import io.github.zapretkvn.clientreports.ComplaintResource
import io.github.zapretkvn.clientreports.LineMark
import io.github.zapretkvn.core.designsystem.Tone
import io.github.zapretkvn.core.designsystem.ZapretTheme
import java.io.File
import java.io.FileInputStream
import org.junit.Assume
import org.junit.Rule
import org.junit.Test

/**
 * Pictures of the marks in the server list and of the sheet «Сообщить о проблеме» (workspace rule: every changed picture is looked at).
 * The names are those of real lines pushed to `/data/local/tmp/kvn-shots-names` (names only); the marks are put here, the service gives them later.
 * Opt-in: `-e kvnShots 1`; pictures in the app's external files `shots/`.
 */
class LineMarksShotsInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val pings = listOf(48, 63, 71, 96, 118, 204, 57)
    private fun note(vararg marks: LineMark) =
        ServiceNoteUi(marks.map { ServiceMarkUi(it.word, it.known, if (it.code == LineMark.Down.code) Tone.Bad else Tone.Warning) }, "3 мин назад")

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun rowsAndSheet() {
        Assume.assumeTrue("opt-in: -e kvnShots 1", InstrumentationRegistry.getArguments().getString("kvnShots") == "1")
        val names = shell("cat /data/local/tmp/kvn-shots-names").lines().map(String::trim).filter(String::isNotEmpty).distinct().take(pings.size)
        Assume.assumeTrue("real lines on the device", names.size >= 5)
        val dated = ServiceLeavingUi("Скоро уйдёт", "29.12")
        val notes = listOf(
            note(), note(LineMark.Loses).copy(leaving = dated), note().copy(leaving = dated), note(LineMark.Down), note(LineMark.Slow, LineMark.Loses).copy(leaving = dated),
            note().copy(known = false, leaving = ServiceLeavingUi("Скоро уйдёт", null)), note(),
        )
        val rows: List<ServerRowUi> = names.mapIndexed { i, name ->
            serverRowUi(
                "g", name, "vless", null, true,
                LatencyDisplay("${pings[i]} мс", if (pings[i] < 90) "быстро" else "нормально", if (pings[i] < 90) Tone.Good else Tone.Warning, LatencyIcon.Ok, pings[i], null),
                selected = i == 0,
            ).copy(ours = true, service = notes[i])
        }
        val reasons = ComplaintProblem.entries.map { p ->
            ComplaintChoiceUi(p.code, p.word, if (p == ComplaintProblem.Resource) ComplaintResource.entries.map { ComplaintChoiceUi(it.code, it.word, typed = it == ComplaintResource.Other) } else emptyList())
        }
        for (dark in listOf(false, true)) {
            val theme = if (dark) "dark" else "light"
            for (compact in listOf(false, true)) {
                show(dark) {
                    Column(Modifier.safeDrawingPadding().padding(16.dp)) {
                        rows.forEachIndexed { i, row ->
                            ServerRow(row, if (i == 0) RowPosition.First else if (i == rows.lastIndex) RowPosition.Last else RowPosition.Middle, onClick = {}, compact = compact, onMore = {})
                        }
                    }
                }
                save("$theme-server-marks${if (compact) "-compact" else ""}")
            }
            // The service was not reached since 18:40: the sheet says from when the marks are (the title of the tab too, seen in the real app).
            show(dark) {
                Column(Modifier.safeDrawingPadding().padding(16.dp)) {
                    rows.take(4).forEachIndexed { i, row ->
                        ServerRow(row.copy(kind = if (i % 2 == 0) "VLESS gRPC TLS" else "VLESS WS TLS"), if (i == 0) RowPosition.First else if (i == 3) RowPosition.Last else RowPosition.Middle, onClick = {}, compact = false, onMore = {})
                    }
                }
            }
            save("$theme-server-kinds")
            fun sheet(row: ServerRowUi, progress: ComplaintProgressUi?) = show(dark) {
                ModalBottomSheet(onDismissRequest = {}, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
                    ServerLineSheet(row, reasons, progress, onComplain = { _, _, _ -> }, onSupport = {})
                }
            }
            sheet(rows[5], null)
            save("$theme-line-leaving")
            for (goes in listOf(false, true)) {
                sheet(rows[6].copy(kind = "NaiveProxy", packets = goes), null)
                save("$theme-line-udp-${if (goes) "goes" else "refused"}")
            }
            sheet(rows[4], null)
            save("$theme-complaint")
            composeRule.onNodeWithTag("complaint-resource").performClick()
            composeRule.onNodeWithTag("complaint-other").performClick()
            save("$theme-complaint-other")
            sheet(rows[4].copy(kind = "VLESS WS TLS", service = rows[4].service?.copy(checked = "в 18:40", from = "18:40")), null)
            save("$theme-complaint-old")
            sheet(rows[4], ComplaintProgressUi.Accepted)
            save("$theme-complaint-accepted")
            sheet(rows[0], ComplaintProgressUi.Waiting)
            save("$theme-complaint-waiting")
        }
    }

    private fun show(dark: Boolean, content: @androidx.compose.runtime.Composable () -> Unit) {
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                ZapretTheme(darkTheme = dark) { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { content() } }
            }
        }
        composeRule.waitForIdle()
        Thread.sleep(700)
    }

    private fun save(name: String) {
        composeRule.waitForIdle()
        Thread.sleep(500)
        val dir = File(composeRule.activity.getExternalFilesDir(null), "shots").apply { mkdirs() }
        val picture = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        File(dir, "$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }
}
