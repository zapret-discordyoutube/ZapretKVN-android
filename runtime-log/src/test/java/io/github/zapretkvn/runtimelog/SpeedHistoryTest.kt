package io.github.zapretkvn.runtimelog

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SpeedHistoryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val mb = 1024L * 1024

    /** Handshake as measured on a real cache node (2026-12-25, rr1---sn-5hne6nsy). */
    private fun times(moved: Long, active: Long, waits: List<Long> = emptyList(), pending: Long = 0, got: Long = 0) =
        FlowTimes(helloBytes = 1_590, handshakeMillis = 609, movedBytes = moved, activeMillis = active, requests = 1, waitsMillis = waits, pendingMillis = pending, gotBytes = got)

    @Test
    fun `targets are cache nodes root domains or address networks`() {
        assertEquals("yt:sn-1giz7n7l", SpeedHistory.targetOf("rr2---sn-1giz7n7l.googlevideo.com", ""))
        assertEquals("yt:sn-1giz7n7l", SpeedHistory.targetOf("rr5.sn-1giz7n7l.googlevideo.com.", ""))
        assertEquals("yt:sn-oj1gi5-5b", SpeedHistory.targetOf("RR4---SN-OJ1GI5-5B.GoogleVideo.com", ""))
        assertEquals("yt:googlevideo", SpeedHistory.targetOf("redirector.googlevideo.com", ""))
        assertEquals("ajay.app", SpeedHistory.targetOf("sponsor.ajay.app", ""))
        assertEquals("ip:74.125.162.0/24", SpeedHistory.targetOf("", "74.125.162.225:443"))
        assertEquals("ip6:2001:4860:4840", SpeedHistory.targetOf("", "[2001:4860:4840:400::]:443"))
        assertEquals("?", SpeedHistory.targetOf("", ""))
    }

    @Test
    fun `speed is a running average and slow and fast flows are counted`() {
        val history = SpeedHistory()
        val host = "rr2---sn-x.googlevideo.com"
        history.recordFlow("Hipge", host, "", times(100 * 1024, 10_000))       // 10 КБ/с: очень медленно
        history.recordFlow("Hipge", host, "", times(100 * 1024, 10_000))
        history.recordFlow("Hipge", host, "", times(6 * mb, 10_000))           // 614 КБ/с: быстро
        history.recordFlow("Hipge", host, "", times(1024, 100))                // слишком мало данных: только счётчик
        val entry = history.entry("Hipge", host)!!
        assertEquals(4, entry.flows)
        assertEquals(3, entry.graded)
        assertEquals(2, entry.slow)
        assertEquals(1, entry.fast)
        // 100 КБ за 10 с = 10 240 Б/с (дважды), затем 6 МБ за 10 с = 629 145 Б/с (614 КБ/с)
        assertEquals("ewma: (10240*7 + 629145*3) / 10", (10_240L * 7 + 629_145L * 3) / 10, entry.ewma)
    }

    @Test
    fun `a cache node is known slow only after enough mostly slow graded flows`() {
        val history = SpeedHistory()
        val host = "rr5---sn-1giz7n7l.googlevideo.com"
        repeat(2) { history.recordFlow("Hipge", host, "", times(80 * 1024, 20_000)) }
        assertFalse("two flows are too few", history.isKnownSlow("Hipge", host))
        history.recordFlow("Hipge", host, "", times(80 * 1024, 20_000))
        assertTrue(history.isKnownSlow("Hipge", host))
        assertFalse("another server keeps its own history", history.isKnownSlow("Senge", host))
        repeat(6) { history.recordFlow("Senge", host, "", times(8 * mb, 10_000)) }
        assertFalse(history.isKnownSlow("Senge", host))
    }

    /** Field case 2026-11-15: one 21.7 MB flow at 3.5 MB/s on Rusina was no proof because only two flows were graded. */
    @Test
    fun `one big fast video flow proves a server for YouTube, a small or slow one does not`() {
        val history = SpeedHistory()
        history.recordFlow("Rusina", "rr3.sn-x.googlevideo.com", "", times(21 * mb, 6_000))
        assertTrue(history.youtubeProven("Rusina", 300 * 1024))
        history.recordFlow("Small", "rr3.sn-x.googlevideo.com", "", times(1 * mb, 1_000))
        assertFalse("too few bytes", history.youtubeProven("Small", 300 * 1024))
        history.recordFlow("Slow", "rr3.sn-x.googlevideo.com", "", times(6 * mb, 200_000))
        assertFalse("slow", history.youtubeProven("Slow", 300 * 1024))
        assertFalse("unknown", history.youtubeProven("Nobody", 300 * 1024))
    }

    @Test
    fun `resets are counted per server and target`() {
        val history = SpeedHistory()
        history.recordReset("Hipge", "rr2---sn-x.googlevideo.com")
        history.recordReset("Hipge", "rr9.sn-x.googlevideo.com")
        assertEquals(2, history.entry("Hipge", "rr1---sn-x.googlevideo.com")!!.resets)
    }

    @Test
    fun `nothing is lost when the history is compacted`() {
        val history = SpeedHistory(maxEntries = 20)
        repeat(200) { i -> history.recordFlow("Hipge", "rr1---sn-n$i.googlevideo.com", "", times(1 * mb, 10_000)) }
        assertTrue("bounded: ${history.entryCount()}", history.entryCount() <= 21)
        val kept = (0 until 200).mapNotNull { history.entry("Hipge", "rr1---sn-n$it.googlevideo.com") }
        val other = history.otherFor("Hipge")
        assertNotNull("the merged totals live in the other bucket", other)
        assertEquals("flows survive", 200L, kept.sumOf { it.flows } + other!!.flows)
        assertEquals("bytes survive", 200 * mb, kept.sumOf { it.bytes } + other.bytes)
    }

    @Test
    fun `the history survives a restart through the file and is written atomically`() {
        val file = File(temp.newFolder("h"), "speed-history.txt")
        var now = 1_794_000_000_000L
        val first = SpeedHistory(file, { now })
        first.recordFlow("🇩🇪 Hipge", "rr2---sn-x.googlevideo.com", "", times(3 * mb, 10_000))
        first.recordReset("🇩🇪 Hipge", "rr2---sn-x.googlevideo.com")
        first.flushIfDirty(force = true)
        assertTrue(file.isFile)
        assertFalse("no temporary file is left", File(file.parentFile, file.name + ".tmp").exists())

        val second = SpeedHistory(file, { now })
        val entry = second.entry("🇩🇪 Hipge", "rr2---sn-x.googlevideo.com")!!
        assertEquals(1, entry.flows)
        assertEquals(1, entry.resets)
        assertEquals(3 * mb, entry.bytes)
        assertEquals(first.entry("🇩🇪 Hipge", "rr2---sn-x.googlevideo.com")!!.ewma, entry.ewma)
    }

    @Test
    fun `writes are throttled and a damaged file is ignored`() {
        val file = File(temp.newFolder("h2"), "speed-history.txt")
        var now = 1_794_000_000_000L
        val history = SpeedHistory(file, { now })
        history.recordFlow("S", "a.example.com", "", times(1 * mb, 5_000))
        history.flushIfDirty(minIntervalMillis = 60_000)
        val firstWrite = file.length()
        history.recordFlow("S", "b.example.com", "", times(1 * mb, 5_000))
        now += 10_000
        history.flushIfDirty(minIntervalMillis = 60_000)
        assertEquals("too early: not rewritten", firstWrite, file.length())
        now += 60_000
        history.flushIfDirty(minIntervalMillis = 60_000)
        assertTrue(file.length() > firstWrite)

        file.writeText("garbage\nnot a history", Charsets.UTF_8)
        assertEquals(0, SpeedHistory(file).entryCount())
        file.writeText("${SpeedHistory.HEADER}\nbroken\tline\n", Charsets.UTF_8)
        assertEquals(0, SpeedHistory(file).entryCount())
    }

    @Test
    fun `the summary names the server the speed class and the slow and fast cache nodes`() {
        val history = SpeedHistory()
        repeat(3) { history.recordFlow("🇩🇪 Hipge", "rr5---sn-1giz7n7l.googlevideo.com", "", times(80 * 1024, 20_000)) }
        repeat(3) { history.recordFlow("🇩🇪 Hipge", "rr1---sn-u15hn5-51.googlevideo.com", "", times(6 * mb, 10_000)) }
        history.recordReset("🇩🇪 Hipge", "rr5---sn-1giz7n7l.googlevideo.com")
        val lines = history.summary()
        assertTrue(lines.first().startsWith("история скоростей: записей 2"))
        val server = lines.single { it.startsWith("история 🇩🇪 Hipge:") }
        assertTrue(server, "сбросов 1" in server)
        assertTrue(server, "медленные узлы: sn-1giz7n7l" in server)
        assertTrue(server, "быстрые узлы: sn-u15hn5-51" in server)
    }

    @Test
    fun `requests without any answer are counted and a short answer is an answer`() {
        val history = SpeedHistory()
        val host = "rr1---sn-5hne6nsy.googlevideo.com"
        history.recordFlow("S", host, "", times(0, 0, pending = 1_000, got = 714))     // the real 204 of the node
        history.recordFlow("S", host, "", times(0, 0, pending = 9_000))                // sent, nothing came
        history.recordFlow("S", host, "", times(0, 0, pending = 400))                  // the player gave up at once (seek)
        history.recordFlow("S", host, "", times(6 * mb, 900, waits = listOf(120, 180)))
        val entry = history.entry("S", host)!!
        assertEquals(4, entry.requests)
        assertEquals(1, entry.unanswered)
        val line = history.summary().single { it.startsWith("история S:") }
        assertTrue(line, "запросов 4, без ответа 1, ответ через 150мс" in line && "(быстро)" in line)
    }

    /** The file of 0.5.39..0.7.17 graded a flow by its whole life, pauses of the player included: those grades must not steer the server choice. */
    @Test
    fun `an old file gives only its flow counters`() {
        val file = File(temp.newFolder("h3"), "speed-history.txt")
        file.writeText("#zkvn-speed 1\nHipge\tyt:sn-5hne6nsr\t40\t21\t14050918\t403000\t34865\t20\t1\t19\t20800\n", Charsets.UTF_8)
        val history = SpeedHistory(file)
        val entry = history.entry("Hipge", "rr4---sn-5hne6nsr.googlevideo.com")!!
        assertEquals(40, entry.flows)
        assertEquals(0, entry.graded + entry.bytes + entry.slow + entry.resets)
        assertNull(history.youtubeAverage("Hipge"))
        history.recordFlow("Hipge", "rr4---sn-5hne6nsr.googlevideo.com", "", times(3 * mb, 1_000))
        history.flushIfDirty(force = true)
        assertEquals(41, SpeedHistory(file).entry("Hipge", "rr4---sn-5hne6nsr.googlevideo.com")!!.flows)
        assertTrue(file.readText().startsWith(SpeedHistory.HEADER))
    }

    @Test
    fun `an empty history has no summary`() {
        assertTrue(SpeedHistory().summary().isEmpty())
    }
}
