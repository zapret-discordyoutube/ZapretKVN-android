package io.github.zapretkvn.android.vpn

import android.Manifest
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.MainActivity
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import io.github.zapretkvn.android.slots.OwnApps
import io.github.zapretkvn.android.slots.ServerRef
import io.github.zapretkvn.android.slots.ServiceMode
import io.github.zapretkvn.android.ui.ThemeMode
import io.github.zapretkvn.core.uimodel.ServerName
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * «Добавить приложение» of the «Сервисы» tab on the real app, the real servers of the test subscription and the real core: the shell user
 * of the phone (`com.android.shell`, a real app of the system) is added with the finger and leaves through its own server, then past the
 * VPN, then with everybody else. Opt-in: `-e kvnOwnApp 1` and `/data/local/tmp/kvn-test-subscription`. Prints countries only.
 */
@RunWith(androidx.test.ext.junit.runners.AndroidJUnit4::class)
class OwnAppRealInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()
    private val container get() = (composeRule.activity.application as ZapretApplication).container
    private var profileId: String? = null
    private val id = OwnApps.idOf(SHELL)

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }

    @After
    fun restore() = runBlocking {
        stop()
        container.uiSettingsStore.removeOwnApp(SHELL)
        container.uiSettingsStore.setSlotPin(id, null)
        container.uiSettingsStore.setThemeMode(ThemeMode.System)
        profileId?.let { container.profileStore.delete(it) }
        Unit
    }

    @Test
    fun anAppAddedWithTheFingerLeavesThroughItsOwnServer() {
        assumeTrue("opt-in: -e kvnOwnApp 1", InstrumentationRegistry.getArguments().getString("kvnOwnApp") == "1")
        val file = shell("cat $FILE")
        assumeTrue("no real test subscription", file.startsWith("{"))
        val packageName = composeRule.activity.packageName
        shell("appops set $packageName ACTIVATE_VPN allow")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) shell("pm grant $packageName ${Manifest.permission.POST_NOTIFICATIONS}")
        val body = (URL(org.json.JSONObject(file).getString("vless_subscription_url")).openConnection() as HttpURLConnection).run {
            setRequestProperty("User-Agent", "ZapretKVN"); connectTimeout = 30_000; readTimeout = 30_000
            inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        }
        val servers = (ImportParser.parse(body, ProfileSource.Url) as ImportCandidate.Managed).servers
        runBlocking {
            container.profileStore.initialize()
            val profile = container.profileStore.create("Подписка", ManagedProfileFactory.subscription(servers), ProfileSource.RawJson)
            profileId = profile.id
            container.uiSettingsStore.setActiveProfile(profile.id)
            container.uiSettingsStore.setHideServerAddresses(true)
            container.appSelectionStore.replaceAllowlist(setOf("com.android.settings"))
        }

        // The page: the list, the tap, the card.
        composeRule.onNode(hasText("Сервисы") and hasClickAction()).performClick()
        shots("services-own-empty")
        composeRule.onNodeWithTag("service-add-app").performClick()
        waitTag("app-search")
        composeRule.onNode(androidx.compose.ui.test.hasContentDescription("Ещё")).performClick()
        composeRule.onNodeWithTag("show-system-apps").performClick()
        composeRule.onNodeWithTag("app-search").performTextInput(SHELL)
        waitTag("app-row-$SHELL")
        shots("services-own-picker")
        composeRule.onNodeWithTag("app-row-$SHELL").performClick()
        waitTag("service-$id")
        runBlocking {
            withTimeout(10_000) { container.uiSettingsStore.settings.first { SHELL in it.ownApps } }
            assertTrue("the app is inside the VPN now", SHELL in container.appSelectionStore.selection.first().allowedPackages)
        }

        // Its own server in another country than the main one.
        val state = runBlocking { container.profileStore.read(profileId!!).json }
        val managed = org.json.JSONObject(state).getJSONArray("outbounds").let { all -> (0 until all.length()).map { all.getJSONObject(it) } }.first { it.getString("tag") == "zapret-proxy" }
        val main = managed.getString("default")
        val tags = managed.getJSONArray("outbounds").let { all -> (0 until all.length()).map(all::getString) }
        val mainFlag = ServerName.parse(main).flag
        val other = tags.filter { ServerName.parse(it).flag.let { flag -> flag != null && flag != mainFlag } }
        assumeTrue("the subscription has one country only", other.isNotEmpty())
        runBlocking { container.uiSettingsStore.setSlotPin(id, ServerRef(profileId!!, other.first()).encode()) }
        connect()
        val sits = container.vpnController.slotStates.value.single { it.slotId == id }
        assertEquals("the app sits on the server chosen for it", other.first(), sits.serverTag)
        assertEquals("the name of the app, not its package", container.uiSettingsStore.let { runBlocking { it.settings.first().ownApps[SHELL] } }, sits.title)
        val own = exit()
        shots("services-own-connected")

        mode(ServiceMode.Direct)
        val direct = exit()
        mode(ServiceMode.Off)
        val withAll = exit()
        android.util.Log.i("OwnApp", "countries: own=${own.second} direct=${direct.second} main=${withAll.second}")
        assertNotEquals("own server and main server", own.first, withAll.first)
        assertNotEquals("own server and past the VPN", own.first, direct.first)
        assertNotEquals("main server and past the VPN", withAll.first, direct.first)

        // Out of the VPN list: the card says so; «Убрать» takes the card away.
        runBlocking { container.uiSettingsStore.setServiceMode(id, ServiceMode.Own); container.appSelectionStore.setAllowed(SHELL, false) }
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(hasText("Сейчас это приложение не идёт через VPN")).fetchSemanticsNodes().isNotEmpty() }
        shots("services-own-outside")
        composeRule.onNodeWithText("Вернуть в VPN").performClick()
        runBlocking { withTimeout(10_000) { container.appSelectionStore.selection.first { SHELL in it.allowedPackages } } }
        composeRule.onNodeWithTag("service-remove-$id").performScrollTo().performClick()
        composeRule.waitUntil(10_000) { composeRule.onAllNodesWithTag("service-$id").fetchSemanticsNodes().isEmpty() }
        assertFalse(runBlocking { container.uiSettingsStore.settings.first() }.serviceModes.orEmpty().contains(id))
    }

    private fun mode(mode: ServiceMode) {
        runBlocking { stop(); container.uiSettingsStore.setServiceMode(id, mode) }
        connect()
    }

    private fun connect() = runBlocking {
        val before = container.vpnController.state.value
        container.vpnController.start(profileId!!)
        val state = withTimeout(120_000) { container.vpnController.state.first { it != before && (it is VpnConnectionState.Connected || it is VpnConnectionState.Error) } }
        assertTrue("not connected: $state", state is VpnConnectionState.Connected)
    }

    private suspend fun stop() {
        if (container.vpnController.state.value is VpnConnectionState.Stopped) return
        container.vpnController.stop()
        withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
    }

    /** The address (never printed) and the country the shell user leaves with. */
    private fun exit(): Pair<String, String> {
        repeat(5) {
            val answer = shell("sh $EXIT").lines().map(String::trim).associate { it.substringBefore('=') to it.substringAfter('=', "") }
            val address = answer["ip"]
            if (!address.isNullOrEmpty()) return address to answer["loc"].orEmpty()
            Thread.sleep(2_000)
        }
        error("no answer from outside")
    }

    private fun waitTag(tag: String) = composeRule.waitUntil(20_000) { composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private fun shots(name: String) {
        val dir = File(composeRule.activity.getExternalFilesDir(null), "shots").apply { mkdirs() }
        for (theme in listOf(ThemeMode.Light, ThemeMode.Dark)) {
            runBlocking { container.uiSettingsStore.setThemeMode(theme) }
            composeRule.waitForIdle()
            Thread.sleep(700)
            File(dir, "${theme.name.lowercase()}-$name.png").outputStream().use { composeRule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private companion object {
        const val SHELL = "com.android.shell"
        /** Asks www.cloudflare.com/cdn-cgi/trace with `nc` (the host pushes it: an emulator has no curl). */
        const val EXIT = "/data/local/tmp/kvn-exit.sh"
        const val FILE = "/data/local/tmp/kvn-test-subscription"
    }
}
