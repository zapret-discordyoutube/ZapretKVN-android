package io.github.zapretkvn.clientreports

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The same lines and the same answers as `ProblemTests.cs` of the Windows app, plus the words of Android's own journal. */
class ProblemCatalogTest {
    private fun of(level: String, source: String, text: String) =
        ProblemCatalog.classify(level, source, text).let { it.code to it.severity.code }

    @Test
    fun everyLineHasATypeAndASeverity() {
        assertEquals("core.exit" to "critical", of("ERROR", "core", "Xray: процесс завершился (код 23) до готовности"))
        assertEquals("core.config" to "critical", of("ERROR", "core", "Xray не принял выбранный сервер: invalid UUID: x"))
        assertEquals("core.config" to "warning", of("WARN", "core", "[xray] ядро не приняло outbound __app_proxy_1: запускаем без него (попытка 2)"))
        assertEquals("core.config" to "error", of("ERROR", "sing-box", "initialize outbound[7]: infra/conf: failed to build outbound config"))
        assertEquals("window.stall" to "warning", of("WARN", "ui", "интерфейс не отвечал 1240 мс; занят: окно"))
        assertEquals("window.stall" to "error", of("WARN", "ui", "интерфейс не отвечал 6100 мс; занят: команда"))
        assertEquals("site" to "warning", of("ERROR", "sing-box", "connection: open connection to example.com:443 using outbound/direct[direct]: dial tcp: i/o timeout"))
        // the door of the server gate on Windows leads to our server, not to a site (22 installs of 1.0.25 were counted as «site»)
        assertEquals("server.silent" to "error", of("ERROR", "sing-box", "connection: open connection to 203.0.113.1:443 using outbound/direct[__app_server]: dial tcp 203.0.113.1:443: i/o timeout"))
        assertEquals("server.silent" to "error", of("ERROR", "sing-box", "connection: open connection to example.com:443 using outbound/vless[NL]: i/o timeout"))
        assertEquals("network.lost" to "warning", of("ERROR", "sing-box", "dial tcp: connect: network is unreachable"))
        assertEquals("subscription" to "error", of("ERROR", "app", "Ошибка подписки: сервер подписки не знает эту ссылку"))
        assertEquals("other" to "warning", of("WARN", "совсем", "чего правила не знают"))
        assertEquals("app.crash" to "critical", ProblemCatalog.crash.let { it.code to it.severity.code })
        assertEquals(listOf("Внимание", "Ошибка", "Критично"), ProblemSeverity.entries.map(ProblemCatalog::severityTitle))
    }

    /** The Windows repository tests the same hash: a change of the types goes into both. */
    @Test
    fun theTypesAreTheSameFileOnBothPlatforms() {
        val bytes = checkNotNull(ProblemCatalog::class.java.getResourceAsStream("/problem-types.json")).use { it.readBytes() }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("7293c3ef777815bd6e75d4c271ac0cea6c9d4e6a621adfa159419d5a4add94f7", hash)
    }

    @Test
    fun theSameErrorIsOneEntryThatLivesOverARestartAndOnlyANewOneIsUrgent() {
        val dir = Files.createTempDirectory("problems").toFile()
        try {
            var now = 1_000_000_000L
            val file = File(dir, "problems.json")
            val journal = ProblemJournal(file) { now }
            fun note(level: String, text: String) = journal.note(ProblemCatalog.classify(level, "core", text), "log", "core", text, now)
            assertTrue(note("WARN", "интерфейс не отвечал 1240 мс"))
            now += 60_000
            assertFalse(note("WARN", "интерфейс не отвечал 900 мс"))
            assertTrue(note("ERROR", "naive неожиданно завершился"))
            now += ErrorSignatures.WINDOW_MILLIS
            assertTrue(note("WARN", "интерфейс не отвечал 300 мс"))
            assertEquals(listOf("core.exit" to 1, "window.stall" to 3), journal.snapshot().map { it.kind.code to it.count })
            journal.save()
            val again = ProblemJournal(file) { now }.apply { load() }
            assertEquals(journal.snapshot(), again.snapshot())
            assertTrue(ProblemJournal(file) { now + ProblemJournal.MAX_AGE_MILLIS }.apply { load() }.snapshot().isEmpty())
            again.clear()
            again.save()
            assertTrue(ProblemJournal(file) { now }.apply { load() }.snapshot().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun anAppThatFailsInALoopDoesNotFloodTheServiceAndKeepsTheWorst() {
        val now = 1_000_000_000L
        val journal = ProblemJournal(null) { now }
        fun word(i: Int) = i.toString().map { 'а' + (it - '0') }.joinToString("")
        journal.note(ProblemCatalog.classify("ERROR", "core", "naive неожиданно завершился"), "log", "core", "naive неожиданно завершился", now)
        val urgent = (0 until 400).count { i -> "новая беда ${word(i)}".let { journal.note(ProblemCatalog.classify("WARN", "x", it), "log", "x", it, now + i) } }
        assertEquals(ProblemJournal.URGENT_PER_HOUR - 1, urgent)
        assertEquals(ProblemJournal.MAX_KEPT, journal.snapshot().size)
        assertEquals("core.exit", journal.snapshot().first().kind.code)
    }
}
