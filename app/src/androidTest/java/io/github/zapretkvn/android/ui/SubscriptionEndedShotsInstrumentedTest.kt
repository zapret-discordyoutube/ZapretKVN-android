package io.github.zapretkvn.android.ui

import android.content.Intent
import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.zapretkvn.android.apps.AppScopeMode
import io.github.zapretkvn.android.diagnostics.VpnErrorContext
import io.github.zapretkvn.android.network.probes.services.ServiceAvailabilityState
import io.github.zapretkvn.android.ui.home.HomeCallbacks
import io.github.zapretkvn.android.ui.home.HomeInput
import io.github.zapretkvn.android.ui.home.HomeScreen
import io.github.zapretkvn.android.ui.home.HomeUi
import io.github.zapretkvn.android.ui.home.SubscriptionEndedUi
import io.github.zapretkvn.android.ui.home.headlineSaysEnded
import io.github.zapretkvn.android.ui.home.homeActions
import io.github.zapretkvn.android.ui.home.homeHeadline
import io.github.zapretkvn.android.ui.home.homeStage
import io.github.zapretkvn.android.ui.home.shownState
import io.github.zapretkvn.android.vpn.VpnConnectionState
import io.github.zapretkvn.android.vpn.VpnSessionStats
import io.github.zapretkvn.core.designsystem.ZapretTheme
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.MainActivity
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.importer.SubscriptionSource
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume
import org.junit.Rule
import org.junit.Test

/**
 * Pictures of «Подписка закончилась» on Home and on «Подписки» (owner 2026-12-26: a plain word with «Продлить» and «Обновить», the
 * servers stay). Real lines of the test person from `/data/local/tmp/kvn-shots-keys`, never printed. Opt-in: `-e kvnShots 1`.
 */
class SubscriptionEndedShotsInstrumentedTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ZapretApplication
    private val container get() = app.container

    @Test
    fun endedOnHomeAndOnSubscriptions() {
        Assume.assumeTrue("opt-in: -e kvnShots 1", InstrumentationRegistry.getArguments().getString("kvnShots") == "1")
        val servers = shell("cat /data/local/tmp/kvn-shots-keys").lines().map(String::trim).filter { "://" in it }
            .mapNotNull { (ImportParser.parse(it, ProfileSource.Link) as? ImportCandidate.Managed)?.servers?.singleOrNull() }
        Assume.assumeTrue("no real lines on the device", servers.isNotEmpty())
        val dir = File(app.getExternalFilesDir(null), "shots").apply { mkdirs() }
        val profile = runBlocking {
            container.profileStore.initialize()
            container.profileStore.create("Подписка", ManagedProfileFactory.subscription(servers), ProfileSource.Url).also {
                container.subscriptionSourceStore.put(it.id, SubscriptionSource(LINK))
                container.uiSettingsStore.setActiveProfile(it.id)
            }
        }
        container.subscriptionSourceStore.noteEnded(LINK, null, null)
        val activity = ActivityScenario.launch(MainActivity::class.java)
        for (theme in listOf(ThemeMode.Light, ThemeMode.Dark)) {
            runBlocking { container.uiSettingsStore.setThemeMode(theme) }
            tap("Главная")
            waitTag("home-renew")
            composeRule.waitUntil(30_000) { composeRule.onAllNodesWithText("Через VPN теперь идут", substring = true).fetchSemanticsNodes().isEmpty() }
            save(dir, "${theme.name.lowercase()}-home-ended.png")
            tap("Подписки")
            waitTag("subscriptions-renew-${profile.id}")
            waitTag("subscriptions-refresh-${profile.id}")
            save(dir, "${theme.name.lowercase()}-subscriptions-ended.png")
        }
        // The same card over a live session and after a refused start: the state is set by hand, the screen is the real one.
        val connected = VpnConnectionState.Connected(profile.id, "Подписка", System.currentTimeMillis() - 754_000)
        val refused = VpnConnectionState.Error("Сервер не ответил", code = "TARGET_TLS_REJECTED")
        for (dark in listOf(false, true)) for ((name, state) in listOf("live" to connected, "refused" to shownState(refused, subscriptionEnded = true))) {
            val input = HomeInput(state, true, 12, 0, AppScopeMode.Include, "Германия", subscriptionEnded = true)
            val stage = homeStage(input)
            val (primary, secondary) = homeActions(stage, AppScopeMode.Include)
            val ui = HomeUi(
                state, stage, homeHeadline(stage, input), primary, secondary, "Подписка", null, null, "Через VPN: 12", VpnErrorContext(), "0",
                ended = SubscriptionEndedUi(input.headlineSaysEnded(), checking = false),
            )
            activity.onActivity {
                it.setContent {
                    ZapretTheme(darkTheme = dark) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            HomeScreen(ui, { VpnSessionStats() }, { ServiceAvailabilityState.Initial }, HomeCallbacks({}, {}, {}, {}, { Intent() }, {}, onRequestExternalIp = {}), PaddingValues(vertical = 48.dp))
                        }
                    }
                }
            }
            waitTag("home-renew")
            save(dir, "${if (dark) "dark" else "light"}-home-ended-$name.png")
        }
        runBlocking { assertEquals(LINK, container.subscriptionSourceStore.get(profile.id)?.url) }
    }

    private fun waitTag(tag: String) {
        composeRule.waitUntil(30_000) { composeRule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
        composeRule.waitForIdle()
    }

    private fun tap(text: String) {
        composeRule.waitUntil(30_000) { composeRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onAllNodesWithText(text).let { nodes -> nodes[nodes.fetchSemanticsNodes().lastIndex].performClick() }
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
        /** No such host: the servers' answer is not asked for, the word of the service is put in as the fetcher puts it. */
        const val LINK = "https://ended.invalid/key"
    }
}
