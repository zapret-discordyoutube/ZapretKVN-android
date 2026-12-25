package io.github.zapretkvn.android.apps

import io.github.zapretkvn.android.slots.ServiceCatalog
import io.github.zapretkvn.android.slots.ServiceMode
import org.junit.Assert.assertEquals
import org.junit.Test

/** Threads stood in the catalogue of services and not in the list of apps that join the VPN by themselves (owner 2026-12-26). */
class CatalogAgreementTest {
    @Test
    fun `every app of a service that needs the VPN joins it by itself`() {
        val needed = ServiceCatalog.all.filter { it.defaultMode != ServiceMode.Direct }.flatMap { it.packages }.toSet()
        assertEquals(emptySet<String>(), needed - PopularAppSuggestions.packageNames - NOT_BY_THEMSELVES)
    }

    private val instagram = "com.instagram.android"
    private val threads = "com.instagram.barcelona"

    @Test
    fun `Threads joins once at an update, and not against the person's word about Instagram`() {
        fun update(allowed: Set<String>, offered: Set<String>?, blocked: Set<String> = emptySet()) =
            adoptSuggestions(setOf(instagram, threads), allowed, blocked, offered, AppScopeMode.Include)
        assertEquals(setOf(instagram, threads), update(setOf(instagram), setOf(instagram)).allowed)
        assertEquals("Instagram was taken out", emptySet<String>(), update(emptySet(), setOf(instagram)).allowed)
        assertEquals("Threads was taken out", setOf(instagram), update(setOf(instagram), setOf(instagram, threads)).allowed)
        assertEquals(setOf(instagram), update(setOf(instagram), setOf(instagram), blocked = setOf(threads)).allowed)
        assertEquals("a phone with Threads alone", setOf(threads), adoptSuggestions(setOf(threads), emptySet(), emptySet(), emptySet(), AppScopeMode.Include).allowed)
    }

    private companion object {
        /** Apps of the catalogue that are left to the person, each with its reason. */
        val NOT_BY_THEMSELVES = setOf(
            "com.blizzard.messenger", "com.blizzard.bma", // games: another country adds ping, the note of the service says so
        )
    }
}
