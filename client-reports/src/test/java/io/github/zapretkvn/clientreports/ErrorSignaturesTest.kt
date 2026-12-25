package io.github.zapretkvn.clientreports

import java.io.File
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Error signatures and the compacted journal on real WARN/ERROR lines of the owner's phone (runtime log of autumn 2026; addresses, site and
 * server names replaced by placeholders, nothing else changed): time, source, level, text.
 */
class ErrorSignaturesTest {
    private data class Line(val at: Long, val source: String, val level: Int, val text: String)

    private val real = javaClass.getResourceAsStream("/runtime-log-warn-error-phone-2026-12.real.txt")!!.bufferedReader().readLines()
        .map { it.split('\t', limit = 4) }.map { Line(it[0].toLong(), it[1], it[2].toInt(), it[3]) }

    private fun collect(): List<ErrorGroup> {
        val collector = ErrorCollector { 0L }
        real.forEach { line ->
            val said = ErrorSignatures.problemOf(line.source, line.text) ?: return@forEach
            val level = if (line.level <= 2) "ERROR" else "WARN"
            collector.note("log", line.source, level, "", emptyList(), said, line.text, line.at, ProblemCatalog.classify(level, line.source, said))
        }
        return collector.take()
    }

    @Test
    fun remindersOfTheCoreAndWhatASiteDidAreNotProblems() {
        assertTrue(real.any { "Xray 26.11.9 started" in it.text } && real.any { "is deprecated" in it.text } && real.any { it.source == "traffic" })
        real.filter { "started" in it.text || "deprecated" in it.text || it.source == "traffic" }.forEach { assertNull(it.text, ErrorSignatures.problemOf(it.source, it.text)) }
    }

    /** The two most frequent false errors of the counts of 2026-12-23: a real line of the owner's phone and one of the owner's PC (address replaced). */
    @Test
    fun aPhoneWithoutNetworkAndAProgramThatClosesItsConnectionAreNotProblems() {
        val esc = 27.toChar()
        assertNull(ErrorSignatures.problemOf("network", "$esc[31mERROR$esc[0m[2974] network: missing default interface"))
        assertNull(ErrorSignatures.problemOf("inbound", "$esc[31mERROR$esc[0m[0003] [1565614480 0ms] inbound/http[http-in]: process connection from 192.0.2.1:13857: read http request: EOF"))
        assertNull(ErrorSignatures.problemOf("routing", "$esc[31mERROR$esc[0m[0003] [1565614480 0ms] router: UDP is not supported by outbound: zapret-proxy"))
        assertNull(ErrorSignatures.problemOf("core", "$esc[31mERROR$esc[0m[0003] [1565614480 0ms] connection: open connection to 192.0.2.1:443 using outbound/block[block]: operation not permitted"))
        assertNotNull(ErrorSignatures.problemOf("inbound", "$esc[31mERROR$esc[0m[0003] [1565614480 5.0s] inbound/http[http-in]: process connection from 192.0.2.1:13857: Get \"http://a.example/generate_204\": EOF"))
    }

    @Test
    fun theSameErrorWithOtherNumbersNamesAndTimesIsOneGroup() {
        val groups = collect()
        fun one(part: String) = groups.filter { part in it.text }
        // real lines of several servers, each with its own connection id, colour, uptime and duration
        val hysteria = one("outbound/hysteria#[…]: connect error: timeout: no recent network activity")
        assertEquals(groups.joinToString("; ") { it.text }, 1, hysteria.size)
        assertEquals(real.count { "outbound/hysteria2[" in it.text && "connect error: timeout" in it.text }, hysteria.single().count)
        assertEquals("our own rule is no error", 0, one("UDP is not supported by outbound").size)
        assertEquals(1, one("dns: exchange failed for <host>. IN A: EOF").size)
        assertEquals(1, one("Connection # closed: ERR_CONNECTION_RESET").size)
        assertEquals(1, one("Сервер не ответил на пустое TCP-соединение за #; подключаемся всё равно").size)
        assertEquals(groups.size, groups.map { it.sig }.toSet().size)
        groups.forEach { group ->
            assertTrue(group.sig, Regex("^[0-9a-f]{16}$").matches(group.sig))
            assertFalse("a value is left in the signature: ${group.text}", Regex("""\d|\.example|Сервер #""").containsMatchIn(group.text))
        }
        // other errors stay apart
        assertTrue(one("connection closed: received a stateless reset").map { it.source }.toSet().containsAll(setOf("outbound", "core")))
    }

