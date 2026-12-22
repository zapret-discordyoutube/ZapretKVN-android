package io.github.zapretkvn.devicelink

import java.io.File
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import org.junit.Assert.assertEquals

/** A key as AndroidKeyStore makes it: EC P-256 with its own certificate. */
internal fun newLinkKey(): LinkKey {
    val store = File.createTempFile("kvn-link", ".p12").apply { delete() }
    val tool = File(System.getProperty("java.home"), "bin/keytool").path
    val made = ProcessBuilder(
        tool, "-genkeypair", "-alias", "k", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=kvn-link", "-validity", "3650",
        "-storetype", "PKCS12", "-keystore", store.path, "-storepass", "123456",
    ).redirectErrorStream(true).start()
    val said = made.inputStream.readBytes().decodeToString()
    assertEquals(said, 0, made.waitFor())
    val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, "123456".toCharArray()) } }
    store.delete()
    return LinkKey(keys.getKey("k", "123456".toCharArray()) as PrivateKey, keys.getCertificate("k") as X509Certificate)
}
