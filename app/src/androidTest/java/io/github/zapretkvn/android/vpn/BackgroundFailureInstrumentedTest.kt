package io.github.zapretkvn.android.vpn

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.MainActivity
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.config.ConfigAnalyzer
import io.github.zapretkvn.android.config.ParsedConfig
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.FileInputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A failure of background threads under a running VPN (owner 2026-12-30: 0.7.41-0.7.44 ended on more than half of the devices that way). The process and
 * the VPN go on. Real lines as in [ManyStartsInstrumentedTest].
 */
@RunWith(AndroidJUnit4::class)
class BackgroundFailureInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private val vpn get() = container.vpnController

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }

    private suspend fun stop() {
        if (vpn.state.value is VpnConnectionState.Stopped) return
        vpn.stop()
        withTimeout(30_000) { vpn.state.first { it is VpnConnectionState.Stopped } }
    }

    @After
    fun restore() = runBlocking {
        stop()
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
        Unit
    }

    private suspend fun selected(id: String): String? =
        ConfigAnalyzer.selectorGroups(ParsedConfig.parse(container.profileStore.read(id).json)).firstOrNull()?.default

    @Test
    fun aFailedBackgroundThreadLeavesTheVpnRunning() = runBlocking {
        val names = shell("ls /data/local/tmp").lines()
        val file = names.firstOrNull { it.startsWith("kvn-reach-") }
        assumeTrue("no real lines here", file != null)
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        container.profileStore.initialize()
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        val body = shell("cat /data/local/tmp/$file")
        val text = if ("://" in body) body else String(android.util.Base64.decode(body, android.util.Base64.DEFAULT))
        val servers = (ImportParser.parse(text, ProfileSource.Subscription) as ImportCandidate.Managed).servers
        val profile = container.profileStore.create("background failure", ManagedProfileFactory.subscription(servers), ProfileSource.RawJson)
        container.uiSettingsStore.setActiveProfile(profile.id)
        vpn.start(profile.id)
        withTimeout(120_000) { vpn.state.first { it is VpnConnectionState.Connected } }
        val pid = android.os.Process.myPid()
        repeat(3) { Thread({ throw InterruptedException("test") }, "background-test").apply { start(); join(10_000) } }
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { error("a coroutine nobody watches") }.join()
        kotlinx.coroutines.delay(5_000)
        assertTrue("the VPN still runs", vpn.state.value is VpnConnectionState.Connected)
        Log.i(TAG, "background failures: the process $pid and the VPN go on")
        stop()
        container.profileStore.delete(profile.id)
    }

    private fun onMain(action: () -> Unit) = android.os.Handler(android.os.Looper.getMainLooper()).post(action)

    private fun window(): MainActivity? {
        var found: MainActivity? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            found = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).filterIsInstance<MainActivity>().firstOrNull()
        }
        return found
    }

    private suspend fun windowOtherThan(old: MainActivity?): MainActivity = withTimeout(60_000) {
        var now = window()
        while (now == null || now === old) { kotlinx.coroutines.delay(300); now = window() }
        now
    }

    private fun open() = context.startActivity(
        android.content.Intent(context, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
    )

    /** Fails once in the next window, at the given moment of its life. */
    private fun failNext(atResume: Boolean, times: Int = 1): () -> Unit {
        val app = context.applicationContext as android.app.Application
        val failing = object : android.app.Application.ActivityLifecycleCallbacks {
            private var left = times
            private fun fail(place: String) { if (--left == 0) app.unregisterActivityLifecycleCallbacks(this); error(place) }
            override fun onActivityCreated(activity: android.app.Activity, state: android.os.Bundle?) { if (!atResume) fail("created") }
            override fun onActivityResumed(activity: android.app.Activity) { if (atResume) fail("resumed") }
            override fun onActivityStarted(activity: android.app.Activity) = Unit
            override fun onActivityPaused(activity: android.app.Activity) = Unit
            override fun onActivityStopped(activity: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(activity: android.app.Activity, state: android.os.Bundle) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) = Unit
        }
        app.registerActivityLifecycleCallbacks(failing)
        return { app.unregisterActivityLifecycleCallbacks(failing) }
    }

    private fun tunnel(): String? {
        val network = context.getSystemService(android.net.ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        return network.allNetworks.firstOrNull { network.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true }?.toString()
    }

    /** Every way a window can fail: a tap, the drawing, a coroutine, the start of the window. The window comes back, the VPN is the very same one. */
    @Test
    fun aFailedWindowIsOpenedAnewAndTheVpnGoesOn() = runBlocking {
        val file = shell("ls /data/local/tmp").lines().firstOrNull { it.startsWith("kvn-reach-") }
        assumeTrue("no real lines here", file != null)
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        shell("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
        container.profileStore.initialize()
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        val body = shell("cat /data/local/tmp/$file")
        val text = if ("://" in body) body else String(android.util.Base64.decode(body, android.util.Base64.DEFAULT))
        val servers = (ImportParser.parse(text, ProfileSource.Subscription) as ImportCandidate.Managed).servers
        val profile = container.profileStore.create("window failure", ManagedProfileFactory.subscription(servers), ProfileSource.RawJson)
        container.uiSettingsStore.setActiveProfile(profile.id)
        vpn.start(profile.id)
        withTimeout(120_000) { vpn.state.first { it is VpnConnectionState.Connected } }
        val tell = container.appCrashStore.onSurvived
        container.appCrashStore.onSurvived = { record ->
            Log.i(TAG, "lived through ${record.exceptionType} ${record.message.orEmpty().take(60)}: " + (record.stack.take(5)).joinToString(" < ") { it.className + "." + it.methodName })
            tell?.invoke(record)
        }
        val tunnel = tunnel()
        assertTrue("there is a tunnel", tunnel != null)
        fun same(place: String) {
            assertTrue("$place: connected", vpn.state.value is VpnConnectionState.Connected)
            org.junit.Assert.assertEquals("$place: the same tunnel", tunnel, tunnel())
            Log.i(TAG, "window failure «$place»: the process and the tunnel go on")
        }
        open()
        var now = windowOtherThan(null)
        val ways = listOf<Pair<String, (MainActivity) -> Unit>>(
            "tap" to { w -> onMain { android.view.View(w).apply { setOnClickListener { error("tap") } }.performClick() } },
            "drawing" to { w -> onMain { w.setContent { error("drawing") } } },
            "coroutine" to { w -> w.lifecycleScope.launch { error("coroutine") } },
            "resumed" to { w -> failNext(atResume = true); onMain { w.recreate() } },
            "created" to { w -> failNext(atResume = false); onMain { w.recreate() } },
        )
        for ((place, fail) in ways) {
            fail(now)
            now = windowOtherThan(now)
            kotlinx.coroutines.delay(3_000)
            assertTrue("$place: the new window stays", window() === now)
            same(place)
            InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()?.let { picture ->
                java.io.File(context.getExternalFilesDir(null), "window-$place.png").outputStream().use { picture.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, it) }
            }
            kotlinx.coroutines.delay(35_000) // two within a minute are opened anew
        }
        kotlinx.coroutines.delay(30_000)
        val enough = failNext(atResume = true, times = Int.MAX_VALUE)
        onMain { error("again and again") }
        kotlinx.coroutines.delay(5_000)
        assertTrue("the window that keeps failing is closed", window() == null)
        same("again and again")
        enough()
        open()
        windowOtherThan(null)
        kotlinx.coroutines.delay(3_000)
        same("opened by hand")
        stop()
        container.profileStore.delete(profile.id)
    }

    private companion object { const val TAG = "ManyStarts" }
}
