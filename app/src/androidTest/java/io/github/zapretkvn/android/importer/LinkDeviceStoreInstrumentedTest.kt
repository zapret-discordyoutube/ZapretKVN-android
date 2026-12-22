package io.github.zapretkvn.android.importer

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The key of a link device in the real Android key store: written encrypted, read after a restart, lost with the key store's key without breaking anything. */
@RunWith(AndroidJUnit4::class)
class LinkDeviceStoreInstrumentedTest {
    private val alias = "kvn-link-device-test"
    private val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "link-devices-test.json").also { it.delete() }
    private val url = "https://links.example/vless/v1/AbCdEfGhIjKlMnOpQrStUv/" + "a".repeat(43)

    @After
    fun clean() {
        file.delete()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
    }

    @Test
    fun theKeyIsStoredEncryptedAndReadAfterARestart() {
        val credential = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
        val store = LinkDeviceStore(file, KeystoreBox(alias))
        assertTrue(store.canKeep())
        assertTrue(store.put(url, LinkDevice(credential, slot = 2)))
        assertFalse(credential in file.readText())
        assertFalse(url in file.readText())
        assertEquals(LinkDevice(credential, slot = 2), LinkDeviceStore(file, KeystoreBox(alias)).get(url))

        // The key store was wiped (a changed lock screen on some phones): the device binds itself again, nothing throws.
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        assertNull(LinkDeviceStore(file, KeystoreBox(alias)).get(url))
    }
}
