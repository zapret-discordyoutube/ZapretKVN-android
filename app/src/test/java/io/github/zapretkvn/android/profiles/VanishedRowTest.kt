package io.github.zapretkvn.android.profiles

import io.github.zapretkvn.android.engines.failover.LineScopes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The chosen row leaves the subscription: what stands in its place (the names are those of the real subscription, 2026-12-29). */
class VanishedRowTest {
    private val gone = "🇳🇱 Serln · Tiraven ws"
    private val lines = mapOf(
        gone to ("tiraven" to "serln"), "🇫🇮 Finovenus · Timentry" to ("timentry" to "finovenus"), "🇳🇱 Nlearth · Tiraven" to ("tiraven" to "nlearth"),
        "🇳🇱 Serln · Tiraven" to ("tiraven" to "serln"), "🇳🇱 Hipnil · Rumax" to ("rumax" to "hipnil"),
    )

    @After
    fun restore() {
        LineScopes.line = { null }
        LineScopes.source = { false }
    }

    @Test
    fun theSameLineThenTheSameExitThenTheSameCountry() {
        LineScopes.line = lines::get
        val rows = lines.keys - gone
        assertEquals("🇳🇱 Serln · Tiraven", ManagedProfileEditor.inPlaceOf(gone, rows.toList()))
        assertEquals("🇳🇱 Nlearth · Tiraven", ManagedProfileEditor.inPlaceOf(gone, rows.filter { it != "🇳🇱 Serln · Tiraven" }))
        assertEquals("🇳🇱 Hipnil · Rumax", ManagedProfileEditor.inPlaceOf(gone, listOf("🇫🇮 Finovenus · Timentry", "🇳🇱 Hipnil · Rumax")))
        assertNull("nothing like it: the person is told", ManagedProfileEditor.inPlaceOf(gone, listOf("🇫🇮 Finovenus · Timentry")))
        LineScopes.source = { it == "🇳🇱 Serln · Tiraven" }
        assertEquals("a line only the person may choose is never taken", "🇳🇱 Nlearth · Tiraven", ManagedProfileEditor.inPlaceOf(gone, rows.toList()))
    }
}
