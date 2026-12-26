package io.github.zapretkvn.android.diagnostics

import io.github.zapretkvn.android.clientreports.AppErrorFacts
import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The folder as the core leaves it; the text is the real one of GoPanicTest. */
class GoPanicReaderTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val text = File("../client-reports/src/test/resources/go-panic.real.txt").readText()

    private fun left(core: File, name: String): File = File(core, "crash_reports/$name").apply {
        mkdirs()
        File(this, "go.log").writeText(text)
        File(this, "configuration.json").writeText("{}")
    }

    @Test
    fun `the text is taken once and nothing stays beside it`() {
        val core = temporaryFolder.newFolder("core")
        left(core, "2026-12-26T06-29-00")
        val record = checkNotNull(GoPanicReader.take(core))
        assertEquals(Instant.parse("2026-12-26T06:29:00Z").toEpochMilli(), record.atMillis)
        assertEquals("crash:go panic: sync: negative WaitGroup counter", record.panic.text)
        assertTrue(File(core, "crash_reports").listFiles().orEmpty().isEmpty())
        assertNull(GoPanicReader.take(core))
    }

    @Test
    fun `the text of the last run is read before the core moves it, an empty one is the run of now`() {
        val core = temporaryFolder.newFolder("core")
        val last = File(core, "CrashReport-.log").apply { writeText(text) }
        assertEquals(last.lastModified(), GoPanicReader.take(core)?.atMillis)
        assertFalse(last.exists())
        last.writeText("")
        assertNull(GoPanicReader.take(core))
        assertTrue("the core writes into it", last.exists())
    }

    @Test
    fun `a text of the version before is marked, and the crash has one time with its exit`() {
        val core = temporaryFolder.newFolder("core")
        left(core, "2026-12-26T06-29-00")
        val at = Instant.parse("2026-12-26T06:29:00Z").toEpochMilli()
        val record = checkNotNull(GoPanicReader.take(core, updatedAtMillis = at + 1))
        assertTrue(record.panic.text.startsWith("crash:go before the update: "))
        fun exit(reason: String, time: Long) = AppProcessExitRecord(time, 0, reason, 6, 100, 0, 0, null)
        assertEquals(at + 700, AppErrorFacts.exit(exit("native_crash", at + 700), null, record)?.first)
        assertEquals(at, AppErrorFacts.exit(exit("user_requested", at + 700), null, record)?.first)
        assertEquals("cronet-go.urlResponse.close:0", AppErrorFacts.exit(null, null, record)?.second?.frames?.first())
    }
}
