package io.github.zapretkvn.android.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.printToString
import io.github.zapretkvn.android.MainActivity
import io.github.zapretkvn.android.ZapretApplication
import kotlinx.coroutines.runBlocking
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Pictures of the main Settings page with the row «Возвращаться на свой сервер» (owner 2026-12-11; workspace rule: every
 * changed picture is shown to the owner), in the real app reached the way a person goes there. Opt-in: `-e kvnShots 1`;
 * pictures in the app's external files `shots/` (pulled by the run script).
 */
class ReturnToPickShotsInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val container get() = (composeRule.activity.application as ZapretApplication).container

    @Test
    fun returnToPickRowOnTheSettingsPage() {
        Assume.assumeTrue(
            "opt-in: -e kvnShots 1",
            androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("kvnShots") == "1",
        )
        val dir = File(composeRule.activity.getExternalFilesDir(null), "shots").apply { mkdirs() }
        for (theme in listOf(ThemeMode.Light, ThemeMode.Dark)) {
            runBlocking { container.uiSettingsStore.setThemeMode(theme) }
            tap("Настройк")
            // the app's first-run message (its own snackbar, ~10 s) would cover the row: the picture waits until it is gone
            composeRule.waitUntil(30_000) { composeRule.onAllNodesWithText("Через VPN теперь идут", substring = true).fetchSemanticsNodes().isEmpty() }
            // one row further than the new one, so the new row stands in the middle of the picture with its neighbour above it
            composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("return-to-pick"))
            composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Подключаться при запуске"))
            composeRule.waitForIdle()
            save(dir, "${theme.name.lowercase()}-settings-return-to-pick.png")
        }
    }

    private fun tap(text: String) {
        val found = runCatching { composeRule.waitUntil(15_000) { composeRule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() } }.isSuccess
        if (!found) {
            save(File(composeRule.activity.getExternalFilesDir(null), "shots").apply { mkdirs() }, "missing-${text.hashCode()}.png")
            throw AssertionError("'$text' not on screen; texts: " + composeRule.onRoot(useUnmergedTree = true).printToString().lines().filter { "Text = " in it }.take(30))
        }
        composeRule.onAllNodesWithText(text, substring = true)[0].performClick()
        composeRule.waitForIdle()
    }

    private fun save(dir: File, name: String) {
        val bitmap = composeRule.onRoot().captureToImage().asAndroidBitmap()
        File(dir, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
