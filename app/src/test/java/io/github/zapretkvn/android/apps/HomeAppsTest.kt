package io.github.zapretkvn.android.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-25: an app installed from a file ran past the VPN and could not find a home name; nothing on the phone said why. */
class HomeAppsTest {
    private val panel = "com.example.homepanel"
    private val immich = "app.alextran.immich"
    private val chrome = "com.android.chrome"

    private fun app(name: String, fromFile: Boolean = false, system: Boolean = false, enabled: Boolean = true) =
        InstalledApp(packageName = name, label = name, system = system, enabled = enabled, sideloaded = fromFile)

    @Test
    fun `an app past the VPN is let in for the home only, an app of the VPN list is not`() {
        val home = setOf(panel, immich, chrome)
        assertEquals(setOf(immich, panel), HomeApps.homeOnly(AppScopeMode.Include, setOf(chrome), emptySet(), home))
        assertEquals(setOf(panel), HomeApps.homeOnly(AppScopeMode.Exclude, setOf(panel), emptySet(), home))
        // An app without internet stays without it.
        assertEquals(setOf(panel), HomeApps.homeOnly(AppScopeMode.Include, setOf(chrome), setOf(immich), home))
    }

    @Test
    fun `the apps for the home enter the TUN only while Tailscale is on`() {
        val selection = AppSelection(allowedPackages = setOf(chrome), blockedPackages = setOf("com.example.blocked"), homePackages = setOf(panel))
        assertEquals(setOf(chrome, "com.example.blocked"), selection.selectedPackagesForTunBoundary())
        assertEquals(setOf(chrome, "com.example.blocked", panel), selection.selectedPackagesForTunBoundary(withHome = true))
        val direct = AppSelection(allowedPackages = setOf(panel, chrome), mode = AppScopeMode.Exclude, homePackages = setOf(panel))
        assertEquals(setOf(chrome), direct.selectedPackagesForTunBoundary(withHome = true))
        // An empty list of direct apps is refused at the start.
        assertEquals(setOf(panel), direct.copy(allowedPackages = setOf(panel)).selectedPackagesForTunBoundary(withHome = true))
    }

    @Test
    fun `a known client joins once and never against the person`() {
        fun joined(allowed: Set<String> = setOf(chrome), blocked: Set<String> = emptySet(), offered: Set<String> = emptySet(), mode: AppScopeMode = AppScopeMode.Include) =
            HomeApps.adoptKnown(setOf(immich, panel), mode, allowed, blocked, emptySet(), offered)
        assertEquals(setOf(immich), joined())
        assertTrue("already in the VPN", joined(allowed = setOf(immich)).isEmpty())
        assertTrue("blocked by the person", joined(blocked = setOf(immich)).isEmpty())
        assertTrue("taken out by the person", joined(offered = setOf(immich)).isEmpty())
        assertTrue("everything goes through the VPN", joined(mode = AppScopeMode.Exclude).isEmpty())
        assertEquals("kept outside the VPN", setOf(immich), joined(allowed = setOf(immich), mode = AppScopeMode.Exclude))
    }

    @Test
    fun `every app of the phone may be asked for, only the known ones are`() {
        for (name in HomeApps.KNOWN) assertTrue(name, HomeApps.isKnown(name))
        for (name in listOf(chrome, panel, "ru.sberbankmobile", "", "App.Alextran.Immich")) assertFalse(name, HomeApps.isKnown(name))
    }

    @Test
    fun `the question is about apps from a file that run past the VPN`() {
        val state = AppsUiState(
            apps = listOf(app(panel, fromFile = true), app(immich), app(chrome, fromFile = true), app("ru.sberbankmobile", fromFile = true), app("com.vendor.tool", fromFile = true, system = true), app("com.example.off", fromFile = true, enabled = false)),
            allowedPackages = setOf(chrome),
        )
        assertEquals(listOf(panel), HomeApps.toAsk(state).map { it.packageName })
        assertTrue(HomeApps.toAsk(state.copy(homePackages = setOf(panel))).isEmpty())
        assertTrue("not needed, said the person", HomeApps.toAsk(state.copy(homeOffered = setOf(panel))).isEmpty())
        assertTrue(HomeApps.toAsk(state.copy(blockedPackages = setOf(panel))).isEmpty())
        assertTrue("everything goes through the VPN", HomeApps.toAsk(state.copy(scopeMode = AppScopeMode.Exclude, allowedPackages = setOf(chrome))).none { it.packageName == panel })
    }

    @Test
    fun `an installer that is not a store means a file`() {
        // Seen on a Pixel (Android 17), on MIUI and after adb install.
        for (file in listOf(null, "com.android.packageinstaller", "com.google.android.packageinstaller", "com.miui.packageinstaller", "com.android.shell")) assertTrue("$file", HomeApps.isFromFile(file))
        for (store in listOf("com.android.vending", "ru.vk.store", "org.fdroid.fdroid", "com.huawei.appmarket")) assertFalse(store, HomeApps.isFromFile(store))
    }
}
