package io.github.zapretkvn.android.vpn

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.config.ConfigAnalyzer
import io.github.zapretkvn.android.config.ParsedConfig
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.FileInputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Many starts in a row on real lines (field, a week to 2026-12-29: 29 % of the failed Android starts ended at 4.8-7 s, the app's own limit). The files
 * /data/local/tmp/kvn-reach-*, one subscription body each, name the lines; kvn-starts says how many starts of each file. A file whose name ends in
 * «dead» begins with a line that never answers: the start has to go on to the next one. A file may also be an AmneziaWG config. No name of a server is
 * printed. The runtime log of the run says when the entry of each line sent its first byte (docs/ARCHITECTURE.md, «The first word of an entry»).
 */
@RunWith(AndroidJUnit4::class)
class ManyStartsInstrumentedTest {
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
    fun everyStartEndsOnTheChosenLineOrOnOneThatWorks() = runBlocking {
        val names = shell("ls /data/local/tmp").lines()
        val files = names.filter { it.startsWith("kvn-reach-") }
        assumeTrue("no real lines here", files.isNotEmpty())
        val count = if ("kvn-starts" in names) shell("cat /data/local/tmp/kvn-starts").toInt() else 5
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        container.profileStore.initialize()
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        val wrong = mutableListOf<String>()
        for (file in files) {
            val body = shell("cat /data/local/tmp/$file")
            val text = if ("://" in body || "[Interface]" in body) body else String(android.util.Base64.decode(body, android.util.Base64.DEFAULT))
            val json = when (val lines = ImportParser.parse(text, ProfileSource.Subscription)) {
                is ImportCandidate.Managed -> ManagedProfileFactory.subscription(lines.servers)
                is ImportCandidate.WireGuard -> lines.json
                is ImportCandidate.RawJson -> lines.json
            }
            val dead = file.endsWith("dead")
            repeat(count) { number ->
                val profile = container.profileStore.create("starts $file $number", json, ProfileSource.RawJson)
                container.uiSettingsStore.setActiveProfile(profile.id)
                val chosen = selected(profile.id)
                val from = SystemClock.elapsedRealtime()
                vpn.start(profile.id)
                val end = withTimeoutOrNull(120_000) { vpn.state.first { it is VpnConnectionState.Connected || it is VpnConnectionState.Error } }
                val moved = selected(profile.id) != chosen
                val word = when (end) {
                    is VpnConnectionState.Connected -> if (moved) "MOVED" else "ok"
                    is VpnConnectionState.Error -> "FAILED ${end.code}"
                    else -> "HUNG"
                }
                Log.i(TAG, "$file ${number + 1}: $word ${SystemClock.elapsedRealtime() - from} ms")
                io.github.zapretkvn.android.diagnostics.RuntimeLog.tailLines(100_000).filter { "шаги до входа" in it || "первый байт от входа" in it }.takeLast(2).forEach { Log.i(TAG, it.takeLast(140)) }
                if (word != if (dead) "MOVED" else "ok") wrong += "$file ${number + 1}: $word"
                stop()
                container.profileStore.delete(profile.id)
            }
        }
        assertTrue("${wrong.size}: ${wrong.joinToString()}", wrong.isEmpty())
    }

    private companion object { const val TAG = "ManyStarts" }
}
