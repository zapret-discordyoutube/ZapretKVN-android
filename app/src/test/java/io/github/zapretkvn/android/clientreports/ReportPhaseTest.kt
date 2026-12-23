package io.github.zapretkvn.android.clientreports

import io.github.zapretkvn.clientreports.AttemptFacts
import io.github.zapretkvn.clientreports.ReportChecks
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * `phase` (schema 6, agreed with the intake 2026-12-23) from the call to the bytes on the wire, through the real [ClientReporter] and its
 * queue; the intake is the one stand-in. What calls it on a dying server is proven by `SilentServerInstrumentedTest`.
 */
class ReportPhaseTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val sent = mutableListOf<String>()

    private inner class Intake(url: URL) : HttpURLConnection(url) {
        private val body = ByteArrayOutputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getOutputStream() = body
        override fun getInputStream() = ByteArrayInputStream("{}".toByteArray())
        override fun getResponseCode(): Int {
            if (body.size() == 0) return 404
            Json.parseToJsonElement(body.toString()).jsonObject.getValue("reports").jsonArray.map { it.jsonObject }.forEach { report ->
                fun text(key: String) = report[key]?.jsonPrimitive?.content ?: "-"
                sent += "${text("schema")} ${text("outcome")} ${text("phase")}"
            }
            return 202
        }
    }

    private val target = ProbeTarget("203.0.113.7", 443, null, usesTls = true, udp = false, protocol = "vless", transport = "tcp", security = "reality")

    private fun reporter() = ClientReporter(
        root = folder.root, appVersion = "0.7.7", scope = CoroutineScope(Dispatchers.Unconfined), serverIds = ServerIdStore(folder.newFile()),
        directConnection = ::Intake, tunnelConnection = { null }, networkKey = { null }, log = {}, enabled = true,
    )

    @Before
    fun live() {
        ReportChecks.v4Live = true
        ReportChecks.phaseLive = true
    }

    @After
    fun off() {
        ReportChecks.v4Live = false
        ReportChecks.phaseLive = false
    }

    @Test
    fun aServerThatDiedIsRunningAndEveryFailedStartIsStart() {
        val reporter = reporter()
        reporter.onServerDied(1, "line", "vless", "TARGET_NETWORK_TIMEOUT", target)
        reporter.onServerDied(2, "line", "vless", "TARGET_NETWORK_TIMEOUT", target, answered = false)
        reporter.onStartFailure(3, "line", "vless", "TARGET_NETWORK_TIMEOUT", networkLost = false, target = target)
        reporter.onAttempt("line", "vless", AttemptFacts(coreCode = "TARGET_NETWORK_TIMEOUT"), 4_000, System.currentTimeMillis(), 4, target)
        assertEquals(listOf("6 failed running", "6 failed start", "6 failed start", "6 failed start"), sent)
    }

    /** Until the intake takes the field nothing changes for it. */
    @Test
    fun withTheFieldOffTheReportStaysSchema4() {
        ReportChecks.phaseLive = false
        reporter().onServerDied(1, "line", "vless", "TARGET_NETWORK_TIMEOUT", target)
        assertEquals(listOf("4 failed -"), sent)
    }
}
