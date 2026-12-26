package io.github.zapretkvn.android.clientreports

import io.github.zapretkvn.clientreports.AttemptFacts
import io.github.zapretkvn.clientreports.ReportChecks
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A server of the person's own that works, from the call to the bytes on the wire (owner 2026-12-26: «только без адреса и имени сервера»); the intake is the one stand-in. */
class ForeignConnectedSendTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val bodies = mutableListOf<String>()
    private val said = mutableListOf<String>()

    private inner class Intake(url: URL) : HttpURLConnection(url) {
        private val body = ByteArrayOutputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getOutputStream() = body
        override fun getInputStream() = ByteArrayInputStream("{}".toByteArray())
        override fun getResponseCode(): Int {
            if (body.size() == 0) return 404
            bodies += body.toString()
            return 202
        }
    }

    private val name = "Мой дом NL"
    private val target = ProbeTarget("203.0.113.7", 51820, null, usesTls = false, udp = true, protocol = "awg", transport = "udp", security = "none", carrier = "udp")

    private fun reporter() = ClientReporter(
        root = folder.root, appVersion = "0.7.31", scope = CoroutineScope(Dispatchers.Unconfined), serverIds = ServerIdStore(folder.newFile()),
        directConnection = ::Intake, tunnelConnection = { null }, networkKey = { null }, log = { said += it }, enabled = true,
    )

    private fun worked() = bodies.filter { "foreign_connected" in it }

    @Before
    fun live() {
        ReportChecks.foreignConnectedLive = true
    }

    @After
    fun off() {
        ReportChecks.foreignConnectedLive = false
    }

    @Test
    fun theProtocolGoesOutAndNothingAboutTheServer() {
        val reporter = reporter()
        reporter.onServerCarries(name, "wireguard", "awg")
        reporter.onServerCarries(name, "wireguard", "awg")
        val body = worked().single()
        assertTrue(body, "\"protocol\":\"awg\"" in body)
        for (secret in listOf(name, "203.0.113.7", "51820", "server_ip", "host", "network_token", "key_fp")) assertFalse(secret, secret in body)
        assertTrue(said.none { name in it })
    }

    @Test
    fun theFirstSuccessAfterAFailureIsSaidAtOnce() {
        val reporter = reporter()
        reporter.onServerCarries(name, "wireguard", "awg")
        reporter.onAttempt(name, "wireguard", AttemptFacts(trafficFailed = true, udpTransport = true), 15_000, System.currentTimeMillis(), 1, target)
        reporter.onServerCarries(name, "wireguard", "awg")
        assertEquals(2, worked().size)
    }

    /** By hand against the live intake (`KVN_LIVE_FOREIGN=1`, only after its owner said it takes the kind). The protocol is «test», so it never mixes with a real one. */
    @Test
    fun theLiveIntakeTakesIt() {
        assumeTrue(System.getenv("KVN_LIVE_FOREIGN") == "1")
        ClientReporter(
            root = folder.root, appVersion = "0.7.31", scope = CoroutineScope(Dispatchers.Unconfined), serverIds = ServerIdStore(folder.newFile()),
            directConnection = { it.openConnection() as HttpURLConnection }, tunnelConnection = { null }, networkKey = { null }, log = { said += it }, enabled = true,
        ).onServerCarries(name, "wireguard", "test")
        val sent = said.filter { "HTTP" in it }
        println("LIVE $sent")
        assertTrue("$said", sent.any { "foreign_connected" in it && "HTTP 202" in it })
    }

    /** Until the intake takes the kind nothing goes: an unknown kind is refused. */
    @Test
    fun withTheFlagOffNothingIsSent() {
        ReportChecks.foreignConnectedLive = false
        reporter().onServerCarries(name, "wireguard", "awg")
        assertTrue(bodies.isEmpty())
    }
}
