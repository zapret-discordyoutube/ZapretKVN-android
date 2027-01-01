package io.github.zapretkvn.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.ui.servers.ComplaintChoiceUi
import io.github.zapretkvn.android.ui.servers.ServerLineSheet
import io.github.zapretkvn.android.ui.servers.LatencyDisplay
import io.github.zapretkvn.android.ui.servers.LatencyIcon
import io.github.zapretkvn.android.ui.servers.serverRowUi
import io.github.zapretkvn.android.ui.servers.lineQualityUi
import io.github.zapretkvn.android.ui.servers.ownBreaksUi
import io.github.zapretkvn.android.ui.settings.BreaksScreen
import io.github.zapretkvn.android.ui.settings.breaksAnswer
import io.github.zapretkvn.android.ui.settings.breaksUi
import io.github.zapretkvn.clientreports.BreakEnd
import io.github.zapretkvn.clientreports.BreakHistory
import io.github.zapretkvn.clientreports.LineBreak
import io.github.zapretkvn.clientreports.LineQuality
import io.github.zapretkvn.core.designsystem.Tone
import io.github.zapretkvn.core.designsystem.ZapretTheme
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assume
import org.junit.Rule
import org.junit.Test

/** Pictures of «Обрывы связи» and of the quality of a line, both themes, with the breaks of the hour probe of 2026-12-31. Opt-in: `-e kvnShots 1`. */
class BreaksShotsInstrumentedTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun picturesOfTheHistoryAndTheQuality() {
        Assume.assumeTrue("opt-in: -e kvnShots 1", InstrumentationRegistry.getArguments().getString("kvnShots") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.getExternalFilesDir(null), "shots").apply { mkdirs() }
        val now = System.currentTimeMillis()
        val hour = 3_600_000L
        val tag = "🇩🇪 Playge · Rumax"
        val history = BreakHistory(File(context.cacheDir, "shot-breaks.json").apply { delete() })
        listOf(
            LineBreak(now - 420 * hour, 16.0, tag, BreakEnd.CameBack), LineBreak(now - 200 * hour, 9.0, "🇵🇱 Hipolyak", BreakEnd.CameBack), LineBreak(now - 60 * hour, 5.0, tag, BreakEnd.Unknown),
            LineBreak(now - 25 * hour, 41.0, tag, BreakEnd.OwnNetwork), LineBreak(now - 24 * hour, 12.0, tag, BreakEnd.CameBack), LineBreak(now - 4 * hour, 7.0, tag, BreakEnd.CameBack),
            LineBreak(now - 3 * hour, 80.0, tag, BreakEnd.OtherServer, "Playfindep"),
        ).forEach(history::add)
        history.addDay(now, 11, 9_000.0, tag)
        // a day of short drops: more than ten lines, the older ones stay behind «Показать все»
        val many = BreakHistory(File(context.cacheDir, "shot-breaks-many.json").apply { delete() })
        for (i in 14 downTo 0) many.add(LineBreak(now - i * 50 * 60_000L - 60_000L, 5.0 + i * 3 % 17, if (i % 4 == 3) "🇵🇱 Hipolyak" else tag, if (i % 5 == 4) BreakEnd.OwnNetwork else BreakEnd.CameBack))
        val quality = LineQuality("fair", now - 180_000, 7, 24, 48, 0.2, 310, "good")
        var dark by mutableStateOf(false)
        var page by mutableStateOf(0)
        rule.setContent {
            ZapretTheme(darkTheme = dark) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    if (page == 0 || page >= 3) {
                        BreaksScreen(
                            breaksUi(if (page >= 5) many else history, LocalDate.now(), ZoneId.systemDefault()), PaddingValues(vertical = 40.dp),
                            answer = if (page in 3..4) breaksAnswer(listOf(SENT[page - 3])) else null, onSend = {},
                        )
                    } else {
                        Box(Modifier.padding(top = 48.dp)) {
                            ServerLineSheet(
                                serverRowUi("g", tag, "naive", null, true, LatencyDisplay("48 мс", "быстро", Tone.Good, LatencyIcon.Ok, 48, null), selected = true).copy(ours = true), listOf(ComplaintChoiceUi("down", "Не работает"), ComplaintChoiceUi("start", "Не подключается")), null,
                                onComplain = { _, _, _ -> }, onSupport = {}, quality = lineQualityUi(if (page == 1) quality else null, now), own = ownBreaksUi(history, if (page == 1) tag else "other", now),
                            )
                        }
                    }
                }
            }
        }
        for (night in listOf(false, true)) for (n in 0..6) {
            dark = night
            page = n
            rule.waitForIdle()
            if (n == 0 || n in 3..4) rule.onNodeWithTag("breaks-screen").performScrollToIndex(10)
            if (n == 5) rule.onNodeWithTag("breaks-screen").performScrollToNode(hasText("Показать все", substring = true))
            if (n == 6) { rule.onNodeWithText("Показать все", substring = true).performClick(); rule.waitForIdle() }
            rule.waitForIdle()
            File(dir, "${if (night) "dark" else "light"}-${listOf("breaks", "line-quality", "line-quality-none", "breaks-sent", "breaks-waiting", "breaks-many", "breaks-many-all")[n]}.png").outputStream().use { rule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private companion object {
        val SENT = listOf(io.github.zapretkvn.clientreports.ComplaintState.Accepted, io.github.zapretkvn.clientreports.ComplaintState.Waiting)
    }
}
