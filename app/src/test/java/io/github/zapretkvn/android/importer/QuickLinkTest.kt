package io.github.zapretkvn.android.importer

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The quick links are held to shared/quick-links-cases.json, the same file the Windows app is held to; the manifest names the same schemes. */
class QuickLinkTest {
    private fun up(path: String) = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, path) }.first(File::isFile).readText()
    private val shared = Json.parseToJsonElement(up("shared/quick-links-cases.json")).jsonObject
    private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.contentOrNull
    private fun list(json: JsonObject, key: String) = json.getValue(key).jsonArray.map { it.jsonPrimitive.content }.toSet()

    @Test
    fun `every link is read as written for both apps`() {
        for (case in shared.getValue("cases").jsonArray.map { it.jsonObject }) {
            val expected = when (case.text("kind")) {
                "Import" -> QuickLink.Import(case.text("url")!!, case.text("title"))
                "Raw" -> QuickLink.Raw(case.text("text")!!)
                "Open" -> QuickLink.Open(case.text("page")!!)
                "Connect" -> QuickLink.Connect
                "Disconnect" -> QuickLink.Disconnect
                "Toggle" -> QuickLink.Toggle
                "Update" -> QuickLink.Update
                else -> QuickLink.Unknown
            }
            val read = QuickLink.parse(case.text("link")!!)
            assertTrue("${case.text("name")}: $read", expected == read)
        }
    }

    @Test
    fun `the lists and the manifest are the same as in the shared file`() {
        val schemes = shared.getValue("schemes").jsonObject
        assertEquals(schemes.text("own"), QuickLink.OWN)
        assertEquals(list(schemes, "clientsRaw"), QuickLink.CLIENTS_RAW)
        assertEquals(list(schemes, "clients"), QuickLink.CLIENTS)
        assertEquals(list(schemes, "servers"), QuickLink.SERVERS)
        assertEquals(list(shared, "pages"), QuickLink.PAGES)
        val manifest = up("app/src/main/AndroidManifest.xml")
        val named = Regex("<data android:scheme=\"([^\"]+)\"").findAll(manifest).map { it.groupValues[1] }.toSet() - setOf("content", "file")
        assertEquals(QuickLink.CLIENTS_RAW + QuickLink.CLIENTS + QuickLink.SERVERS + QuickLink.OWN, named.filter { it != "https" && it != "tg" }.toSet())
    }

    @Test
    fun `a shared text gives its link and an ordinary text gives none`() {
        assertEquals("https://panel.example/sub", QuickLink.inText("Моя подписка: https://panel.example/sub спасибо"))
        assertEquals("vless://id@one.example:443#One", QuickLink.inText(" vless://id@one.example:443#One\n"))
        assertNull(QuickLink.inText("просто текст"))
        assertFalse(QuickLink.handles("https://panel.example"))
        assertEquals("panel.example", QuickLink.site("https://panel.example:8443/sub?token=1#x"))
    }
}
