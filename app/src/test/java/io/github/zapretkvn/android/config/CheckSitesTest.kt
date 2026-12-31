package io.github.zapretkvn.android.config

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class CheckSitesTest {
    private val agreed = "https://cp.cloudflare.com/generate_204,https://www.gstatic.com/generate_204,https://captive.apple.com/hotspot-detect.html,https://connectivity-check.ubuntu.com/"

    @Test
    fun theAgreedListIsTheBuiltInOneAndAnotherTakesItsPlace() {
        assertEquals(CheckSites.builtIn, CheckSites.parse(agreed))
        assertEquals(
            listOf("https://a.example.com/x", "https://b.example.org/", "https://c.example.net/y"),
            CheckSites.parse("https://a.example.com/x, https://b.example.org/ ,https://c.example.net/y,https://A.example.com/again").map { it.url },
        )
        assertEquals(6, CheckSites.parse((1..9).joinToString(",") { "https://s$it.example.com/" }).size)
    }

    @Test
    fun aSpoiltOrShortListIsNotTaken() {
        for (value in listOf(
            null, "", "https://one.example.com/,https://two.example.com/", "http://a.example.com/,http://b.example.com/,http://c.example.com/",
            "https://user:pass@a.example.com/,https://10.0.0.1/,https://c.example.com:8443/,https://localhost/",
        )) assertSame(CheckSites.builtIn, CheckSites.parse(value))
    }

    @Test
    fun allButOneMustSayNothing() = assertEquals(listOf(3, 2, 5), listOf(4, 3, 6).map(CheckSites::silentOf))

    @Test
    fun onlyOurServiceSetsTheListAndItsAbsenceBringsTheBuiltInOneBack() {
        val file = File.createTempFile("check-sites", ".txt").also { it.delete() }
        val store = CheckSitesStore(file)
        store.update(false, agreed)
        assertNull(store.read())
        store.update(true, agreed)
        assertEquals(agreed, store.read())
        store.update(true, null)
        assertNull(store.read())
    }
}