    @Test
    fun theRecordHasTheAgreedFieldsAndEveryFieldSurvivesTheDisk() {
        val group = collect().first { it.count > 2 }.copy(where = listOf("SessionHealthVerifier.verify:42"), type = "crash:IOException")
        val dir = Files.createTempDirectory("groups").toFile()
        val clock = group.lastMillis + 60_000
        ErrorGroupStore(File(dir, "g.json")) { clock }.add(listOf(group), "0.7.1")
        val store = ErrorGroupStore(File(dir, "g.json")) { clock }
        val back = store.due(10).single()
        assertEquals(group, back.group)
        assertEquals("0.7.1", back.version)
        val json = ErrorSignatures.json("3f9ac21b7e04d5a6b7c8d9e0f1a2b3c4", "zapret-kvn", "android", back, "direct", "", 0)
        assertEquals(
            setOf("kind", "schema", "install_id", "report_id", "app", "sig", "count", "occurred_at", "sent_via", "error_kind", "source", "level", "type", "where", "text", "first", "sample", "category", "severity"),
            json.keys,
        )
        assertEquals("app_error", json.getValue("kind").jsonPrimitive.content)
        assertEquals("3", json.getValue("schema").jsonPrimitive.content)
        store.sent(listOf(back))
        assertEquals(0, store.size())
        // older than the intake takes: dropped, not refused together with the good ones
        store.add(listOf(group), "0.7.1")
        assertEquals(0, ErrorGroupStore(File(dir, "g.json")) { clock + 7L * 24 * 3600 * 1000 }.due(10).size)
        dir.deleteRecursively()
    }

    /** The rules of the intake (2026-12-22): one sign outside them refuses the record. The lines are the phone's own, colour codes included. */
    @Test
    fun everyRecordOfTheRealJournalIsOneTheIntakeTakes() {
        val name = Regex("""[^\s/\\]{1,200}""")
        for (g in collect()) {
            val dirty = g.copy(type = "java.io.IOException \\ x", where = listOf("a b/File.kt:12", " "), sample = 27.toChar() + "[33m" + g.sample)
            val json = ErrorSignatures.json("3f9ac21b7e04d5a6b7c8d9e0f1a2b3c4", "zapret-kvn", "android", ErrorGroupStore.Pending("r", "0.7.1", dirty), "direct", "", 0)
            fun text(key: String) = json.getValue(key).jsonPrimitive.content
            assertTrue(text("source"), Regex("[A-Za-z0-9_.:/ -]{1,64}").matches(text("source")))
            assertTrue(name.matches(text("type")))
            assertEquals(listOf("abFile.kt:12"), (json.getValue("where") as kotlinx.serialization.json.JsonArray).map { it.jsonPrimitive.content })
            for (key in listOf("text", "sample")) assertTrue(text(key).length in 1..1024 && text(key).none { it.isISOControl() && it != '\n' && it != '\t' })
        }
        val bare = ErrorSignatures.json("3f9ac21b7e04d5a6b7c8d9e0f1a2b3c4", "zapret-kvn", "android", ErrorGroupStore.Pending("r", "0.7.1", collect().first().copy(type = "")), "direct", "", 0)
        assertFalse("an empty type is left out", "type" in bare)
    }

    private val install = "3f9ac21b7e04d5a6b7c8d9e0f1a2b3c4"

    /** Six windows of the phone's real problems waiting, as after a night without a network. */
    private fun waiting(windows: Int, version: String, atMillis: Long): List<ErrorGroupStore.Pending> = List(windows) { collect() }.flatten()
        .map { ErrorGroupStore.Pending(ClientReportContract.newReportId(), version, it.copy(firstMillis = atMillis - 60_000, lastMillis = atMillis)) }

    /** The filter freezes a connection after about 16 KB: every request stays under 8 KB compressed, and each signature goes once. */
    @Test
    fun signaturesGoCompressedInRequestsTheFilterLetsThrough() {
        var left = waiting(6, "0.7.1", 1_798_000_000_000)
        val all = left.map { it.reportId }
        val went = mutableListOf<String>()
        var requests = 0
        while (left.isNotEmpty()) {
            val part = ErrorSignatures.takeBatch(left, install, "zapret-kvn", "android")
            val body = ErrorSignatures.gzipBody(part.map { ErrorSignatures.json(install, "zapret-kvn", "android", it, "direct", "", 0) })
            assertTrue("${part.size} signatures, ${body.size} B", part.isNotEmpty() && body.size <= IngestHosts.MAX_BODY_BYTES)
            went += part.map { it.reportId }
            left = left.drop(part.size)
            requests++
        }
        assertEquals(all, went)
        assertTrue("$requests", requests > 1)
    }

