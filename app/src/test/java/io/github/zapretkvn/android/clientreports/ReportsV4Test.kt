package io.github.zapretkvn.android.clientreports

import io.github.zapretkvn.android.config.ParsedConfig
import io.github.zapretkvn.android.config.RealSubscription
import io.github.zapretkvn.android.config.string
import io.github.zapretkvn.android.diagnostics.RuntimeErrors
import io.github.zapretkvn.clientreports.KeyFingerprint
import io.github.zapretkvn.clientreports.ReportCheck
import io.github.zapretkvn.clientreports.ReportChecks
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.URLDecoder

/**
 * Reports v4 on real data: the core's error class on the recorded runtime corpus (the same file Windows proves its
 * catalogue on), the key fingerprint on the real profiles of the test subscription and the NaiveProxy test key.
 */
class ReportsV4Test {
    @After
    fun restoreTheGate() {
        ReportChecks.v4Live = false
    }

    private val corpus: List<Pair<String, String>> by lazy {
        val text = checkNotNull(javaClass.getResourceAsStream("/real_runtime_errors_corpus.json")).bufferedReader().readText()
        Json.parseToJsonElement(text).jsonObject.getValue("rows").jsonArray.map {
            val row = it.jsonObject
            row.getValue("m").jsonPrimitive.content to row.getValue("c").jsonArray[0].jsonPrimitive.content
        }
    }

    @Test
    fun theCoreErrorClassFollowsTheCatalogueOnTheRecordedLines() {
        var classified = 0
        val problems = mutableListOf<String>()
        corpus.forEach { (message, _) ->
            val code = RuntimeErrors.classify(message).orEmpty()
            val text = message.lowercase()
            val got = CoreErrClass.ofLine(message)
            val expected = when (code) {
                "TARGET_NETWORK_TIMEOUT" -> "timeout"
                "TARGET_CONNECTION_REFUSED" -> "refused"
                "TARGET_AUTH_REJECTED", "TARGET_OBFS_REJECTED" -> "auth"
                "TARGET_TLS_INTERNAL", "TARGET_TLS_REJECTED", "TARGET_TLS_UNKNOWN_AUTHORITY", "TARGET_PIN_MISMATCH" -> "tls"
                "CORE_STREAM_CANCELED" -> "closed"
                "TARGET_CONNECTION_CLOSED" -> if ("reset" in text || "forcibly closed" in text) "reset" else if ("eof" in text) "eof" else "closed"
                "TARGET_DESTINATION_UNREACHABLE" -> if ("no such host" in text) "dns" else "other"
                else -> got
            }
            if (code.startsWith("LOCAL_") && got.isNotEmpty()) problems += "a LOCAL line got '$got'"
            if (got != expected) problems += "$code: '$got' instead of '$expected'"
            if (got.isNotEmpty()) {
                classified++
                assertTrue(got in ReportChecks.CORE_ERRS)
            }
        }
        assertTrue("only $classified recorded lines classified", classified >= 20)
        assertTrue(problems.take(20).joinToString("\n"), problems.isEmpty())
        val closed = corpus.map { it.first }.filter { RuntimeErrors.classify(it) == "TARGET_CONNECTION_CLOSED" }.map(CoreErrClass::ofLine).toSet()
        assertTrue("reset" in closed && "eof" in closed)
        // The newest line on the server's path decides.
        val lastTimeout = corpus.map { it.first }.last { CoreErrClass.ofLine(it) == "timeout" }
        val firstRefused = corpus.map { it.first }.first { CoreErrClass.ofLine(it) == "refused" }
        assertEquals("timeout", CoreErrClass.of(listOf(firstRefused, lastTimeout)))
        assertEquals("refused", CoreErrClass.of(listOf(lastTimeout, firstRefused)))
    }

    @Test
    fun everyRealLineOfTheTestSubscriptionHasItsKeyFingerprint() {
        RealSubscription.requireIt()
        ReportChecks.v4Live = true
        val fingerprints = mutableSetOf<String>()
        val credentials = mutableSetOf<String>()
        var lines = 0
        listOf(RealSubscription.vlessProfile, RealSubscription.hysteriaProfile).forEach { profile ->
            val config = ParsedConfig.parse(profile)
            (config.root!!["outbounds"] as JsonArray).map { it as JsonObject }
                .filter { it.string("type") in setOf("vless", "vmess", "trojan", "hysteria2", "shadowsocks") }
                .forEach { outbound ->
                    val tag = outbound.string("tag")!!
                    val credential = KeyCredential.of(config, tag)
                    val fp = KeyCredential.fingerprint(config, tag)
                    assertTrue("line $lines has no credential", credential.isNotEmpty())
                    assertTrue(Regex("[0-9a-f]{12}").matches(fp))
                    assertEquals(KeyFingerprint.of(credential), fp)
                    credentials += credential
                    fingerprints += fp
                    lines++
                }
        }
        assertTrue("no real line", lines > 0)
        assertEquals(credentials.size, fingerprints.size)
        // NaiveProxy: the credential is the key line's own userinfo, an independent route to the same key.
        RealSubscription.naiveKeyLines?.firstOrNull()?.let { keyLine ->
            val config = ParsedConfig.parse(RealSubscription.naiveProfile)
            val tag = (config.root!!["outbounds"] as JsonArray).map { it as JsonObject }.first { it.string("type") == "naive" }.string("tag")!!
            val userInfo = URLDecoder.decode(URI(keyLine.removePrefix("naive+")).rawUserInfo, "UTF-8")
            assertEquals(userInfo, KeyCredential.of(config, tag))
        }
    }

