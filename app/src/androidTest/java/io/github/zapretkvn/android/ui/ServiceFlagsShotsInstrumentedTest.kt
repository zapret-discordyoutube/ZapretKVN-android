package io.github.zapretkvn.android.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.printToString
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.MainActivity
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assume
import org.junit.Rule
import org.junit.Test

/**
 * Pictures of the «Сервисы» tab with the server chooser open (owner 2026-12-11: «flags must be everywhere»; workspace rule:
 * every changed picture is shown to the owner). The servers are REAL lines of the test person's live subscription, pushed to
 * `/data/local/tmp/kvn-shots-keys` (one link per line, never printed); their names carry no flag emoji, so every flag in the
 * picture is the guess the «Серверы» tab makes too. Opt-in: `-e kvnShots 1`; pictures in the app's external files `shots/`.
 */
class ServiceFlagsShotsInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val container get() = (composeRule.activity.application as ZapretApplication).container

    @Test
    fun servicesTabWithTheChooserOpen() {
        Assume.assumeTrue("opt-in: -e kvnShots 1", InstrumentationRegistry.getArguments().getString("kvnShots") == "1")
        val links = shell("cat $KEYS").lines().map(String::trim).filter { "://" in it }
        Assume.assumeTrue("no real lines on the device (adb push to $KEYS)", links.isNotEmpty())
        val servers = links.mapNotNull { link -> (ImportParser.parse(link, ProfileSource.Link) as? ImportCandidate.Managed)?.servers?.singleOrNull() }
        Assume.assumeTrue("the pushed lines parse", servers.isNotEmpty())
        val dir = File(composeRule.activity.getExternalFilesDir(null), "shots").apply { mkdirs() }
        runBlocking {
            container.profileStore.initialize()
            val profile = container.profileStore.create("Подписка", ManagedProfileFactory.subscription(servers), ProfileSource.RawJson)
            container.uiSettingsStore.setActiveProfile(profile.id)
            container.uiSettingsStore.setServiceSlots(true)
        }
        for (theme in listOf(ThemeMode.Light, ThemeMode.Dark)) {
            runBlocking { container.uiSettingsStore.setThemeMode(theme) }
            tap("Сервисы")
            composeRule.waitUntil(30_000) { composeRule.onAllNodesWithText("Через VPN теперь идут", substring = true).fetchSemanticsNodes().isEmpty() }
            composeRule.waitUntil(15_000) { composeRule.onAllNodes(hasTestTag("service-youtube")).fetchSemanticsNodes().isNotEmpty() }
            composeRule.onAllNodes(hasTestTag("service-youtube"))[0].performClick()
            composeRule.waitForIdle()
            save(dir, "${theme.name.lowercase()}-services-chooser.png")
            composeRule.onAllNodes(hasTestTag("service-youtube"))[0].performClick()   // folded again for the next theme
            composeRule.waitForIdle()
        }
    }

    private fun tap(text: String) {
        val found = runCatching { composeRule.waitUntil(15_000) { composeRule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() } }.isSuccess
        if (!found) throw AssertionError("'$text' not on screen; texts: " + composeRule.onRoot(useUnmergedTree = true).printToString().lines().filter { "Text = " in it }.take(30))
        composeRule.onAllNodesWithText(text, substring = true)[0].performClick()
        composeRule.waitForIdle()
    }

    private fun save(dir: File, name: String) {
        val bitmap = composeRule.onRoot().captureToImage().asAndroidBitmap()
        File(dir, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).bufferedReader().readText().trim()
        }

    private companion object {
        const val KEYS = "/data/local/tmp/kvn-shots-keys"
    }
}
