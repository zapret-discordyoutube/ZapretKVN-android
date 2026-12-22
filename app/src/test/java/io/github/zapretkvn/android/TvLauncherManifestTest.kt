package io.github.zapretkvn.android

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** The home screen of Android TV shows an app only with a LEANBACK_LAUNCHER activity and a banner; a feature that is required by default hides it from TVs in stores. */
class TvLauncherManifestTest {
    private val androidNamespace = "http://schemas.android.com/apk/res/android"
    private val main = listOf("src/main", "app/src/main").map(::File).first { File(it, "AndroidManifest.xml").exists() }
    private val manifest = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(File(main, "AndroidManifest.xml"))

    private fun elements(tag: String, root: Element = manifest.documentElement): List<Element> =
        root.getElementsByTagName(tag).let { nodes -> (0 until nodes.length).map { nodes.item(it) as Element } }

    private fun Element.android(name: String): String = getAttributeNS(androidNamespace, name)

    @Test
    fun mainActivityIsOnTheHomeScreenOfPhonesAndTvs() {
        val launchers = elements("activity").associate { activity ->
            activity.android("name") to elements("category", activity).map { it.android("name") }.filter { it.endsWith("LAUNCHER") }
        }.filterValues { it.isNotEmpty() }
        assertEquals(
            mapOf(".MainActivity" to listOf("android.intent.category.LAUNCHER", "android.intent.category.LEANBACK_LAUNCHER")),
            launchers,
        )
    }

    @Test
    fun applicationHasTheTvBanner() {
        assertEquals("@drawable/tv_banner", elements("application").single().android("banner"))
        listOf("drawable-xhdpi", "drawable-xxxhdpi").forEach { assertTrue(it, File(main, "res/$it/tv_banner.png").exists()) }
    }

    @Test
    fun touchScreenAndLocationAreOptional() {
        val optional = elements("uses-feature").filter { it.android("required") == "false" }.map { it.android("name") }
        assertTrue(
            optional.containsAll(
                listOf("android.software.leanback", "android.hardware.touchscreen", "android.hardware.location", "android.hardware.location.gps"),
            ),
        )
    }
}
