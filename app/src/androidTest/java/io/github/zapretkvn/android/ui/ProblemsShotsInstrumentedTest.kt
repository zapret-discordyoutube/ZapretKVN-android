package io.github.zapretkvn.android.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.MainActivity
import io.github.zapretkvn.android.ZapretApplication
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test

/**
 * «Ошибки и предупреждения» on the real diagnostics page with lines of real journals (owner 2026-12-26; workspace rule: every changed
 * picture is shown to the owner). Opt-in: `-e kvnShots 1`; pictures in the app's external files `shots/`.
 */
class ProblemsShotsInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun theProblemsOfTheDiagnosticsPage() {
        Assume.assumeTrue("opt-in: -e kvnShots 1", InstrumentationRegistry.getArguments().getString("kvnShots") == "1")
        val container = (composeRule.activity.application as ZapretApplication).container
        val reporter = container.clientReporter
        reporter.clearProblems()
        fun note(level: String, source: String, text: String, times: Int) = repeat(times) { reporter.onProblem("log", source, level, "", emptyList(), text, text) }
        note("ERROR", "core", "naive неожиданно завершился (код 139)", 1)
        note("ERROR", "core", "connection: open connection to example.com:443 using outbound/vless[NL]: i/o timeout", 12)
        note("ERROR", "app", "Ошибка подписки: сервер подписки не знает эту ссылку", 2)
        note("WARN", "core", "connection: open connection to example.org:443 using outbound/direct[direct]: i/o timeout", 3)
        assertEquals(4, reporter.problemList().size)
        val dir = File(composeRule.activity.getExternalFilesDir(null), "shots").apply { mkdirs() }
        for (theme in listOf(ThemeMode.Light, ThemeMode.Dark)) {
            runBlocking { container.uiSettingsStore.setThemeMode(theme) }
            if (theme == ThemeMode.Light) {
                composeRule.onNode(hasText("Настройки") and hasClickAction()).performClick()
                composeRule.onNodeWithTag("settings-list").performScrollToNode(hasText("Дополнительно"))
                composeRule.onNodeWithText("Дополнительно").performSemanticsAction(SemanticsActions.OnClick)
                composeRule.onNodeWithText("Диагностика").performClick()
                composeRule.waitUntil(20_000) { composeRule.onAllNodesWithTag("diagnostics-screen").fetchSemanticsNodes().isNotEmpty() }
                composeRule.onNodeWithTag("diagnostics-screen").performScrollToNode(hasTestTag("diagnostic-problems-toggle"))
                composeRule.onNodeWithTag("diagnostic-problems-toggle").performClick()
            } else {
                composeRule.onNodeWithTag("diagnostics-screen").performScrollToNode(hasTestTag("diagnostic-problems-toggle"))
            }
            composeRule.waitUntil(10_000) { composeRule.onAllNodesWithTag("diagnostic-problem").fetchSemanticsNodes().isNotEmpty() }
            composeRule.waitForIdle()
            Thread.sleep(800)
            val picture = File(dir, "${theme.name.lowercase()}-diagnostics-problems.png")
            picture.outputStream().use { composeRule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
            assertTrue(picture.length() > 0)
            for ((name, text) in listOf("install-code" to "карточке вашего аккаунта", "footer" to "Журнал хранится на этом устройстве")) {
                composeRule.onNodeWithTag("diagnostics-screen").performScrollToNode(hasText(text, substring = true))
                composeRule.waitForIdle()
                Thread.sleep(800)
                val more = File(dir, "${theme.name.lowercase()}-diagnostics-$name.png")
                more.outputStream().use { composeRule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
                assertTrue(more.length() > 0)
            }
        }
    }
}