    /** The live intake (KVN_LIVE_APP_ERRORS=1, by hand): the signatures of the real journal, with placeholders for addresses, must be taken. */
    @Test
    fun liveSignaturesAreTakenByTheIntake() {
        org.junit.Assume.assumeTrue(System.getenv("KVN_LIVE_APP_ERRORS") == "1")
        val id = ByteArray(16).also(java.security.SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        var left = waiting(1, "0.7.0", System.currentTimeMillis())
        while (left.isNotEmpty()) {
            val part = ErrorSignatures.takeBatch(left, id, "zapret-kvn", "android")
            val body = ErrorSignatures.gzipBody(part.map { ErrorSignatures.json(id, "zapret-kvn", "android", it, "direct", "", 0) })
            val connection = java.net.URL("https://${IngestHosts.FIXED}/v1/reports").openConnection() as java.net.HttpURLConnection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Content-Encoding", "gzip")
            connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            val reply = (if (status < 400) connection.inputStream else connection.errorStream)?.bufferedReader()?.readText().orEmpty().take(400)
            println("signatures ${part.size}, ${body.size} B -> HTTP $status $reply")
            assertEquals(reply, 202, status)
            left = left.drop(part.size)
        }
    }

    /** No timer closes a window: the first error after 15 minutes, or a send that finds it over, does. */
    @Test
    fun aWindowIsOverAfterFifteenMinutesAndOnlyWhenSomethingWasNoted() {
        var clock = 1_000L
        val collector = ErrorCollector { clock }
        val text = real[0].text
        fun note() = collector.note("log", "app", "WARN", "", emptyList(), text, text, clock)
        clock += ErrorSignatures.WINDOW_MILLIS * 10
        assertFalse("a quiet app has no window", collector.isOver())
        assertFalse("the first error opens a window", note())
        clock += ErrorSignatures.WINDOW_MILLIS - 1
        assertFalse(note())
        assertFalse(collector.isOver())
        clock += 1
        assertTrue(collector.isOver())
        assertTrue("the error after the end closes it, itself included", note())
        assertEquals(3, collector.take().single().count)
        assertFalse(collector.isOver())
        assertFalse("a new window", note())
        clock -= 60_000
        assertTrue("a clock set back does not keep it open", collector.isOver())
    }

    @Test
    fun aFullWindowEndsInOneOverflowGroup() {
        val collector = ErrorCollector { 5L }
        val text = real[0].text
        collector.note("log", "app", "WARN", "", emptyList(), text, text, 1)
        collector.note("log", "app", "WARN", "", emptyList(), text, text, 2)
        repeat(ErrorSignatures.MAX_GROUPS + 3) { i -> collector.note("log", "s$i", "WARN", "", emptyList(), text, text, 3) }
        val groups = collector.take()
        assertEquals(ErrorSignatures.MAX_GROUPS + 1, groups.size)
        assertEquals(4, groups.last().count)
        assertEquals(ErrorSignatures.OVERFLOW, groups.last().sig)
        assertEquals(emptyList<ErrorGroup>(), collector.take())
    }

    @Test
    fun aRebuildDoesNotSplitASignatureByItsLineNumbers() {
        assertEquals(ErrorSignatures.sig("exception", "app", "x", "y", listOf("A.b:10")), ErrorSignatures.sig("exception", "app", "x", "y", listOf("A.b:12")))
    }

    @Test
    fun aSampleIsCutOnACharacter() {
        val cut = ErrorSignatures.cut(real.joinToString(" ") { it.text }.take(100) + "🇳🇱".repeat(300))
        assertTrue(cut.toByteArray().size <= ErrorSignatures.MAX_SAMPLE_BYTES && cut.endsWith("…"))
        assertFalse(cut.dropLast(1).last().isHighSurrogate())
    }

    @Test
    fun theCompactedJournalKeepsEveryErrorAndTheOrder() {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
        val lines = real.sortedBy { it.at }.map { "${time.format(Date(it.at))} WARN  ${it.source.padEnd(8)} ${it.text}" }
        val compact = JournalCompactor.compact(lines)
        assertTrue("${compact.size} of ${lines.size}", compact.size < lines.size)
        assertEquals(lines.map(JournalCompactor::key).toSet(), compact.map { JournalCompactor.key(it.substringBefore(" ×")) }.toSet())
        assertEquals(compact.map { it.take(23) }.sorted(), compact.map { it.take(23) })
    }
}
