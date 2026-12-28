package io.github.zapretkvn.android.importer

import io.github.zapretkvn.android.config.NaiveRuntimeOutbound
import io.github.zapretkvn.android.config.ParsedConfig
import io.github.zapretkvn.android.config.RealSubscription
import io.github.zapretkvn.android.config.RuntimeConfigBuilder
import io.github.zapretkvn.android.config.RuntimeConfigOptions
import io.github.zapretkvn.android.config.RuntimeConfigResult
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NaiveProxy keys (owner decision 2026-11-27): the stock naive client owns the protocol; sing-box never translates it.
 * Uses the real canary key when this machine has it (`/root/.config/kvn-test-naive-key-android` or
 * `KVN_TEST_NAIVE_KEY`), else the contract line of the bot. The live run is the instrumented test on the emulator.
 */
class NaiveImportTest {
    private val contract = "naive+https://k-7f3a:Q2xpZW50U2VjcmV0MDEyMzQ1Njc4OQ@q417.ru1.example.com:443" +
        "?insecure-concurrency=2#%F0%9F%87%A9%F0%9F%87%AA%20Germany"

    private val line: String by lazy { RealSubscription.naiveKeyLines?.firstOrNull() ?: contract }

    private fun managed(input: String = line) = ImportParser.parse(input, ProfileSource.Link) as ImportCandidate.Managed

    @Test
    fun `a key becomes a naive server owned by the stock client`() {
        val candidate = managed()
        val outbound = candidate.servers.single().outbound
        assertEquals("naive", outbound["type"]?.jsonPrimitive?.content)
        assertTrue(outbound.containsKey("username"))
        assertFalse("the path of the client is runtime-only", outbound.containsKey("executable_path"))
    }

    @Test
    fun `pasted text with a note and a subscription line both find the key`() {
        assertEquals(1, managed("заметка\n$line\n").servers.size)
        assertEquals(1, ImportParser.parse(line, ProfileSource.Subscription).let { (it as ImportCandidate.Managed).servers.size })
    }

    @Test
    fun `a base64 subscription list carries naive lines next to the other protocols`() {
        // The shape of the bot's subscription: Base64 of a URI list, one line per key (the secrets are placeholders of the right length).
        val naiveOne = "naive+https://k-7f3a:Q2xpZW50U2VjcmV0MDEyMzQ1Njc4OQ@q417.ru1.example.com:443" +
            "?insecure-concurrency=2#%F0%9F%87%B7%F0%9F%87%BA%20Alpha%20%C2%B7%20Naive%20%C2%B7%20V1"
        val naiveTwo = "naive+https://k-7f3b:Q2xpZW50U2VjcmV0MDEyMzQ1Njc4QQ@q418.de1.example.com:443#%F0%9F%87%A9%F0%9F%87%AA%20Beta"
        val vless = "vless://11111111-2222-3333-4444-555555555555@v.example.com:443?security=tls&type=tcp#vless-one"
        val list = listOf(vless, naiveOne, naiveTwo).joinToString("\n") + "\n"
        val body = java.util.Base64.getEncoder().encodeToString(list.toByteArray())

        for ((label, text) in listOf("plain" to list, "base64" to body)) {
            val candidate = ImportParser.parse(text, ProfileSource.Subscription) as ImportCandidate.Managed
            val types = candidate.servers.map { it.outbound["type"]?.jsonPrimitive?.content }
            assertEquals("$label: $types", listOf("vless", "naive", "naive"), types)
        }
    }

    @Test
    fun `a bad naive line in a list does not take the other keys with it`() {
        val good = "naive+https://k-7f3b:Q2xpZW50U2VjcmV0MDEyMzQ1Njc4QQ@q418.de1.example.com:443#Beta"
        val quicLine = "naive+quic://a:Q2xpZW50U2VjcmV0MDEyMzQ1Njc4OQ@h.example.com:443#quic"
        val candidate = ImportParser.parse("$quicLine\n$good\n", ProfileSource.Subscription) as ImportCandidate.Managed
        // the good key is imported and the bad one is reported, never silently dropped and never taking the list down
        assertEquals(1, candidate.servers.size)
        assertEquals(1, candidate.importWarnings.size)
    }

    @Test
    fun `a bad key is a clear import error without the secret`() {
        val bad = "naive+https://a:Q2xpZW50U2VjcmV0MDEyMzQ1Njc4OQ@localhost:443#n"
        val error = runCatching { ImportParser.parse(bad, ProfileSource.Link) }.exceptionOrNull()
        assertTrue(error is ImportException)
        assertFalse(error!!.message.orEmpty().contains("Q2xpZW50U2VjcmV0MDEyMzQ1Njc4OQ"))
    }

    @Test
    fun `a concurrency above the advice is warned about in the preview`() {
        val secret = "Q2xpZW50U2VjcmV0MDEyMzQ1Njc4OQ"
        val candidate = managed("naive+https://a:$secret@h.example.com?insecure-concurrency=9#n")
        assertTrue(candidate.servers.single().importWarnings.isNotEmpty() || candidate.importWarnings.isNotEmpty())
    }

