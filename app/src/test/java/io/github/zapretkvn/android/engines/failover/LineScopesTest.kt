package io.github.zapretkvn.android.engines.failover

import io.github.zapretkvn.android.clientreports.LineNoteStore
import io.github.zapretkvn.android.slots.SlotDefinition
import io.github.zapretkvn.android.slots.SlotServer
import io.github.zapretkvn.android.slots.SlotServerAssigner
import io.github.zapretkvn.android.slots.SlotCandidates
import io.github.zapretkvn.android.vpn.runtime.FailoverPlan
import io.github.zapretkvn.android.vpn.runtime.PathSupervisor
import io.github.zapretkvn.clientreports.LineNote
import io.github.zapretkvn.clientreports.ServerIdHeader
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A line only the person may choose: `egress_scope` = "ru_only" of `zapret-server-ids` (vpnbot 2026-12-27). The names are those of the real lines. */
class LineScopesTest {
    @get:Rule
    val temp = TemporaryFolder()

    @After
    fun reset() {
        LineScopes.source = { false }
    }

    private fun header(json: String): String {
        val out = ByteArrayOutputStream()
        DeflaterOutputStream(out).use { it.write(json.toByteArray()) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(out.toByteArray())
    }

    private val ru = "🇷🇺 Сайты РФ · Tiraven"
    private val sent = header(
        """{"$ru":{"server_id":"a","product":"vless","weight":0,"egress_scope":"ru_only","note":{"code":"ru_only","short":"только российские сайты","full":"Для YouTube выберите другую страну."}},
        "🇫🇮 Vdyirus":{"server_id":"b","product":"vless"},"flag":{"server_id":"c","product":"vless","egress_scope":"ru_only"},
        "other":{"server_id":"d","product":"vless","egress_scope":"all","note":"text"},"no line":{"egress_scope":"ru_only"}}""",
    )

    @Test
    fun `the words and the flag come from the header and are kept`() {
        val notes = ServerIdHeader.notes(sent)
        assertEquals(setOf(ru, "flag"), notes.keys)
        assertEquals(LineNote(true, "только российские сайты", "Для YouTube выберите другую страну."), notes[ru])
        val file = File(temp.root, "notes.json")
        LineNoteStore(file).update("https://x.example/a", true, sent)
        val store = LineNoteStore(file)
        assertTrue(store.of(ru)!!.byHand && store.of("$ru · 2")!!.byHand)
        assertNull(store.of("🇫🇮 Vdyirus"))
        store.update("https://foreign.example/a", false, sent)
        store.update("https://x.example/a", true, null)
        assertNull(LineNoteStore(file).of(ru))
    }

    /** The word of 2026-12-28 about UDP: a line without words has a note too, another protocol word is no UDP. */
    @Test
    fun `a line whose exit takes UDP says so and every other one does not`() {
        val header = header(
            """{"🇫🇮 Vdyirus":{"server_id":"b","product":"naive","udp":"uot2-own"},"🇩🇪 Titinothaha":{"server_id":"c","product":"naive","udp":"uot2"},"🇳🇱 Zosen":{"server_id":"d","product":"naive"}}""",
        )
        val file = File(temp.root, "notes.json")
        LineNoteStore(file).update("https://x.example/a", true, header)
        val store = LineNoteStore(file)
        assertEquals(listOf(true, null, null), listOf("🇫🇮 Vdyirus", "🇩🇪 Titinothaha", "🇳🇱 Zosen").map { store.of(it)?.packets })
        assertEquals(LineNote(false, "", "", packets = true), store.of("🇫🇮 Vdyirus"))
    }

    /** «full» of 2026-12-31: since when, and up to three server ids with room; without them the word says nothing. */
    @Test
    fun `a server without room names the servers that have some`() {
        fun one(state: String) = header("""{"line":{"server_id":"b","product":"vless","state":$state}}""")
        val file = File(temp.root, "notes.json")
        LineNoteStore(file).update("https://x.example/a", true, one("""{"word":"full","at":1798750000,"to":["tuzip","bifag","tuzip","sokid","fourth"]}"""))
        val note = LineNoteStore(file).of("line")!!
        assertEquals(1798750000L to listOf("tuzip", "bifag", "sokid"), note.fullAt to note.fullTo)
        assertEquals(0L to false, note.restartAt to note.drops)
        for (spoilt in listOf("""{"word":"full","at":1798750000}""", """{"word":"full","at":1798750000,"to":[]}""", """{"word":"full","at":1798750000,"to":[7,null]}""", """{"word":"full","to":["tuzip"]}""", """{"word":"full","at":"now","to":["tuzip"]}""")) {
            assertEquals(spoilt, emptyMap<String, LineNote>(), ServerIdHeader.notes(one(spoilt)))
        }
    }

    /** The words of 2026-12-31 about the state of a line; every other word and every spoilt moment says nothing. */
    @Test
    fun `the state of a line is read and kept and an unknown word says nothing`() {
        fun one(state: String) = header("""{"line":{"server_id":"b","product":"vless","state":$state}}""")
        val file = File(temp.root, "notes.json")
        LineNoteStore(file).update("https://x.example/a", true, one("""{"word":"reboot","at":1798750000}"""))
        assertEquals(LineNote(false, "", "", restartAt = 1798750000), LineNoteStore(file).of("line"))
        LineNoteStore(file).update("https://x.example/a", true, one("""{"word":"drops"}"""))
        assertEquals(LineNote(false, "", "", drops = true), LineNoteStore(file).of("line"))
        for (bad in listOf("""{"word":"reboot"}""", """{"word":"reboot","at":"1798750000"}""", """{"word":"reboot","at":-5}""", """{"word":"moving","at":1798750000}""", "\"reboot\"", "null", "7"))
            assertTrue(bad, ServerIdHeader.notes(one(bad)).isEmpty())
    }

    @Test
    fun `a line is left ten to five minutes before its restart and opens again half an hour after it`() {
        val at = 1798750000_000L
        fun m(minutes: Double) = at + (minutes * 60_000).toLong()
        assertEquals(listOf(false, true, false, true), listOf(-10.1 to 1.0, -10.0 to 1.0, -5.1 to 0.0, -5.0 to 0.0).map { (minute, spread) -> PlannedRestart.leaveNow(at, m(minute), spread) })
        assertTrue(PlannedRestart.leaveNow(at, m(29.0), 0.0) && !PlannedRestart.leaveNow(at, m(30.0), 1.0) && !PlannedRestart.leaveNow(null, at, 1.0))
        assertTrue(PlannedRestart.noSpare(at, m(-59.0)) && !PlannedRestart.noSpare(at, m(-61.0)) && !PlannedRestart.noSpare(at, m(31.0)))
        assertEquals(listOf(m(30.0), null, null), listOf(1.0, 30.0, -11.0).map { PlannedRestart.closedUntil(at, m(it)) })
    }

    @Test
    fun `the app never gives it to anybody even when nothing else is left`() {
        LineScopes.source = { it == ru }
        fun target(id: String) = FailoverTarget(id, valid = !LineScopes.onlyByHand(id), weight = 0)
        assertTrue(PathSupervisor.rank(FailoverPlan("proxy", "current", "vless", listOf(FailoverTarget("current", true), target(ru))), emptyMap()).isEmpty())
        assertTrue(SlotCandidates.targets(listOf("current", ru), null, "current", emptySet(), emptySet()).none { it.id == ru && it.valid })

        val slot = SlotDefinition(id = "youtube", title = "YouTube")
        val servers = listOf(SlotServer(ru, alive = true, onlyByHand = true))
        assertNull(SlotServerAssigner.assign(listOf(slot), servers).single().serverId)
        assertNull(SlotServerAssigner.assign(listOf(slot), servers, previous = mapOf("youtube" to ru)).single().serverId)
        assertEquals(ru, SlotServerAssigner.assign(listOf(slot.copy(pinned = ru)), servers).single().serverId)
    }
}
