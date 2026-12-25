package io.github.zapretkvn.android.vpn

import android.Manifest
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.diagnostics.VpnTestHooks
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.importer.SubscriptionSource
import io.github.zapretkvn.android.config.WarpEdges
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileMetadata
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import io.github.zapretkvn.android.config.WarpAccountRegistration
import io.github.zapretkvn.android.config.WarpHopSuspension
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The WARP entry hop on the REAL servers of the vpnbot test person, through the real libbox service (owner decisions
 * 2026-11-25/26: the hop carries every protocol, tests run on real data only).
 *
 * The test person's file is pushed to `/data/local/tmp/kvn-test-subscription` (`adb push`); without it the tests skip.
 * The app's own importer turns the live subscriptions into profiles. Each test starts the real service with the hop on
 * for the `com.android.shell` user (an app cannot route its own package through its own VPN) and asks an echo service
 * which address the internet sees: it must be the address of OUR server, not the emulator's own, and the core's log
 * must show the connection to that server leaving through the WARP endpoint. Nothing is printed except counts.
 */
@RunWith(AndroidJUnit4::class)
class WarpEntryRealServersInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private val shippedAccountFile = File(context.filesDir, "warp-entry-profile.json")
    private var profile: ProfileMetadata? = null

    @Before
    fun allowVpn() {
        assumeTrue("no real test subscription on the device (adb push to $SUBSCRIPTION)", subscription() != null)
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        }
        File(shippedAccountFile.path + ".edge").delete()
    }

    @After
    fun stopAndClean() {
        runBlocking {
            container.uiSettingsStore.setWarpEntryHop(false)
            container.vpnController.setDiagnosticsVisible(false)
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) stopVpn()
            profile?.let { container.profileStore.delete(it.id) }
        }
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    @Test
    fun aRealVlessServerAnswersThroughTheHop() = runBlocking {
        val servers = servers("vless_subscription_url")
        assertTrue("the test person has VLESS servers", servers.isNotEmpty())
        assertAnyAnswersThroughTheHop(servers.map { ManagedProfileFactory.subscription(listOf(it)) })
    }

    @Test
    fun aRealHysteria2ServerAnswersThroughTheHop() = runBlocking {
        val servers = servers("hysteria2_subscription_url")
        assertTrue("the test person has Hysteria2 servers", servers.isNotEmpty())
        assertAnyAnswersThroughTheHop(servers.map { ManagedProfileFactory.subscription(listOf(it)) })
    }

    @Test
    fun theRealAmneziaWgServerAnswersThroughTheHop() = runBlocking {
        val conf = JSONObject(subscription()!!).getString("awg_conf")
        val candidate = ImportParser.parse(conf, ProfileSource.Link) as ImportCandidate.WireGuard
        assertAnyAnswersThroughTheHop(listOf(candidate.json))
    }

    /** Straight to the servers, without the hop: the socket of the first handshake may be replaced now (core patch 0057), and every new one has to be protected. */
    @Test
    fun theRealAmneziaWgServersAnswerWithoutTheHop() = runBlocking {
        val echo = resolveEchoAddress()
        val direct = egressIp(echo)
        assertTrue("no direct internet to compare with", direct.isNotEmpty())
        container.appSelectionStore.replaceAllowlist(setOf(SHELL_PACKAGE))
        container.uiSettingsStore.setWarpEntryHop(false)
        val all = JSONObject(subscription()!!)
        val results = listOf("awg_conf", "awg_conf_rusina", "awg_conf_finohost", "awg_conf_cluk").filter { all.optString(it).isNotEmpty() }.map { key ->
            answers((ImportParser.parse(all.getString(key), ProfileSource.Link) as ImportCandidate.WireGuard).json, echo, direct)
        }
        println("AmneziaWG without the hop: answered ${results.count { it }} of ${results.size}")
        assertTrue("no AmneziaWG server answered", results.any { it })
    }

    /**
     * The owner's field case (2026-11-27, 0.6.64 on mobile data): the provider blocks the registration at the Cloudflare API,
     * so no account can be made directly. The connect must go on without the hop, register both accounts THROUGH the VPN and
     * restart with the hop, by itself. The host drops TCP 443 to the API addresses for this run (`android-viavpn-e2e.sh`),
     * which is what the provider does; the VPN server reaches the API from its own network. The test proves the whole chain
     * on real servers and the real API; that a real provider behaves like the drop is proven only on the owner's phone.
     */
    @Test
    fun theAccountsAreRegisteredThroughTheVpnWhenTheApiIsBlocked() = runBlocking {
        assumeTrue("the host must drop the API (run through android-viavpn-e2e.sh)", System.getenv("KVN_API_BLOCKED") == "1" || shell("cat /data/local/tmp/kvn-api-blocked") == "1")
        val servers = servers("vless_subscription_url").map { ManagedProfileFactory.subscription(listOf(it)) }
        val echo = resolveEchoAddress()
        val direct = egressIp(echo)
        assertTrue("no direct internet to compare with", direct.isNotEmpty())
        container.appSelectionStore.replaceAllowlist(setOf(SHELL_PACKAGE))
        // the precondition: the API really is unreachable from here
        val probe = File(context.cacheDir, "warp-probe-account.json").also { it.delete() }
        val directly = WarpAccountRegistration.ensureAccount(probe, timeoutMs = 4_000, budgetMs = 10_000)
        probe.delete()
        assumeTrue("the API is reachable directly: the block is not in force", !directly.ok)
        container.uiSettingsStore.setWarpEntryHop(false)
        var working: String? = null
        for (raw in servers.take(5)) {
            if (answers(raw, echo, direct)) {
                working = raw
                break
            }
        }
        assumeTrue("no real server answers from this device even without the hop: unproven here", working != null)
        listOf("", ".masque", ".edge").forEach { File(shippedAccountFile.path + it).delete() }
        container.uiSettingsStore.setWarpEntryHop(true)
        container.vpnController.setDiagnosticsVisible(true)
        container.profileStore.initialize()
        profile = container.profileStore.create(name = "WARP api blocked", rawJson = working!!, source = ProfileSource.RawJson)
        assertTrue("the connect without the hop did not come up", tryStart())
        val masque = File(shippedAccountFile.path + ".masque")
        val deadline = System.currentTimeMillis() + 150_000
        var viaHop = false
        while (System.currentTimeMillis() < deadline && !viaHop) {
            delay(3_000)
            egressIp(echo)
            viaHop = shippedAccountFile.exists() && masque.exists() &&
                coreMessages().any { "warp[kvn-warp-entry]" in it && "outbound" in it && "connection to" in it }
        }
        assertTrue(
            "accounts: wireguard=${shippedAccountFile.exists()} masque=${masque.exists()}; the connect did not restart through the hop${hopLog()}",
            viaHop,
        )
    }

    /**
     * The delivery of 2026-11-27 on the real service (released 0.6.70/0.6.71): the test person's live subscription carries
     * `zapret-warp-account` and `zapret-warp-edges`. The host drops the Cloudflare API (`android-delivery-e2e.sh`), the
     * device has NO account, the app's own fetcher downloads the subscription exactly as the user's refresh does, and the
     * files of the account and of the edge list must appear; then the connect must go through the hop with that
     * delivered account (the API is unreachable, so nothing else could have made it). Only sizes are asserted.
     */
    @Test
    fun theAccountAndTheEdgeListComeFromTheSubscriptionWhenTheApiIsBlocked() = runBlocking {
        assumeTrue("the host must drop the API (run through android-delivery-e2e.sh)", shell("cat /data/local/tmp/kvn-api-blocked") == "1")
        val url = JSONObject(subscription()!!).getString("vless_subscription_url")
        val probe = File(context.cacheDir, "warp-probe-account.json").also { it.delete() }
        val directly = WarpAccountRegistration.ensureAccount(probe, timeoutMs = 4_000, budgetMs = 10_000)
        probe.delete()
        assumeTrue("the API is reachable directly: the block is not in force", !directly.ok)
        listOf("", ".masque", ".edge", ".edges", ".delivered").forEach { File(shippedAccountFile.path + it).delete() }
        withContext(Dispatchers.IO) { container.subscriptionFetcher.fetch(SubscriptionSource(url)) }
        val masque = File(shippedAccountFile.path + ".masque")
        val edges = WarpEdges.fileFor(shippedAccountFile)
        assertTrue(
            "the subscription did not deliver the account: wireguard=${shippedAccountFile.exists()} masque=${masque.exists()} edges=${edges.exists()}",
            shippedAccountFile.length() > 200 && masque.length() > 200,
        )
        assertTrue("the subscription did not deliver the edge list", edges.exists() && edges.length() > 20)
        val servers = servers("vless_subscription_url").map { ManagedProfileFactory.subscription(listOf(it)) }
        val echo = resolveEchoAddress()
        val direct = egressIp(echo)
        assertTrue("no direct internet to compare with", direct.isNotEmpty())
        container.appSelectionStore.replaceAllowlist(setOf(SHELL_PACKAGE))
        container.uiSettingsStore.setWarpEntryHop(false)
        var working: String? = null
        for (raw in servers.take(5)) {
            if (answers(raw, echo, direct)) {
                working = raw
                break
            }
        }
        assumeTrue("no real server answers from this device even without the hop: unproven here", working != null)
        container.uiSettingsStore.setWarpEntryHop(true)
        container.vpnController.setDiagnosticsVisible(true)
        container.profileStore.initialize()
        profile = container.profileStore.create(name = "WARP delivered", rawJson = working!!, source = ProfileSource.RawJson)
        assertTrue("the connect did not come up", tryStart(timeoutMillis = 120_000))
        val deadline = System.currentTimeMillis() + 120_000
        var viaHop = false
        while (System.currentTimeMillis() < deadline && !viaHop) {
            delay(3_000)
            egressIp(echo)
            viaHop = coreMessages().any { "warp[kvn-warp-entry]" in it && "outbound" in it && "connection to" in it }
        }
        assertTrue("the delivered account did not carry the hop${hopLog()}", viaHop)
    }

    /**
     * The owner's second field case (2026-11-27, 0.6.65 on mobile data): the accounts exist, but the WARP tunnel carries
     * nothing (WireGuard dies after its handshake, every MASQUE candidate is silent) and the connect was refused although the
     * server is reachable without the entry. The host drops every WARP path for this run (`android-deadhop-e2e.sh`): the
     * connect must come up WITHOUT the entry by itself, say so, and pause the entry on this network.
     */
    @Test
    fun aDeadHopFallsBackToTheServerWithoutIt() = runBlocking {
        assumeTrue("the host must drop the WARP paths (run through android-deadhop-e2e.sh)", shell("cat /data/local/tmp/kvn-hop-dead") == "1")
        val servers = servers("vless_subscription_url").map { ManagedProfileFactory.subscription(listOf(it)) }
        val echo = resolveEchoAddress()
        val direct = egressIp(echo)
        assertTrue("no direct internet to compare with", direct.isNotEmpty())
        container.appSelectionStore.replaceAllowlist(setOf(SHELL_PACKAGE))
        container.uiSettingsStore.setWarpEntryHop(false)
        var working: String? = null
        for (raw in servers.take(5)) {
            if (answers(raw, echo, direct)) {
                working = raw
                break
            }
        }
        assumeTrue("no real server answers from this device even without the hop: unproven here", working != null)
        WarpHopSuspension.clear()
        container.uiSettingsStore.setWarpEntryHop(true)
        container.vpnController.setDiagnosticsVisible(true)
        container.profileStore.initialize()
        profile = container.profileStore.create(name = "WARP dead hop", rawJson = working!!, source = ProfileSource.RawJson)
        assertTrue("the connect did not come up at all with a dead hop", tryStart(timeoutMillis = 150_000))
        val seen = awaitEgressChange(echo, direct)
        assertTrue("the connect is up but the internet does not see our server${hopLog()}", seen.isNotEmpty())
        assertTrue("the entry was not paused after the fallback", WarpHopSuspension.active(null))
    }

    /**
     * Owner request 2026-11-28 (the WARP edge scan, core patch 0035): the host drops every UDP packet to the account's block and
     * the fixed alternates (`android-scan-e2e.sh`), and the real service still brings a real server up through the hop, over a
     * WireGuard edge that the core's scan found with real handshakes on a protected socket (not over MASQUE).
     */
    @Test
    fun aScannedEdgeCarriesTheHopWhenTheFixedEdgesAreDropped() = runBlocking {
        assumeTrue("the host must drop the fixed WARP edges (run through android-scan-e2e.sh)", shell("cat /data/local/tmp/kvn-hop-scan") == "1")
        assertAnyAnswersThroughTheHop(servers("vless_subscription_url").map { ManagedProfileFactory.subscription(listOf(it)) })
        val log = coreMessages()
        assertTrue("the scan did not run${hopLog()}", log.any { "WARP scan: " in it && "edges answered" in it })
        assertTrue("the hop came up over MASQUE, not over a scanned edge${hopLog()}", log.none { "WARP tunnel answered at masque" in it })
    }

    /**
     * WireGuard is cut (the emulator drops every UDP packet to Cloudflare's WARP blocks, which also cuts MASQUE over QUIC): the hop
     * must come up over MASQUE on TCP 443 and carry a real server. From the port to the 1.14 core until 0048 no MASQUE candidate
     * could be built and the hop stayed dead in such a network; only journals from the field showed it.
     */
    @Test
    fun theHopComesUpOverMasqueWhenWireGuardIsCut() = runBlocking {
        assumeTrue("the emulator must drop UDP to the WARP blocks (kvn-hop-masque)", shell("cat /data/local/tmp/kvn-hop-masque") == "1")
        assertAnyAnswersThroughTheHop(servers("vless_subscription_url").map { ManagedProfileFactory.subscription(listOf(it)) })
        val log = coreMessages()
        assertTrue("no MASQUE candidate answered${hopLog()}", log.any { "WARP tunnel answered at masque-http2" in it })
        assertTrue("a candidate did not build${hopLog()}", log.none { "did not build" in it || "has no lifecycle" in it })
    }

    /** The fresh body the other live tests use (`kvn-test-sub-body`) comes first: the test person's own key can be out of date. */
    private fun servers(key: String) = (ImportParser.parse(
        shell("cat $SUBSCRIPTION_BODY").takeIf { key == "vless_subscription_url" && it.length > 100 }
            ?: fetch(JSONObject(subscription()!!).getString(key)),
        ProfileSource.Url,
    ) as ImportCandidate.Managed).servers

    /**
     * A control first: without the hop, the first server that answers from this device is the one that proves anything
     * (servers may be down, or unreachable from the emulator's network, for reasons that have nothing to do with the hop).
     * Then that very server must answer with the hop on, and the core's log must show the connection leaving through it.
     */
    private suspend fun assertAnyAnswersThroughTheHop(profiles: List<String>) {
        val echo = resolveEchoAddress()
        val direct = egressIp(echo)
        assertTrue("no direct internet to compare with", direct.isNotEmpty())
        container.appSelectionStore.replaceAllowlist(setOf(SHELL_PACKAGE))
        container.uiSettingsStore.setWarpEntryHop(false)
        var working: String? = null
        for (raw in profiles.take(5)) {
            if (answers(raw, echo, direct)) {
                working = raw
                break
            }
        }
        assumeTrue("no real server of this kind answers from this device even without the hop: unproven here", working != null)
        container.uiSettingsStore.setWarpEntryHop(true)
        container.vpnController.setDiagnosticsVisible(true)
        val through = answers(working!!, echo, direct)
        assertTrue("a server that answers directly did not answer through the hop${hopLog()}", through)
        assertTrue(
            "the connection to the server did not leave through the WARP endpoint${hopLog()}",
            coreMessages().any { "warp[kvn-warp-entry]" in it && "outbound" in it && "connection to" in it },
        )
    }

    /** Starts the service on this profile and reports whether the internet then sees an address other than [direct]. */
    private suspend fun answers(raw: String, echo: String, direct: String): Boolean {
        container.profileStore.initialize()
        profile = container.profileStore.create(name = "WARP real server", rawJson = raw, source = ProfileSource.RawJson)
        val created = profile
        try {
            if (!tryStart()) return false
            val seen = awaitEgressChange(echo, direct)
            stopVpn()
            return seen.isNotEmpty()
        } finally {
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) stopVpn()
            created?.let { container.profileStore.delete(it.id) }
            profile = null
        }
    }

    private suspend fun tryStart(timeoutMillis: Long = 30_000): Boolean {
        VpnTestHooks.succeedNextHealthCheck()
        val before = container.vpnController.state.value
        container.vpnController.start(checkNotNull(profile).id)
        val state = withTimeout(timeoutMillis) {
            container.vpnController.state.first {
                it != before && (it is VpnConnectionState.Connected || it is VpnConnectionState.Error)
            }
        }
        return state is VpnConnectionState.Connected
    }

    private suspend fun stopVpn() {
        container.vpnController.stop()
        withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
        withTimeout(10_000) { while (hasVpnNetwork()) delay(50) }
    }

    private suspend fun awaitEgressChange(echo: String, direct: String): String {
        var through = ""
        val deadline = System.currentTimeMillis() + 25_000
        while (System.currentTimeMillis() < deadline && (through.isEmpty() || through == direct)) {
            through = egressIp(echo)
            if (through.isEmpty() || through == direct) delay(2_000)
        }
        return if (through == direct) "" else through
    }

    private fun resolveEchoAddress(): String =
        InetAddress.getAllByName(ECHO_HOST).first { it is Inet4Address }.hostAddress!!

    /** The address the internet sees, from Cloudflare's trace page: our servers refuse the «what is my IP» sites (2026-12-22). */
    private fun egressIp(echo: String): String = shell(
        "sh -c (printf\${IFS}'GET\\040/cdn-cgi/trace\\040HTTP/1.1\\r\\nHost:\\040$ECHO_HOST\\r\\nUser-Agent:\\040curl/8.5.0\\r\\nAccept:\\040*/*\\r\\nConnection:\\040close\\r\\n\\r\\n';sleep\${IFS}4)" +
            "|nc\${IFS}-w\${IFS}8\${IFS}$echo\${IFS}80",
    ).lines().map(String::trim).firstOrNull { it.startsWith("ip=") }?.removePrefix("ip=")?.takeIf { it.matches(Regex("[0-9a-fA-F:.]{7,45}")) }.orEmpty()

    private fun coreMessages(): List<String> = container.vpnController.diagnostics.value.coreLogs.map { it.message }

    /** Only the hop's own lines, with every address taken out: failure messages must not print servers. */
    private fun hopLog(): String = "\ncore log:\n" + coreMessages()
        .filter { "warp" in it.lowercase() && "uapi:" !in it && "routine:" !in it }
        .takeLast(15)
        .joinToString("\n") { it.replace(Regex("[0-9a-fA-F:.]{7,}|[\\w-]+(\\.[\\w-]+){2,}"), "<x>") }

    private fun fetch(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.setRequestProperty("User-Agent", "ZapretKVN")
        connection.connectTimeout = 30_000
        connection.readTimeout = 30_000
        return connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun subscription(): String? = shell("cat $SUBSCRIPTION").takeIf { it.startsWith("{") }

    @Suppress("DEPRECATION")
    private fun hasVpnNetwork(): Boolean {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        return connectivity.allNetworks.any { network ->
            connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand(command)
            .use { descriptor ->
                FileInputStream(descriptor.fileDescriptor).use { input ->
                    input.readBytes().toString(Charsets.UTF_8).trim()
                }
            }

    private companion object {
        const val SHELL_PACKAGE = "com.android.shell"
        const val ECHO_HOST = "www.cloudflare.com"
        const val SUBSCRIPTION = "/data/local/tmp/kvn-test-subscription"
        const val SUBSCRIPTION_BODY = "/data/local/tmp/kvn-test-sub-body"
    }
}
