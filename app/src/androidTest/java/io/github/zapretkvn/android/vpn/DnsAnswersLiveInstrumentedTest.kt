package io.github.zapretkvn.android.vpn

import android.Manifest
import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.config.DnsMode
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import io.github.zapretkvn.android.slots.ServiceMode
import io.github.zapretkvn.android.slots.SlotIds
import io.nekohasekai.libbox.Libbox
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
 * What an app is really told by the DNS of the tunnel, on REAL data: the servers of the real test subscription
 * (`/data/local/tmp/kvn-test-sub-body`) and a real NaiveProxy key (`/data/local/tmp/kvn-test-naive-key`), the real core. The shell
 * user (inside the tunnel, unlike the app itself) sends plain DNS queries with `kvn-dns-ask.sh NAME TYPE` (the host pushes it: it
 * prints the answer in hex). The core must not report its old DNS mode, which a `strategy` inside a rule turns on. Prints no server.
 */
@RunWith(AndroidJUnit4::class)
class DnsAnswersLiveInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private var profileId: String? = null
    private var family = "auto"
    private var dnsMode = DnsMode.FromJson

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }

    @Before
    fun allowVpn() {
        assumeTrue("no real subscription body", shell("cat $BODY").length > 100)
        assumeTrue("no real naive key", shell("cat $NAIVE").startsWith("naive+https://"))
        assumeTrue("no asking script", shell("cat $ASK").isNotEmpty())
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        runBlocking { container.uiSettingsStore.settings.first().let { family = it.appsFamily; dnsMode = it.dnsMode } }
    }

    @After
    fun restore() {
        runBlocking {
            stop()
            container.uiSettingsStore.setServiceMode(SlotIds.YOUTUBE, ServiceMode.Off)
            container.uiSettingsStore.setAppsFamily(family)
            container.uiSettingsStore.setDnsMode(dnsMode)
            profileId?.let { container.profileStore.delete(it) }
        }
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    @Test
    fun appsAreToldTheFamilyThePersonChoseAndANaiveServiceNeverGetsIpv6() = runBlocking {
        val body = shell("cat $BODY")
        val text = if ("://" in body) body else String(android.util.Base64.decode(body, android.util.Base64.DEFAULT))
        fun servers(raw: String, source: ProfileSource) = (ImportParser.parse(raw, source) as ImportCandidate.Managed).servers
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        container.profileStore.initialize()
        val all = servers(text, ProfileSource.Subscription) + servers(shell("cat $NAIVE"), ProfileSource.Link)
        val profile = container.profileStore.create("DNS real servers", withDirectSite(ManagedProfileFactory.subscription(all)), ProfileSource.RawJson)
        profileId = profile.id
        container.uiSettingsStore.setActiveProfile(profile.id)
        container.uiSettingsStore.setServiceMode(SlotIds.YOUTUBE, ServiceMode.Own)
        container.vpnController.setDiagnosticsVisible(true)

        // The importer's own mode of a subscription, then a profile that relies on the DNS the app puts in.
        for ((mode, dual) in listOf(DnsMode.Automatic to false, DnsMode.Automatic to true, DnsMode.FromJson to false)) {
            container.uiSettingsStore.setDnsMode(mode)
            container.uiSettingsStore.setAppsFamily(if (dual) "dual" else "v4")
            val before = container.vpnController.state.value
            container.vpnController.start(profile.id)
            val state = withTimeout(120_000) {
                container.vpnController.state.first { it != before && (it is VpnConnectionState.Connected || it is VpnConnectionState.Error) }
            }
            assertTrue("not connected: $state", state is VpnConnectionState.Connected)
            val answers = listOf("www.youtube.com", "www.wikipedia.org", "ya.ru").associateWith { has(it, 1) to has(it, 28) }
            android.util.Log.i("DnsAnswers", "mode=$mode dual=$dual answers=$answers")
            assertEquals("a service with a naive server in its pool", true to false, answers["www.youtube.com"])
            // With IPv6 allowed the DNS of the server decides (a server without IPv6 leaves AAAA out): the core must have asked it.
            assertTrue("a site through the VPN", answers.getValue("www.wikipedia.org").first)
            if (!dual) assertEquals("IPv4 only", true to false, answers["www.wikipedia.org"])
            assertEquals("a direct site, its name comes from the phone's own DNS", true to dual, answers["ya.ru"])
            // The core keeps its complaints about old options in a list of its own, not in the log.
            val old = buildList {
                val notes = Libbox.newStandaloneCommandClient().deprecatedNotes
                while (notes.hasNext()) add(notes.next().message())
            }
            android.util.Log.i("DnsAnswers", "old options: $old")
            assertTrue("the core is in its old DNS mode: $old", old.none { "DNS" in it })
            stop()
        }
    }

    /**
     * A silent server holds only the questions that wait for it. The core answers DNS in the packet loop of the TUN: when it waited there
     * (core patch 0051), one silent server stopped every packet for its whole timeout. The silence is real: the emulator's own firewall
     * drops what the app sends outside, the phone's DNS stays reachable. Needs an emulator with root (`su 0`).
     */
    @Test
    fun aSilentServerDoesNotHoldTheOtherQuestions() = runBlocking {
        assumeTrue("no racing script", shell("cat $RACE").isNotEmpty())
        assumeTrue("no root here", shell("su 0 id").startsWith("uid=0"))
        val body = shell("cat $BODY")
        val text = if ("://" in body) body else String(android.util.Base64.decode(body, android.util.Base64.DEFAULT))
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        container.profileStore.initialize()
        val servers = (ImportParser.parse(text, ProfileSource.Subscription) as ImportCandidate.Managed).servers
        val profile = container.profileStore.create("DNS silent server", withDirectSite(ManagedProfileFactory.subscription(servers)), ProfileSource.RawJson)
        profileId = profile.id
        container.uiSettingsStore.setActiveProfile(profile.id)
        container.uiSettingsStore.setDnsMode(DnsMode.Automatic)
        container.uiSettingsStore.setAppsFamily("v4")
        container.vpnController.start(profile.id)
        withTimeout(120_000) { container.vpnController.state.first { it is VpnConnectionState.Connected } }
        assertTrue("a direct site before the silence", has("ya.ru", 1))
        val wall = "OUTPUT ! -o lo ! -d 10.0.2.3 -m owner --uid-owner ${android.os.Process.myUid()} -j DROP"
        shell("su 0 iptables -I $wall")
        val waited = try {
            List(3) { round -> shell("sh $RACE ya.ru silent-a$round.example.com silent-b$round.example.org silent-c$round.example.net").toInt() }
        } finally {
            shell("su 0 iptables -D $wall")
        }
        android.util.Log.i("DnsAnswers", "ms beside a silent server: $waited")
        assertTrue("the tunnel waits for the silent server: $waited ms", waited.all { it < 1_500 })
    }

    /** The person's own «directly» for one site: the split between the server's DNS and the phone's is part of the check. */
    private fun withDirectSite(json: String): String = org.json.JSONObject(json).apply {
        val route = getJSONObject("route")
        val rules = route.optJSONArray("rules") ?: org.json.JSONArray().also { route.put("rules", it) }
        rules.put(org.json.JSONObject("""{"domain_suffix":["ya.ru"],"action":"route","outbound":"direct"}"""))
    }.toString()

    private suspend fun stop() {
        if (container.vpnController.state.value is VpnConnectionState.Stopped) return
        container.vpnController.stop()
        withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
    }

    /** True when the answer holds a record of [type]; silence is asked again and is never «no address». */
    private fun has(name: String, type: Int): Boolean {
        repeat(4) {
            val answer = shell("sh $ASK $name $type").filter { it.isLetterOrDigit() }.chunked(2).mapNotNull { it.toIntOrNull(16) }
            if (answer.size < 12 || answer[3] and 15 != 0) return@repeat
            var at = 12
            fun skipName() { while (answer[at] != 0 && answer[at] < 0xC0) at += answer[at] + 1; at += if (answer[at] == 0) 1 else 2 }
            skipName()
            at += 4
            repeat(answer[6] * 256 + answer[7]) {
                skipName()
                if (answer[at] * 256 + answer[at + 1] == type) return true
                at += 10 + answer[at + 8] * 256 + answer[at + 9]
            }
            return false
        }
        error("no answer for $name type $type")
    }

    private companion object {
        const val BODY = "/data/local/tmp/kvn-test-sub-body"
        const val NAIVE = "/data/local/tmp/kvn-test-naive-key"
        const val ASK = "/data/local/tmp/kvn-dns-ask.sh"
        const val RACE = "/data/local/tmp/kvn-dns-race.sh"
    }
}
