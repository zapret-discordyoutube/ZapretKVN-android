package io.github.zapretkvn.android.vpn

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import io.nekohasekai.libbox.Libbox
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What the program costs with the screen off while other programs ask a little (owner 2026-12-29: with the screen off nothing of the app itself runs).
 * Real lines (/data/local/tmp/kvn-reach-*), one small request a second from the shell; the CPU of the process and the wake-ups of its threads are
 * written per window. The numbers are for a comparison of builds and settings, so nothing is asserted about them.
 */
@RunWith(AndroidJUnit4::class)
class IdleCostInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private val vpn get() = container.vpnController

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }

    private fun wakeUps(): Long = File("/proc/self/task").listFiles().orEmpty().sumOf { task ->
        runCatching { File(task, "status").readLines().first { it.startsWith("voluntary") }.substringAfter(':').trim().toLong() }.getOrDefault(0L)
    }

    @Test
    fun aLittleTrafficWithTheScreenOff() = runBlocking {
        val files = shell("ls /data/local/tmp").lines().filter { it.startsWith("kvn-reach-") && !it.endsWith("dead") }
        assumeTrue("no real lines here", files.isNotEmpty())
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        container.profileStore.initialize()
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        for (file in files) {
            val body = shell("cat /data/local/tmp/$file")
            val text = if ("://" in body) body else String(android.util.Base64.decode(body, android.util.Base64.DEFAULT))
            val servers = (ImportParser.parse(text, ProfileSource.Subscription) as ImportCandidate.Managed).servers
            val profile = container.profileStore.create("idle $file", ManagedProfileFactory.subscription(servers), ProfileSource.RawJson)
            container.uiSettingsStore.setActiveProfile(profile.id)
            vpn.start(profile.id)
            withTimeout(120_000) { vpn.state.first { it is VpnConnectionState.Connected } }
            shell("input keyevent 223")
            delay(20_000)
            for (processors in listOf(0, 2, 0, 2, 1, 0)) {
                Libbox.setProcessors(processors)
                delay(3_000)
                val cpu = Process.getElapsedCpuTime()
                val wakes = wakeUps()
                val from = SystemClock.elapsedRealtime()
                repeat(WINDOW_SECONDS) {
                    shell("curl -s -m 5 -o /dev/null http://cp.cloudflare.com/generate_204")
                    delay((from + (it + 1) * 1_000L - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                }
                val took = SystemClock.elapsedRealtime() - from
                Log.i(TAG, "$file processors=$processors: cpu ${(Process.getElapsedCpuTime() - cpu) * 1000 / took} ms per s x1000, wake-ups ${(wakeUps() - wakes) * 1000 / took}/s")
            }
            Libbox.setProcessors(0)
            shell("input keyevent 224")
            vpn.stop()
            withTimeout(30_000) { vpn.state.first { it is VpnConnectionState.Stopped } }
            container.profileStore.delete(profile.id)
        }
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
        Unit
    }

    private companion object {
        const val TAG = "ManyStarts"
        const val WINDOW_SECONDS = 40
    }
}
