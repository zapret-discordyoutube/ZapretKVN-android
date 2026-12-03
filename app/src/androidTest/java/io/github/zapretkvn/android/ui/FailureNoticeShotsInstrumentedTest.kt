package io.github.zapretkvn.android.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import io.github.zapretkvn.android.MainActivity
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.clientreports.AttemptFacts
import kotlinx.coroutines.runBlocking
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Pictures of the failure cause on the real home screen (owner order 2026-12-03; workspace rule: every changed picture is
 * shown to the owner). The real reporter gets a real start failure and a working line, as after a failed line and a
 * switch; nothing is sent (debug builds never report). Opt-in: `-e kvnShots 1`; pictures in the app's external files
 * `shots/` (pulled by the run script).
 */
class FailureNoticeShotsInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val container get() = (composeRule.activity.application as ZapretApplication).container

    @Test
    fun failureCauseOnTheHomeScreen() {
        Assume.assumeTrue(
            "opt-in: -e kvnShots 1",
            androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("kvnShots") == "1",
        )
        val dir = File(composeRule.activity.getExternalFilesDir(null), "shots").apply { mkdirs() }
        for (theme in listOf(ThemeMode.Light, ThemeMode.Dark)) {
            runBlocking { container.uiSettingsStore.setThemeMode(theme) }
            val reporter = container.clientReporter
            reporter.onAttempt("NL Amsterdam · VLESS Reality", "vless", AttemptFacts(succeeded = true), 900, System.currentTimeMillis() - 600_000)
            reporter.onStartFailure(1, "GB 4uka · VLESS gRPC · TLS · V5", "vless", "TARGET_TLS_REJECTED", networkLost = false, target = null)
            composeRule.waitUntil(15_000) { runCatching { composeRule.onNodeWithTag("home-recent-lines").fetchSemanticsNode() }.isSuccess }
            // a first-run message of the app (its own snackbar, ~10 s) would cover the list: the picture waits until it is gone
            composeRule.waitUntil(20_000) { composeRule.onAllNodesWithText("Через VPN теперь идут", substring = true).fetchSemanticsNodes().isEmpty() }
            composeRule.waitForIdle()
            save(dir, "${theme.name.lowercase()}-home-failure-top.png")
            composeRule.onNodeWithTag("home-recent-lines").performScrollTo()
            composeRule.waitForIdle()
            save(dir, "${theme.name.lowercase()}-home-failure-lines.png")
        }
    }

    private fun save(dir: File, name: String) {
        val bitmap = composeRule.onRoot().captureToImage().asAndroidBitmap()
        File(dir, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