    @Test
    fun theNoticeNamesOnlyTheSafeCausesItselfOnTheRecordedCorpus() {
        val seen = mutableSetOf<String>()
        corpus.forEach { (message, _) ->
            val code = RuntimeErrors.classify(message).orEmpty()
            val n = io.github.zapretkvn.clientreports.FailureNotice.of("GB 4uka V5", io.github.zapretkvn.clientreports.AttemptFacts(coreCode = code), emptyMap(), null)
            seen += n.code
            assertTrue(n.text.startsWith("«GB 4uka V5»: "))
            when {
                ReportChecks.coreCodeOf(code).startsWith("LOCAL_") -> assertEquals(io.github.zapretkvn.clientreports.FailureNotice.CORE_FAILED, n.code)
                code == "TARGET_AUTH_REJECTED" -> assertEquals(io.github.zapretkvn.clientreports.FailureNotice.KEY_REFUSED, n.code)
                else -> {
                    assertEquals(io.github.zapretkvn.clientreports.FailureNotice.SERVER_SILENT, n.code)
                    assertTrue("Проверяем на сервере" in n.text)
                }
            }
            if (code.startsWith("TARGET_TLS")) assertEquals("handshake", n.stage)
        }
        assertTrue(io.github.zapretkvn.clientreports.FailureNotice.KEY_REFUSED in seen && io.github.zapretkvn.clientreports.FailureNotice.SERVER_SILENT in seen)
        val lost = io.github.zapretkvn.clientreports.FailureNotice.of("x", io.github.zapretkvn.clientreports.AttemptFacts(networkLost = true), emptyMap(), null)
        assertEquals(io.github.zapretkvn.clientreports.FailureNotice.NO_INTERNET, lost.code)
        // The facts of the owner's report of 2026-12-25 22:57: both checks did not run, so nothing is claimed about the person's network.
        val notRun = mapOf("control_front" to ReportCheck(ReportChecks.UNKNOWN, 0), "control_neutral" to ReportCheck(ReportChecks.UNKNOWN, 0))
        val unsure = io.github.zapretkvn.clientreports.FailureNotice.of("x", io.github.zapretkvn.clientreports.AttemptFacts(coreCode = "TARGET_NETWORK_TIMEOUT"), notRun, null)
        assertEquals(io.github.zapretkvn.clientreports.FailureNotice.SERVER_SILENT, unsure.code)
        assertTrue("Проверить вашу сеть не удалось" in unsure.text && "нет интернета" !in unsure.text)
        // An AmneziaWG server that never answered the handshake is told apart from one that answered and carried nothing.
        val silent = io.github.zapretkvn.clientreports.FailureNotice.of("x", io.github.zapretkvn.clientreports.AttemptFacts(trafficFailed = true, handshakeSilent = true), emptyMap(), null)
        assertEquals(io.github.zapretkvn.clientreports.FailureNotice.SERVER_SILENT, silent.code)
        assertEquals("handshake", silent.stage)
        assertTrue("рукопожатие с сервером WireGuard" in silent.text && "TLS" !in silent.text)
        val verdict = io.github.zapretkvn.clientreports.FailureNotice.of("x", io.github.zapretkvn.clientreports.AttemptFacts(coreCode = "TARGET_TLS_REJECTED"), emptyMap(), "Сервер недоступен из вашей сети.")
        assertEquals(io.github.zapretkvn.clientreports.FailureNotice.VERDICT, verdict.code)
        assertEquals("handshake", verdict.stage)
        assertEquals("у вас", ClientReporter.sideOf(io.github.zapretkvn.clientreports.FailureNotice.NO_INTERNET))
    }

    @Test
    fun theSecondNetworkIsTheOtherProvider() {
        assertEquals("cp.cloudflare.com" to "/generate_204", NoDataProbe.otherProvider("www.google.com"))
        assertEquals("cp.cloudflare.com" to "/generate_204", NoDataProbe.otherProvider("connectivitycheck.gstatic.com"))
        assertEquals("www.gstatic.com" to "/generate_204", NoDataProbe.otherProvider("cp.cloudflare.com"))
        // every endpoint tunnel_a/b may pick has another provider
        NoDataProbe.ENDPOINTS.forEach { (name, _) -> assertTrue(NoDataProbe.otherProvider(name).first.endsWith("cloudflare.com") != name.endsWith("cloudflare.com")) }
    }
}
