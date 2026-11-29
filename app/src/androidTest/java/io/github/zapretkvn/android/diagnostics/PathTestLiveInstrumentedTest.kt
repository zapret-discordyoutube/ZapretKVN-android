package io.github.zapretkvn.android.diagnostics

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.diagnostics.pathtest.NaiveClientProbe
import io.github.zapretkvn.android.diagnostics.pathtest.PathTarget
import io.github.zapretkvn.android.diagnostics.pathtest.PathTestEnvironment
import io.github.zapretkvn.android.diagnostics.pathtest.PathTestLog
import io.github.zapretkvn.android.diagnostics.pathtest.PathTestRunner
import io.github.zapretkvn.android.diagnostics.pathtest.PathTestSteps
import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Opt-in live run of the path-test module on a device, with the app's REAL stock naive client (`libnaive.so` from the
 * app's native library directory) and DUMMY credentials.
 *
 * `-e kvnPathTestHosts host:port,host:port` (the first listed host is treated as the control). `-e kvnPathTestRounds N`
 * (default 4). Writes `path-test-live.txt` and `path-test-live.jsonl` into the app's external files directory; host names
 * stay masked as `ep-…` unless `-e kvnPathTestNames 1` is passed.
 */
class PathTestLiveInstrumentedTest {
    @Test
    fun livePathTest() {
        val args = InstrumentationRegistry.getArguments()
        val hosts = args.getString("kvnPathTestHosts").orEmpty()
        assumeTrue("opt-in: pass -e kvnPathTestHosts host:port,host:port", hosts.isNotBlank())
        val rounds = args.getString("kvnPathTestRounds")?.toIntOrNull() ?: 4
        val names = args.getString("kvnPathTestNames") == "1"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val naive = File(context.applicationInfo.nativeLibraryDir, "libnaive.so")

        val targets = hosts.split(',').mapIndexed { index, entry ->
            val host = entry.substringBeforeLast(':')
            val port = entry.substringAfterLast(':', "443").toInt()
            PathTarget(ref = "ep-live%02d".format(index), host = host, port = port, control = index == 0)
        }
        val steps = PathTestSteps()
        val probe = NaiveClientProbe(naive)
        val started = System.currentTimeMillis()
        val outcome = PathTestRunner(
            dns = { steps.dns(it.host) },
            tcp = { steps.tcp(it.host, it.port) },
            platformTls = { steps.platformTls(it.host, it.port) },
            realClient = { probe.attempt(it) },
            attempts = rounds,
            spacingMillis = 500,
        ).run(targets)

        val env = PathTestEnvironment(
            appName = "Zapret KVN",
            appVersion = "instrumented",
            startedAtEpochMillis = started,
            timeZoneId = java.util.TimeZone.getDefault().id,
            networkType = "emulator",
            vpnActive = false,
            privateDnsMode = "unknown",
            clientBinary = "libnaive.so exists=${naive.exists()} abi=${Build.SUPPORTED_ABIS.first()}",
            notes = listOf("live instrumented run, ${targets.size} hosts, $rounds rounds"),
        )
        val dir = context.getExternalFilesDir(null)!!
        File(dir, "path-test-live.txt").writeText(PathTestLog.renderText(env, outcome.results, outcome.verdicts, names))
        File(dir, "path-test-live.jsonl").writeText(
            PathTestLog.renderJsonLines(env, outcome.results, outcome.verdicts, names).joinToString("\n"),
        )
    }
}
