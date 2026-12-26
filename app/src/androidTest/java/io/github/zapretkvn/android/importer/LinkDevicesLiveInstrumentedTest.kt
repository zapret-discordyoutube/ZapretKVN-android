package io.github.zapretkvn.android.importer

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The device binding against the LIVE service and the test person of vpnbot, with the app's own import, key store and transports (the doors
 * are public since 2026-12-26). Two runs of the same installed app with a change of the links between them: `-e kvnDevices bind` adds the
 * three subscriptions, `-e kvnDevices follow` refreshes them after the change. The links are pushed as JSON to
 * `/data/local/tmp/kvn-links.json` (the ones that work now). When the links were changed already, `-e kvnDevices rewind` between the two puts
 * the replaced ones of `/data/local/tmp/kvn-links-old.json` back into the bound app: what a phone holds after a change in the bot.
 * Only counts are logged (tag KvnLinkLive), never a link or a key.
 */
@RunWith(AndroidJUnit4::class)
class LinkDevicesLiveInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container = (context.applicationContext as ZapretApplication).container
    private val mode = InstrumentationRegistry.getArguments().getString("kvnDevices")
    private val products = listOf("vless", "hysteria2", "naive")

    private fun say(line: String) {
        Log.i("KvnLinkLive", line)
    }

    /** As the app stores them: without the name of the profile after «#». */
    private fun links(file: String = "kvn-links.json"): Map<String, String> {
        val text = FileInputStream(InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("cat /data/local/tmp/$file").fileDescriptor)
            .use { it.readBytes().toString(Charsets.UTF_8) }.trim()
        assumeTrue("no links on the device", text.startsWith("{"))
        return products.associateWith { HttpSubscriptionFetcher.validatedUrl(JSONObject(text).getString("${it}_subscription_url")) }
    }

    /** Read from the disk each time: what a restarted app would know. */
    private fun device(url: String) = LinkDeviceStore(File(context.noBackupFilesDir, "subscriptions/link-devices.json")).get(url)

    private suspend fun servers(id: String) = JSONObject(container.profileStore.read(id).json).getJSONArray("outbounds").length()

    private suspend fun until(what: String, seconds: Long, done: suspend () -> Boolean) {
        try {
            withTimeout(seconds * 1000) { while (!done()) delay(300) }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("waited $seconds s for: $what")
        }
    }

    @Test
    fun aPhoneIsBoundByTheLinksThatWork() = runBlocking {
        assumeTrue("opt-in: -e kvnDevices bind", mode == "bind")
        val model = container.profilesViewModelFactory.create(io.github.zapretkvn.android.profiles.ProfilesViewModel::class.java)
        for ((product, url) in links()) {
            model.consumeMessage()
            model.importUrl(url, review = true)
            until("the preview of $product", 90) { model.state.value.importPreview != null || model.state.value.message != null }
            assertTrue("$product: no preview, ${model.state.value.message}", model.state.value.importPreview != null)
            model.confirmImport(product)
            until("$product is stored", 90) { model.state.value.profiles.any { it.name == product } && url in container.subscriptionSourceStore.urls() }
            model.consumeImportCompletion()
            until("$product is bound", 60) { device(url)?.credential?.isNotEmpty() == true }
            say("$product: outbounds ${servers(model.state.value.profiles.first { it.name == product }.id)}, bound true, slot ${device(url)?.slot}")
        }
        val keys = links().values.map { device(it)?.credential }.distinct().size
        val report = container.subscriptionAutoRefresher.refreshAll()
        say("keys of this phone: $keys; refreshed ${report.updated}, skipped ${report.skipped}; slots ${links().values.map { device(it)?.slot }}")
        assertTrue("one person is one device", keys == 1)
        assertTrue("the links did not change", container.subscriptionSourceStore.urls() == links().values.toSet())
    }

    @Test
    fun theReplacedLinksArePutBack() = runBlocking {
        assumeTrue("opt-in: -e kvnDevices rewind", mode == "rewind")
        val old = links("kvn-links-old.json")
        val file = LinkDeviceStore(File(context.noBackupFilesDir, "subscriptions/link-devices.json"))
        for ((product, url) in links()) {
            file.move(url, old.getValue(product), file.get(url)!!)
            container.subscriptionSourceStore.replaceLink(url, old.getValue(product))
        }
        assertTrue("the replaced links are stored", container.subscriptionSourceStore.urls() == old.values.toSet())
        assertTrue("with the key of this phone", old.values.all { device(it)?.credential?.isNotEmpty() == true })
        say("the replaced links are in the app again, bound")
    }

    @Test
    fun theLinksChangedInTheBotAreTakenByThemselves() = runBlocking {
        assumeTrue("opt-in: -e kvnDevices follow", mode == "follow")
        val store = container.subscriptionSourceStore
        container.profileStore.initialize()
        val fresh = links()
        val profiles = container.profileStore.profiles.value.filter { it.name in products }
        for (profile in profiles) {
            val old = store.get(profile.id)!!
            say("${profile.name}: the stored link is the new one already ${LinkDevices.sameLink(old.url, fresh.getValue(profile.name))}")
            // An app without a binding: the answer to the replaced link is a message, never a list.
            val told = runCatching { ImportParser.parse(container.subscriptionFetcher.fetch(old), ProfileSource.Url) }
            say("unbound ${profile.name}: " + (told.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "a list"))
        }
        val before = profiles.associate { it.name to servers(it.id) }
        val report = container.subscriptionAutoRefresher.refreshAll()
        val taken = profiles.map { profile ->
            val right = LinkDevices.sameLink(store.get(profile.id)!!.url, fresh.getValue(profile.name))
            say("bound ${profile.name}: the reissued link $right, outbounds ${before[profile.name]} -> ${servers(profile.id)}")
            right
        }
        say("refreshed ${report.updated}, skipped ${report.skipped}")
        assertTrue("every link is the reissued one", taken.size == products.size && taken.all { it })
        assertTrue("every subscription was refreshed", report.updated == products.size)
    }
}
