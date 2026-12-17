package io.github.zapretkvn.android.vpn

import android.Manifest
import android.content.Context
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
import kotlinx.coroutines.flow.first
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
 * Owner 2026-12-18 «Исправим»: the phone timed out on the computer because the computer's own VPN was off. The computer is
 * REAL (win10 10.10.10.40, Zapret KVN for Windows not sharing at this moment, so its phones' port does not answer), the link
 * has the shape the Windows app writes, the ordinary profile is the REAL test subscription
 * (`/data/local/tmp/kvn-test-sub-body`). Starting the computer's profile must end connected through the ordinary
 * subscription, with the computer remembered for the way back. (The way back needs the computer inside the phone's own
 * network, which this emulator's NAT is not.)
 */
@RunWith(AndroidJUnit4::class)
class PcSilentFallbackInstrumentedTest {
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
    }

    @After
    fun restore() {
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

    private suspend fun startAndWait(profile: ProfileMetadata): VpnConnectionState {
        container.uiSettingsStore.setActiveProfile(profile.id)
        val before = container.vpnController.state.value
        container.vpnController.start(profile.id)
        return withTimeout(150_000) {
            container.vpnController.state.first { it != before && (it is VpnConnectionState.Connected || it is VpnConnectionState.Error) }
        }
    }

    @Test
    fun aComputerThatDoesNotAnswerHandsOverToTheOrdinarySubscription() = runBlocking {
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        container.profileStore.initialize()
        container.uiSettingsStore.setHomeLanProfile(null)
        val ordinary = container.profileStore.create(
            name = "Обычная подписка",
            rawJson = ManagedProfileFactory.subscription((ImportParser.parse(shell("cat /data/local/tmp/kvn-test-sub-body"), ProfileSource.Subscription) as ImportCandidate.Managed).servers),
            source = ProfileSource.RawJson,
        ).also(created::add)
        val link = "socks5://phone-Ab3dEf:Q2w3E4r5T6y7U8i9P2a3@10.10.10.40:1392#%D0%9A%D0%BE%D0%BC%D0%BF%D1%8C%D1%8E%D1%82%D0%B5%D1%80"
        val pc = container.profileStore.create(
            name = "Компьютер",
            rawJson = ManagedProfileFactory.subscription((ImportParser.parse(link, ProfileSource.Link) as ImportCandidate.Managed).servers),
            source = ProfileSource.RawJson,
        ).also(created::add)

        assertTrue(startAndWait(ordinary) is VpnConnectionState.Connected)
        container.vpnController.stop()
        withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }

        container.uiSettingsStore.setActiveProfile(pc.id)
        container.vpnController.start(pc.id)
        val landed = withTimeout(180_000) {
            container.vpnController.state.first { it is VpnConnectionState.Connected && it.profileId == ordinary.id }
        }
        assertEquals(ordinary.id, (landed as VpnConnectionState.Connected).profileId)
        assertEquals(ordinary.id, container.uiSettingsStore.settings.first().activeProfileId)
        assertTrue("the computer is remembered", container.uiSettingsStore.homeLanState().first.orEmpty().startsWith(pc.id + "|10.10.10.40|1392"))
    }
}
