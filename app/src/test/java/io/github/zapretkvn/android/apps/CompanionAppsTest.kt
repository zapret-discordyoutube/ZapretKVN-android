package io.github.zapretkvn.android.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The packages of the owner's phone (journal of 2026-12-25) and of the APKs of MicroG RE 7.6.3 and Morphe MicroG 8.0.0. */
class CompanionAppsTest {
    private val morphe = "app.morphe.android.youtube"
    private val music = "app.revanced.android.apps.youtube.music"
    private val oldMicroG = "app.revanced.android.gms"
    private val newMicroG = "app.morphe.android.gms"
    private val gemini = GEMINI_PACKAGE
    private val google = GOOGLE_APP_PACKAGE
    private val chrome = "com.android.chrome"
    private val phone = setOf(morphe, music, oldMicroG, chrome, gemini, google)

    private fun follow(mode: AppScopeMode, ticked: Set<String>, offered: Set<String> = emptySet(), blocked: Set<String> = emptySet(), installed: Set<String> = phone) =
        CompanionApps.follow(installed, mode, ticked, blocked, offered)

    @Test
    fun `the service an app signs in through goes into the VPN with it, once`() {
        val first = follow(AppScopeMode.Include, setOf(morphe, chrome))
        assertEquals(setOf(morphe, chrome, oldMicroG), first.ticked)
        assertEquals(setOf(oldMicroG), first.toVpn)
        // Cleared by the person: it is not brought back.
        val cleared = CompanionApps.afterChoice(oldMicroG, false, phone, AppScopeMode.Include, first.ticked, emptySet(), first.offered)
        assertEquals(setOf(morphe, chrome), cleared.ticked)
        assertEquals(cleared.ticked, follow(AppScopeMode.Include, cleared.ticked, cleared.offered).ticked)
    }

    @Test
    fun `nothing is added without the app, without the companion, or against a block`() {
        assertEquals(setOf(chrome), follow(AppScopeMode.Include, setOf(chrome)).ticked)
        assertEquals(setOf(morphe), follow(AppScopeMode.Include, setOf(morphe), installed = setOf(morphe)).ticked)
        assertEquals(setOf(morphe), follow(AppScopeMode.Include, setOf(morphe), blocked = setOf(oldMicroG)).ticked)
        // A later installed MicroG is a new decision.
        val later = follow(AppScopeMode.Include, setOf(morphe), offered = setOf(oldMicroG), installed = phone + newMicroG)
        assertEquals(setOf(morphe, newMicroG), later.ticked)
    }

    @Test
    fun `past the VPN the pair does not part either, and one app through the VPN takes the shared service there`() {
        val split = follow(AppScopeMode.Exclude, setOf(oldMicroG, chrome))
        assertEquals("Morphe goes through the VPN, so its service does", setOf(chrome), split.ticked)
        assertEquals(setOf(oldMicroG), split.toVpn)
        val direct = follow(AppScopeMode.Exclude, setOf(morphe, music))
        assertEquals(setOf(morphe, music, oldMicroG), direct.ticked)
        assertTrue("nobody is told about a service that left the VPN", direct.toVpn.isEmpty())
        assertEquals("the music app still needs it in the VPN", setOf(morphe), follow(AppScopeMode.Exclude, setOf(morphe)).ticked)
    }

    @Test
    fun `ticking an app takes the service along at once, clearing the last one lets it go`() {
        val both = CompanionApps.afterChoice(morphe, true, phone, AppScopeMode.Include, setOf(chrome), emptySet(), emptySet())
        assertEquals(setOf(chrome, morphe, oldMicroG), both.ticked)
        val two = CompanionApps.afterChoice(music, true, phone, AppScopeMode.Include, both.ticked, emptySet(), both.offered)
        val one = CompanionApps.afterChoice(morphe, false, phone, AppScopeMode.Include, two.ticked, emptySet(), two.offered)
        assertEquals("the music app still needs it", setOf(chrome, music, oldMicroG), one.ticked)
        assertEquals(setOf(chrome), CompanionApps.afterChoice(music, false, phone, AppScopeMode.Include, one.ticked, emptySet(), one.offered).ticked)
    }

    @Test
    fun `Gemini brings the Google app, which keeps its own place when Gemini is cleared`() {
        assertEquals(setOf(gemini, google), follow(AppScopeMode.Include, setOf(gemini)).ticked)
        assertEquals(setOf(gemini), follow(AppScopeMode.Include, setOf(gemini), blocked = setOf(google)).ticked)
        assertEquals("cleared once before 0.7.25", setOf(gemini), follow(AppScopeMode.Include, setOf(gemini), offered = setOf(google)).ticked)
        assertEquals(setOf(google), CompanionApps.afterChoice(gemini, false, phone, AppScopeMode.Include, setOf(gemini, google), emptySet(), emptySet()).ticked)
    }

    @Test
    fun `the list names the app that brought the service`() {
        assertEquals(morphe, CompanionApps.broughtBy(oldMicroG, setOf(morphe, oldMicroG)))
        assertNull(CompanionApps.broughtBy(oldMicroG, setOf(oldMicroG)))
        assertNull(CompanionApps.broughtBy(oldMicroG, setOf(morphe)))
        assertNull(CompanionApps.broughtBy(chrome, setOf(morphe, chrome)))
    }
}
