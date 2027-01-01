package io.github.zapretkvn.android.vpn

import android.Manifest
import android.content.Context
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A start whose first connections to the entry fall silent for good, as on every third phone (owner 2027-01-01): real lines, and the firewall of the emulator marks the
 * connections opened in the first 2.5 s of a start and drops what they send (`hello`: everything over 200 bytes) or what they get after the handshake (`data`: everything over 1000 bytes
 * of the server). Later connections are not touched. Rooted emulator only, `-e kvnHung 1`. Says the kind of the line and milliseconds, never a name or an address.
 */
@RunWith(AndroidJUnit4::class)
class HungStartLiveInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd -> FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() } }
    private fun rule(text: String) = shell("su 0 iptables -w -t mangle $text")
    private fun clear() {
        rule("-F OUTPUT")
        rule("-F INPUT")
    }

    private suspend fun start(id: String): String {
        val began = System.nanoTime()
        container.vpnController.start(id)
        val end = withTimeout(150_000) { container.vpnController.state.first { it is VpnConnectionState.Connected || it is VpnConnectionState.Error } }
        return "${if (end is VpnConnectionState.Connected) "ok" else "ERROR " + (end as VpnConnectionState.Error).code} ${(System.nanoTime() - began) / 1_000_000} ms"
    }

    private suspend fun stop() {
        container.vpnController.stop()
        withTimeout(30_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
        delay(1_500)
    }

    @Test
    fun hungStarts() = runBlocking {
        assumeTrue("run by hand", InstrumentationRegistry.getArguments().getString("kvnHung") == "1")
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        container.profileStore.initialize()
        val person = JSONObject(shell("cat /data/local/tmp/kvn-test-subscription"))
        fun transport(outbound: JsonObject) = ((outbound["transport"] as? JsonObject)?.get("type") as? JsonPrimitive)?.content.orEmpty()
        val vless = (ImportParser.parse(fetch(person.getString("vless_subscription_url")), ProfileSource.Url) as ImportCandidate.Managed).servers
        val naive = (ImportParser.parse(fetch(person.getString("naive_subscription_url")), ProfileSource.Url) as ImportCandidate.Managed).servers
        val lines = listOf("gRPC" to vless.filter { transport(it.outbound) == "grpc" }, "WebSocket" to vless.filter { transport(it.outbound) == "ws" }, "NaiveProxy" to naive)
        try {
            for ((kind, all) in lines) {
                var good: String? = null
                for (server in all.filterIndexed { index, _ -> index % 23 == 7 }.take(8)) {   // the same lines for both versions
                       // a line that works, and its address is remembered now
                    val made = container.profileStore.create(name = "hung", rawJson = ManagedProfileFactory.subscription(listOf(server)), source = ProfileSource.RawJson)
                    val said = start(made.id)
                    stop()
                    if (said.startsWith("ok")) {
                        Log.i("HungStart", "$kind usual: $said")
                        good = made.id
                        break
                    }
                    container.profileStore.delete(made.id)
                }
                val id = good ?: continue
                for (how in listOf("hello", "data")) repeat(3) {
                    clear()
                    rule("-A OUTPUT -p tcp --dport 443 -m conntrack --ctstate NEW -j CONNMARK --set-mark 7")
                    if (how == "hello") rule("-A OUTPUT -p tcp -m connmark --mark 7 -m length --length 200:65535 -j DROP") else rule("-A INPUT -p tcp -m connmark --mark 7 -m connbytes --connbytes 5000: --connbytes-dir reply --connbytes-mode bytes -j DROP")
                    val open = launch {
                        container.vpnController.state.first { (it as? VpnConnectionState.Starting)?.message?.contains("DNS и HTTPS") == true }
                        delay(2_500)
                        rule("-D OUTPUT 1")
                    }
                    Log.i("HungStart", "$kind hung after $how: ${start(id)}")
                    open.cancel()
                    clear()
                    stop()
                }
                container.profileStore.delete(id)
            }
        } finally {
            clear()
        }
    }

    private fun fetch(url: String): String = (URL(url).openConnection() as HttpURLConnection).run {
        setRequestProperty("User-Agent", "zapret-kvn/0.8.5")
        inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
    }
}
