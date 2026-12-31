package io.github.zapretkvn.android.clientreports

import io.github.zapretkvn.android.config.RealSubscription
import io.github.zapretkvn.clientreports.BreakEnd
import io.github.zapretkvn.clientreports.ComplaintBreak
import io.github.zapretkvn.clientreports.ComplaintProblem
import io.github.zapretkvn.clientreports.ComplaintResource
import io.github.zapretkvn.clientreports.ComplaintState
import io.github.zapretkvn.clientreports.ReportChecks
import io.github.zapretkvn.clientreports.ServerIdHeader
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * By hand against the live service: the real header of the test person's subscription and the real `/v1/lines` through the app's own code.
 * `KVN_LIVE_LINES=1` only reads; `KVN_LIVE_COMPLAINT=<install id>` also sends ONE complaint: warn the owner of the intake first.
 * `KVN_LIVE_BREAKS=1` with it: the complaint carries a history of breaks (schema 2).
 */
class ServiceLinesLiveTest {
    @get:Rule
    val folder = TemporaryFolder()

    @After
    fun off() { ReportChecks.lineMarksLive = false }

    @Test
    fun theMarksOfTheRealServiceMeetTheRealSubscription() {
        val installId = System.getenv("KVN_LIVE_COMPLAINT").orEmpty()
        assumeTrue(System.getenv("KVN_LIVE_LINES") == "1" || installId.isNotEmpty())
        val connection = URL(RealSubscription.vlessUrl).openConnection() as HttpURLConnection
        connection.setRequestProperty("User-Agent", "ZapretKVN/0.7.19")
        val header = connection.getHeaderField(ServerIdHeader.NAME)
        assertNotNull("the reply names the servers", header)
        val ids = ServerIdStore(File(folder.root, "ids.json"))
        ids.update("https://sub.test/a", true, header)
        if (installId.isNotEmpty()) File(folder.root, "install-id").writeText(installId)
        ReportChecks.lineMarksLive = true
        val said = mutableListOf<String>()
        val reporter = ClientReporter(
            root = folder.root, appVersion = "0.7.19", scope = CoroutineScope(Dispatchers.Unconfined), serverIds = ids,
            directConnection = { it.openConnection() as HttpURLConnection }, tunnelConnection = { null }, networkKey = { null }, log = { said += it }, enabled = true,
        )
        reporter.askLineMarks()
        val tags = ServerIdHeader.parse(header).keys.map { io.github.zapretkvn.android.profiles.ManagedProfileFactory.serverTag(it) }
        val states = tags.mapNotNull { reporter.lineState(it, "vless") }
        println("LIVE ${said.lastOrNull()}; names ${tags.size}, ours ${tags.count { reporter.isOurs(it, "vless") }}, with a state ${states.size}, marks ${states.flatMap { it.marks }.groupingBy { it }.eachCount()}")
        assertTrue("the service speaks about these servers", states.isNotEmpty())
        if (installId.isEmpty()) return
        val tag = tags.first { reporter.lineState(it, "vless") != null }
        if (System.getenv("KVN_LIVE_BREAKS") == "1") {
            val now = System.currentTimeMillis()
            val breaks = listOf(ComplaintBreak(now - 3_600_000, 80, BreakEnd.OtherServer), ComplaintBreak(now - 7_200_000, 7, BreakEnd.CameBack), ComplaintBreak(now - 86_400_000, 41, BreakEnd.OwnNetwork))
            val sent = reporter.sendBreaks(listOf(BreaksOfLine(tag, "vless", breaks, 11, connected = false))).single()
            println("LIVE ${said.takeLast(2)} history $sent server ${ids.lookup(tag, "vless")}")
            assertEquals(ComplaintState.Accepted, reporter.complaintState.value[sent])
            return
        }
        val id = reporter.complain(tag, "vless", ComplaintProblem.Resource, ComplaintResource.Other, "проверка сборки KVN", connected = false, pingMillis = null, speedKbit = null)
        println("LIVE ${said.takeLast(2)} report $id server ${ids.lookup(tag, "vless")}")
        assertEquals(ComplaintState.Accepted, reporter.complaintState.value[id])
    }
}
