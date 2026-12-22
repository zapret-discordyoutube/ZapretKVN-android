package io.github.zapretkvn.android.link

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import io.github.zapretkvn.android.vpn.VpnConnectionState
import io.github.zapretkvn.devicelink.LinkRefusedException
import java.io.FileInputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The link of the app on a real Android against the real hub of the Windows program (DeviceLinkHostTests with KVN_LINK_HOST_FILE): the key of
 * AndroidKeyStore in TLS, the sockets, the pairing by the code of the PC, commands both ways. Runs only with `-e linkInvite <text of the QR code>`.
 */
@RunWith(AndroidJUnit4::class)
class DeviceLinkInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val container = (instrumentation.targetContext.applicationContext as ZapretApplication).container
    private val link = container.deviceLink

    private fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command).use { fd ->
        FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
    }

    /** The PC gives this phone a command: the test host passes on what it is asked to. */
    private fun pc(method: String, vararg args: Pair<String, JsonElement>): JsonObject =
        link.askForTest("share.login", JsonObject(mapOf("ask" to JsonPrimitive(method), "args" to JsonObject(args.toMap())))) as JsonObject

    private fun host(what: String) = (link.askForTest("share.login", JsonObject(mapOf(what to JsonPrimitive(true)))) as JsonObject).getValue(what)
    private fun JsonObject.word(key: String) = (this[key] as? JsonPrimitive)?.content

    private suspend fun pair(invite: String): String {
        link.setPageOpen(true)
        assertTrue(link.pairByCode(invite))
        val paired = withTimeout(20_000) { link.state.first { it.online.isNotEmpty() || it.message != null } }
        assertEquals(paired.message, 1, paired.online.size)
        link.consumeMessage()
        return paired.online.single()
    }

    /**
     * The PC turns the VPN of this phone on, changes its server and turns it off, on real servers (the recorded body of the test subscription in
     * `/data/local/tmp/kvn-test-sub-body`). With the VPN on the old connection lives and a new one can be made: both stand outside our own VPN.
     */
    @Test
    fun thePcRunsTheVpnOfThisPhone() = runBlocking {
        val invite = InstrumentationRegistry.getArguments().getString("linkInvite")
        val body = shell("cat /data/local/tmp/kvn-test-sub-body")
        assumeTrue("no PC named or no real subscription", invite != null && body.length > 100)
        val text = if ("://" in body) body else String(android.util.Base64.decode(body, android.util.Base64.DEFAULT))
        val servers = (ImportParser.parse(text, ProfileSource.Url) as ImportCandidate.Managed).servers.take(8)
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        container.profileStore.initialize()
        val profile = container.profileStore.create("Подписка", ManagedProfileFactory.subscription(servers), ProfileSource.RawJson)
        container.uiSettingsStore.setActiveProfile(profile.id)
        val vpn = container.vpnController
        try {
            shell("appops set ${instrumentation.targetContext.packageName} ACTIVATE_VPN default")
            var id = pair(invite!!)
            val list = pc("servers.list")
            val ids = (list["servers"] as JsonArray).map { (it as JsonObject).word("id")!! }
            assertEquals(servers.size, ids.size)
            assertEquals("consent", (runCatching { pc("vpn.on") }.exceptionOrNull() as? LinkRefusedException)?.code)
            shell("appops set ${instrumentation.targetContext.packageName} ACTIVATE_VPN allow")

            // the first servers of a live subscription may be down: the PC picks the next one
            var up: String? = null
            for (server in ids) {
                withTimeout(15_000) { link.state.first { id in it.online } }
                pc("vpn.on", "server" to JsonPrimitive(server))
                android.util.Log.i("DeviceLinkTest", "the PC has asked for server ${ids.indexOf(server) + 1}")
                val state = withTimeout(90_000) { vpn.state.first { it is VpnConnectionState.Connected || it is VpnConnectionState.Error } }
                android.util.Log.i("DeviceLinkTest", "state ${state.javaClass.simpleName}, on line ${link.state.value.online.size}")
                if (state is VpnConnectionState.Connected) { up = server; break }
            }
            assertNotNull("no server came up", up)
            withTimeout(15_000) { link.state.first { id in it.online } }
            val on = pc("state.get")
            assertEquals("on", on.word("vpn"))
            assertEquals(up, (on["server"] as JsonObject).word("id"))

            // a new connection made while the VPN is on
            val again = (host("invite") as JsonPrimitive).content.replace(Regex("a=[^&]*"), "a=10.0.2.2")
            link.forget(id)
            withTimeout(10_000) { link.state.first { it.online.isEmpty() && it.peers.isEmpty() } }
            id = pair(again)

            pc("state.watch", "on" to JsonPrimitive(true))
            delay(7_000)
            val told = (host("live") as JsonPrimitive).content.toInt()
            assertTrue("the speed was told $told times", told >= 2)

            val other = ids.first { it != up }
            pc("server.select", "server" to JsonPrimitive(other))
            withTimeout(30_000) { while ((pc("state.get")["server"] as? JsonObject)?.word("id") != other) delay(500) }

            pc("vpn.off")
            withTimeout(20_000) { vpn.state.first { it is VpnConnectionState.Stopped } }
            withTimeout(15_000) { link.state.first { id in it.online } }
            assertEquals("off", pc("state.get").word("vpn"))
            link.forget(id)
        } finally {
            if (vpn.state.value !is VpnConnectionState.Stopped) vpn.stop()
            link.setPageOpen(false)
            container.profileStore.delete(profile.id)
            shell("appops set ${instrumentation.targetContext.packageName} ACTIVATE_VPN default")
        }
    }

    @Test
    fun pairsWithTheRealPcAndCommandsBothWays() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        val invite = arguments.getString("linkInvite")
        assumeTrue("no PC named", invite != null)
        link.setPageOpen(true)
        assertTrue(link.pairByCode(invite!!))
        val paired = withTimeout(20_000) { link.state.first { it.online.isNotEmpty() || it.message != null } }
        assertEquals(paired.message, 1, paired.online.size)
        val id = paired.online.single()
        val seen = withTimeout(10_000) { link.state.first { it.remote != null && it.servers != null } }
        assertEquals(id, seen.picked)
        assertEquals(JsonPrimitive("on"), seen.remote!!["vpn"])

        // what this phone says of itself when the PC asks
        val answer = link.askForTest("ping.start") as JsonObject
        val phone = answer["phone"] as JsonObject
        assertNotNull(phone["vpn"])
        assertEquals(JsonPrimitive(true), phone["control"])
        assertNotNull((answer["servers"] as JsonObject)["servers"])
        // the PC names a server this phone does not have
        val refused = runCatching { link.askForTest("vpn.on") }.exceptionOrNull()
        assertTrue(refused.toString(), refused is LinkRefusedException)
        if (arguments.getString("linkKeep") == null) link.forget(id)
        link.setPageOpen(false)
    }
}
