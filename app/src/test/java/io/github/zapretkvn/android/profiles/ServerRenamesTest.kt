package io.github.zapretkvn.android.profiles

import io.github.zapretkvn.android.config.ConfigAnalyzer
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.slots.ServerRef
import io.github.zapretkvn.android.slots.SlotPins
import io.github.zapretkvn.android.ui.FavoriteServers
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The service renames its lines on 2026-12-27: the stars and the servers fixed for services must follow. */
class ServerRenamesTest {
    private val id = "0123456789abcdef0123456789abcdef"

    @Test
    fun `stars and fixed servers of this profile follow the new names`() {
        val names = mapOf("old" to "new")
        val stars = setOf(FavoriteServers.token(id, "old"), FavoriteServers.token(id, "other"), FavoriteServers.token("f".repeat(32), "old"))
        assertEquals(
            setOf(FavoriteServers.token(id, "new"), FavoriteServers.token(id, "other"), FavoriteServers.token("f".repeat(32), "old")),
            FavoriteServers.renamed(stars, id, names),
        )
        val pins = mapOf("ai" to ServerRef(id, "old").encode(), "video" to "old", "chat" to ServerRef("f".repeat(32), "old").encode())
        assertEquals(ServerRef(id, "new").encode(), SlotPins.renamed(pins, id, names, active = true).getValue("ai"))
        assertEquals("new", SlotPins.renamed(pins, id, names, active = true).getValue("video"))
        assertEquals("a pin without a profile belongs to the active one", "old", SlotPins.renamed(pins, id, names, active = false).getValue("video"))
        assertEquals(pins.getValue("chat"), SlotPins.renamed(pins, id, names, active = true).getValue("chat"))
    }

    /** On the real list of the test person: `KVN_REAL_BODY` = a file with the body of the VLESS subscription (never committed, nothing of it is printed). */
    @Test
    fun `every line of the real subscription is found under its new name`() {
        val body = System.getenv("KVN_REAL_BODY")?.let(::File)?.takeIf { it.isFile }
        assumeTrue("no real subscription given", body != null)
        val before = (ImportParser.parse(body!!.readText(), ProfileSource.Url) as ImportCandidate.Managed).servers
        val after = before.map { it.copy(displayName = "Playfindep · " + it.displayName.reversed()) }
        val old = ManagedProfileFactory.subscription(before)
        val new = ManagedProfileEditor.refreshServers(old, after).json
        val expected = ManagedProfileFactory.stableTags(before).zip(ManagedProfileFactory.stableTags(after)).toMap()
        val found = ServerRenames.between(old, new)
        println("renamed lines: ${found.size} of ${expected.size}")
        assertTrue("wrong name for a line", found.all { (from, to) -> expected[from] == to })
        assertEquals(expected.size, found.size)
        // The numbers shift: the first line of the list is removed and every other one takes the name of the line above it.
        val shifted = after.drop(1).mapIndexed { i, server -> server.copy(displayName = after[i].displayName) }
        val third = ConfigAnalyzer.selectServer(new, ConfigAnalyzer.MANAGED_SELECTOR_TAG, ManagedProfileFactory.stableTags(after)[2])
        val refreshed = ManagedProfileEditor.refreshServers(third, shifted)
        assertEquals("the choice follows the line, not the number", ManagedProfileFactory.stableTags(shifted)[1], refreshed.selectedTag)
        assertEquals("the stars too", ManagedProfileFactory.stableTags(shifted)[1], ServerRenames.between(new, refreshed.json)[ManagedProfileFactory.stableTags(after)[2]])
        assertEquals("nothing changed: nothing to move", emptyMap<String, String>(), ServerRenames.between(old, old))
    }
}
