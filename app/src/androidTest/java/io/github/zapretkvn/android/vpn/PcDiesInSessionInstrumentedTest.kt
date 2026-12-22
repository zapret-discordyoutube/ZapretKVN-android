package io.github.zapretkvn.android.vpn

import android.Manifest
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileMetadata
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The home computer loses its own VPN while the phone WORKS through it (owner's phone 2026-12-22: three minutes of «подходящей
 * замены нет, остаёмся» until the person reconnected by hand). Everything is real: Zapret KVN for Windows on win10 shares a real key
 * (`PhoneShareTests.Host_a_real_share_for_a_device_of_the_local_network`, the link of its QR code is pushed to
 * `/data/local/tmp/kvn-test-pc-link`), the ordinary profile is the real test subscription, the way to the computer goes through
 * `scripts/silent-server-relay.py`, which cuts it. The running session must end up on the ordinary subscription by itself.
 */
@RunWith(AndroidJUnit4::class)
class PcDiesInSessionInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private val created = mutableListOf<ProfileMetadata>()

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }

    @Before
    fun allow() {
        assumeTrue("no real subscription body", shell("cat /data/local/tmp/kvn-test-sub-body").length > 100)
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        shell("svc power stayon true")
        shell("input keyevent KEYCODE_WAKEUP")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
    }

    private val watch = CoroutineScope(Dispatchers.Default)

    private fun note(text: String) = android.util.Log.i("SilentServer", text).let {}

    @After
    fun restore() {
        watch.cancel()
        runBlocking {
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) {
                container.vpnController.stop()
                withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
            }
            created.forEach { container.profileStore.delete(it.id) }
            container.uiSettingsStore.setHomeLanProfile(null)
        }
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    private fun relay(command: String): String? {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        val under = manager.allNetworks.filter { manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false }
        return under.firstNotNullOfOrNull { network ->
            runCatching {
                network.socketFactory.createSocket("10.0.2.2", 28444).use { socket ->
                    socket.soTimeout = 5_000
                    socket.getOutputStream().write("$command\n".toByteArray())
                    socket.getInputStream().bufferedReader().readLine()
                }
            }.getOrNull()
        }
    }

    private fun request(): Boolean = context.contentResolver.call(
        Uri.parse("content://" + ControlTrafficProvider.AUTHORITY), ControlTrafficProvider.METHOD_HTTPS, null, null,
    )?.getBoolean(ControlTrafficProvider.RESULT_SUCCESS) == true

    private suspend fun startAndWait(profile: ProfileMetadata): VpnConnectionState {
        container.uiSettingsStore.setActiveProfile(profile.id)
        val before = container.vpnController.state.value
        container.vpnController.start(profile.id)
        return withTimeout(150_000) {
            container.vpnController.state.first { it != before && (it is VpnConnectionState.Connected || it is VpnConnectionState.Error) }
        }
    }

    @Test
    fun aComputerThatDiesUnderAWorkingConnectionHandsOverByItself() = runBlocking {
        val link = shell("cat /data/local/tmp/kvn-test-pc-link")
        assumeTrue("no link of a sharing computer", link.startsWith("socks5://"))
        val place = Regex("@([^:/?#]+:\\d+)").find(link)!!.groupValues[1]
        assumeTrue("no relay on the emulator's host", relay("target $place") == "ok" && relay("open") == "ok")
        container.appSelectionStore.replaceAllowlist(setOf(InstrumentationRegistry.getInstrumentation().context.packageName))
        container.profileStore.initialize()
        container.uiSettingsStore.setHomeLanProfile(null)
        val ordinary = container.profileStore.create(
            name = "Обычная подписка",
            rawJson = ManagedProfileFactory.subscription((ImportParser.parse(shell("cat /data/local/tmp/kvn-test-sub-body"), ProfileSource.Subscription) as ImportCandidate.Managed).servers),
            source = ProfileSource.RawJson,
        ).also(created::add)
        val pc = container.profileStore.create(
            name = "Компьютер",
            rawJson = ManagedProfileFactory.subscription((ImportParser.parse(link.replace(place, "10.0.2.2:28443"), ProfileSource.Link) as ImportCandidate.Managed).servers),
            source = ProfileSource.RawJson,
        ).also(created::add)

        watch.launch { container.vpnController.state.collect { note("state: ${it.javaClass.simpleName}") } }
        assertTrue("the ordinary subscription does not connect", startAndWait(ordinary) is VpnConnectionState.Connected)
        note("the ordinary subscription connected")
        container.vpnController.stop()
        withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
        val through = startAndWait(pc)
        assertTrue("no connection through the computer: $through", through is VpnConnectionState.Connected && through.profileId == pc.id)
        assertTrue("no page through the computer", (1..5).any { request() || run { delay(1_500); false } })

        note("the phone works through the computer")
        val stop = AtomicBoolean(false)
        val programs = List(6) { thread { while (!stop.get()) { request(); Thread.sleep(300) } } }
        try {
            assertEquals("ok", relay("cut"))
            val cutAt = System.currentTimeMillis()
            withTimeout(150_000) { container.vpnController.state.first { it is VpnConnectionState.Connected && it.profileId == ordinary.id } }
            note("the ordinary subscription took over ${System.currentTimeMillis() - cutAt} ms after the computer died")
        } finally {
            stop.set(true)
            programs.forEach { it.join(20_000) }
            relay("open")
        }
        assertTrue("no page after the hand-over", (1..5).any { request() || run { delay(1_500); false } })
        assertEquals(ordinary.id, container.uiSettingsStore.settings.first().activeProfileId)
        assertTrue("the computer is remembered for the way back", container.uiSettingsStore.homeLanState().first.orEmpty().startsWith(pc.id + "|"))
    }
}