    @Test
    fun `the runtime copy gets the client path and the stored profile never does`() {
        val stored = ManagedProfileFactory.subscription(managed().servers)
        assertFalse(stored.contains("executable_path"))
        val withPath = RuntimeConfigBuilder.build(
            ParsedConfig.parse(stored), options = RuntimeConfigOptions(naiveExecutablePath = "/data/app/lib/arm64/libnaive.so"),
        )
        val ready = withPath as? RuntimeConfigResult.Ready ?: error("expected a runtime config, got $withPath")
        val naive = (ParsedConfig.parse(ready.json).root!!["outbounds"] as JsonArray)
            .map { it as JsonObject }.single { it["type"]?.jsonPrimitive?.content == "naive" }
        assertEquals("/data/app/lib/arm64/libnaive.so", naive["executable_path"]?.jsonPrimitive?.content)
    }

    @Test
    fun `the client's own config file and a key without a name become servers`() {
        val config = ImportParser.parse("{\n \"listen\": \"socks://127.0.0.1:1080\",\n \"proxy\": \"https://u:p%40ss@h.example.com\"\n}", ProfileSource.File)
        val server = (config as ImportCandidate.Managed).servers.single()
        assertEquals("p@ss", server.outbound["password"]?.jsonPrimitive?.content)
        assertEquals("NaiveProxy 1", managed("naive+https://u:p@h.example.com").servers.single().displayName)
        val quic = runCatching { managed("naive+quic://u:p@h.example.com") }.exceptionOrNull()
        assertTrue(quic?.message.orEmpty(), quic is ImportException && "QUIC" in quic.message.orEmpty())
    }

    @Test
    fun `the runtime copy is what the core and the client accept`() {
        val path = "/data/app/lib/arm64/libnaive.so"
        val stored = Json.parseToJsonElement(
            """{"type":"naive","tag":"a","server":"H.example.com","server_port":443,"username":"us@er","password":"p:a/s s%",""" +
                """"udp_over_tcp":true,"detour":"hop","tls":{"enabled":true,"server_name":"h.example.com"}}""",
        ).jsonObject
        val ready = NaiveRuntimeOutbound.of(stored, path)
        // the core puts them into a URL as they are; TLS belongs to the client and the core refuses the field
        assertEquals("us%40er", ready["username"]?.jsonPrimitive?.content)
        assertEquals("p%3Aa%2Fs%20s%25", ready["password"]?.jsonPrimitive?.content)
        assertEquals("h.example.com", ready["server"]?.jsonPrimitive?.content)
        assertEquals(setOf("type", "tag", "server", "server_port", "username", "password", "detour", "executable_path"), ready.keys)
        assertEquals("a copy fed back in is not encoded twice", ready, NaiveRuntimeOutbound.of(ready, path))
        val packets = NaiveRuntimeOutbound.of(stored, path, takesPackets = true)
        assertEquals("only the word of the service switches UDP on", JsonObject(ready + ("udp_over_tcp" to Json.parseToJsonElement("""{"enabled":true,"version":2}"""))), packets)
        assertEquals(packets, NaiveRuntimeOutbound.of(packets, path, takesPackets = true))
        val root = JsonObject(mapOf("outbounds" to JsonArray(listOf(stored, Json.parseToJsonElement("""{"type":"direct","tag":"d"}""")))))
        val seen = (NaiveRuntimeOutbound.checkedCopy(root)!!["outbounds"] as JsonArray).map { it.jsonObject }
        assertEquals("the check of a saved profile sees the same server, without the path", JsonObject(ready - "executable_path"), seen[0])
        assertEquals(null, NaiveRuntimeOutbound.checkedCopy(JsonObject(mapOf("outbounds" to JsonArray(listOf(seen[1]))))))
        val bot = managed().servers.single().outbound
        val same = NaiveRuntimeOutbound.of(bot, path)
        assertEquals("a key of the bot goes to the core as before", JsonObject(bot + ("executable_path" to JsonPrimitive(path))), same)
    }

    @Test
    fun `IPv6 first reaches the naive server dial through the runtime builder and off leaves it alone`() {
        // The stock client's forwarder dials the real server by NAME with sing-box's own dialer (patch 0029), so the
        // resolver strategy of the outbound is what races the families and remembers the winner (patch 0020).
        val stored = ManagedProfileFactory.subscription(managed().servers)
        fun naive(ipv6First: Boolean): JsonObject {
            val result = RuntimeConfigBuilder.build(
                ParsedConfig.parse(stored),
                options = RuntimeConfigOptions(
                    naiveExecutablePath = "/data/app/lib/arm64/libnaive.so", serverIpv6First = ipv6First,
                    dnsMode = io.github.zapretkvn.android.config.DnsMode.Android,
                ),
            )
            val ready = result as? RuntimeConfigResult.Ready ?: error("expected a runtime config, got $result")
            return (ParsedConfig.parse(ready.json).root!!["outbounds"] as JsonArray)
                .map { it as JsonObject }.single { it["type"]?.jsonPrimitive?.content == "naive" }
        }
        val on = naive(true)["domain_resolver"] as? JsonObject ?: error("the naive outbound got no resolver")
        assertEquals("prefer_ipv6", on["strategy"]?.jsonPrimitive?.content)
        val off = naive(false)["domain_resolver"]
        assertTrue("off keeps the old resolver", off == null || (off as? JsonObject)?.get("strategy") == null)
    }

    @Test
    fun `without the client a profile with a naive server is refused clearly`() {
        val stored = ManagedProfileFactory.subscription(managed().servers)
        val result = RuntimeConfigBuilder.build(ParsedConfig.parse(stored), options = RuntimeConfigOptions())
        assertTrue(result is RuntimeConfigResult.Invalid)
        assertTrue((result as RuntimeConfigResult.Invalid).message.contains("NaiveProxy"))
    }
}
