package io.github.zapretkvn.android.config

import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume

/**
 * The real test person of vpnbot as test data (owner decision 2026-11-25: tests run on real data only).
 *
 * `/root/.config/kvn-test-subscription` (override: environment variable `KVN_TEST_SUBSCRIPTION`) holds one JSON object
 * with the two live subscription URLs of the test person. The app imports the URLs itself, so this fetches them as the
 * app does and runs the app's own importer. Nothing here prints a value of the file or of an imported server.
 * Without the file the tests skip: a skipped test is an honest "unproven", an invented profile would only prove that the
 * test agrees with itself.
 */
object RealSubscription {
    private val path: File = File(System.getenv("KVN_TEST_SUBSCRIPTION") ?: "/root/.config/kvn-test-subscription")

    private fun fetch(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.setRequestProperty("User-Agent", "ZapretKVN")
        connection.connectTimeout = 30_000
        connection.readTimeout = 30_000
        return connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    /** The live VLESS subscription URL of the test person, for tests that run the app's own fetcher against the real service. Never print it. */
    val vlessUrl: String by lazy {
        requireIt()
        Json.parseToJsonElement(path.readText()).jsonObject.getValue("vless_subscription_url").jsonPrimitive.content
    }

    /** The profile the app stores for the VLESS servers (Xray-owned) of the test person, as raw sing-box JSON. */
    val vlessProfile: String by lazy { profileOf("vless_subscription_url") }

    /** The profile for the Hysteria2 servers of the test person. */
    val hysteriaProfile: String by lazy { profileOf("hysteria2_subscription_url") }

    /** The sing-box profile the app stores for the test person's AmneziaWG config. */
    val awgProfile: String by lazy {
        requireIt()
        val text = Json.parseToJsonElement(path.readText()).jsonObject.getValue("awg_conf").jsonPrimitive.content
        (ImportParser.parse(text, ProfileSource.Link) as ImportCandidate.WireGuard).json
    }

    private val naivePath: File = File(System.getenv("KVN_TEST_NAIVE_KEY") ?: "/root/.config/kvn-test-naive-key-android")

    /**
     * The text of the real NaiveProxy test person: the file holds either the subscription URL (since 2026-12-02, two
     * rows) or one key line; a URL is fetched like the app does. Null when the machine has no such file.
     */
    private val naiveBody: String? by lazy {
        if (!naivePath.isFile) return@lazy null
        val text = naivePath.readText().trim()
        if (text.startsWith("https://")) fetch(text) else text
    }

    /** The key lines of the real naive person, decoded from the base64 list when the service sends one. */
    val naiveKeyLines: List<String>? by lazy {
        val body = naiveBody ?: return@lazy null
        val text = if ("://" in body.take(200)) {
            body
        } else {
            String(java.util.Base64.getMimeDecoder().decode(body.trim()), Charsets.UTF_8)
        }
        text.lines().map { it.trim() }.filter { it.startsWith("naive+https://") }
    }

    /** The profile the app stores for the real naive person's servers (the app's own importer, the app's own factory). */
    val naiveProfile: String by lazy {
        Assume.assumeTrue("no real naive test person here (KVN_TEST_NAIVE_KEY)", naivePath.isFile)
        val managed = ImportParser.parse(naiveBody!!, ProfileSource.Url) as ImportCandidate.Managed
        ManagedProfileFactory.subscription(managed.servers)
    }

    fun requireIt() = Assume.assumeTrue("no real test subscription here (KVN_TEST_SUBSCRIPTION)", path.isFile)

    private fun profileOf(key: String): String {
        requireIt()
        val url = Json.parseToJsonElement(path.readText()).jsonObject.getValue(key).jsonPrimitive.content
        val candidate = ImportParser.parse(fetch(url), ProfileSource.Url)
        val managed = candidate as ImportCandidate.Managed
        return ManagedProfileFactory.subscription(managed.servers)
    }
}
