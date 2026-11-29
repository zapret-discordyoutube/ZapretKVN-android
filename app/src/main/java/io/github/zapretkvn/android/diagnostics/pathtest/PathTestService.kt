package io.github.zapretkvn.android.diagnostics.pathtest

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.FileProvider
import io.github.zapretkvn.android.BuildConfig
import io.github.zapretkvn.android.config.ManagedHealthProbe
import io.github.zapretkvn.android.diagnostics.DiagnosticExporter
import io.github.zapretkvn.android.profiles.ProfileStore
import io.github.zapretkvn.android.vpn.VpnConnectionState
import io.github.zapretkvn.android.vpn.VpnController
import java.io.File
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/**
 * "Check connection": runs the path test on the saved servers and hands the owner ONE full log (text) to share. The same
 * log (text and JSONL) is kept as the last result and rides inside the next diagnostic archive.
 *
 * Uses the app's real client code only: `libnaive.so` for the real-client step, the platform stacks for DNS, TCP and the
 * TLS control. See `.memory/path-test-module-design.md`.
 */
class PathTestService(
    context: Context,
    private val profileStore: ProfileStore,
    private val vpnController: VpnController,
    /** The active profile's id: the server to test by default is that profile's selected server. */
    private val activeProfileId: suspend () -> String? = { null },
) {
    private val appContext = context.applicationContext
    private val mutex = Mutex()
    private val keepDirectory = File(appContext.noBackupFilesDir, "path-test")

    /** The last full log as diagnostic-archive entries (empty if no run happened yet). */
    fun lastLogEntries(): List<Pair<String, ByteArray>> = listOf(LAST_TEXT, LAST_JSONL).mapNotNull { name ->
        File(keepDirectory, name).takeIf { it.isFile }?.let { "path-test/$name" to it.readBytes() }
    }

    /**
     * @param includeHostNames the owner's explicit tick for THIS run: real host names in the log instead of `ep-…` refs.
     * @param onProgress finished hosts over total hosts.
     */
    suspend fun run(includeHostNames: Boolean, allServers: Boolean, onProgress: (Int, Int) -> Unit): Intent = mutex.withLock {
        val sources = withContext(Dispatchers.IO) {
            profileStore.profiles.value.mapNotNull { meta ->
                runCatching { PathTestTargets.Source(meta.id, profileStore.read(meta.id).json) }.getOrNull()
            }
        }
        val active = activeProfileId()
        // Cancelling the caller's coroutine interrupts the blocking pass (sleeps, sockets, the naive child is killed in `finally`).
        runInterruptible(Dispatchers.IO) {
            val control = ManagedHealthProbe.endpoints.first().host
            val targets = PathTestTargets.from(sources, control, activeProfileId = active, allServers = allServers)
            val naive = File(appContext.applicationInfo.nativeLibraryDir, "libnaive.so")
            val steps = PathTestSteps()
            val probe = NaiveClientProbe(naive)
            val started = System.currentTimeMillis()
            val notInScope = { kind: String -> kind != "naive" && kind != "control" }
            val outcome = PathTestRunner(
                dns = { steps.dns(it.host) },
                tcp = { steps.tcp(it.host, it.port) },
                // For non-naive protocols a TLS handshake with the server's own name proves nothing (REALITY and others
                // answer differently), so the control and the real-client steps are honestly "not run" for them.
                platformTls = { t ->
                    if (notInScope(t.kind)) skipped(PathStep.PlatformTls) else steps.platformTls(t.host, t.port)
                },
                realClient = { t ->
                    when {
                        t.kind == "control" -> controlAnswer(steps, t)
                        notInScope(t.kind) -> skipped(PathStep.RealClient)
                        else -> probe.attempt(t)
                    }
                },
            ).run(targets) { done, total -> onProgress(done, total) }

            val vpnActive = vpnController.state.value.let { it is VpnConnectionState.Connected || it is VpnConnectionState.Starting }
            val env = PathTestEnvironment(
                appName = "Zapret KVN",
                appVersion = BuildConfig.VERSION_NAME,
                startedAtEpochMillis = started,
                timeZoneId = TimeZone.getDefault().id,
                networkType = underlyingNetworkType(),
                vpnActive = vpnActive,
                privateDnsMode = "see diagnostic.json",
                clientBinary = if (naive.canExecute()) "libnaive.so" else "missing",
                notes = buildList {
                    add("tcp leg: the running client reaches the server through the core's loopback forwarder; here naive dials the server itself. TLS, and with it the fingerprint, is naive's in both.")
                    add("only naive servers have the real-client step in this release; other protocols get DNS and TCP only.")
                    add(if (allServers) "all saved servers, one at a time with a 10-20 s pause between them" else "one server: the selected server of the active profile")
                    if (vpnActive) add("the VPN was active: the app's own test traffic may have taken the VPN path; switch the VPN off for a clean network measurement.")
                },
            )
            val text = PathTestLog.renderText(env, outcome.results, outcome.verdicts, includeHostNames)
            val jsonl = PathTestLog.renderJsonLines(env, outcome.results, outcome.verdicts, includeHostNames).joinToString("\n")
            keepDirectory.mkdirs()
            File(keepDirectory, LAST_TEXT).writeText(text)
            File(keepDirectory, LAST_JSONL).writeText(jsonl)
            shareIntent(text)
        }
    }

    /** The control host is judged with the platform stack only: it is not a naive server, so no naive step exists for it. */
    private fun controlAnswer(steps: PathTestSteps, target: PathTarget): PathAttempt =
        steps.platformTls(target.host, target.port).copy(step = PathStep.RealClient)

    private fun skipped(step: PathStep) = PathAttempt(step, PathOutcome.NotRun, 0, "protocol_not_covered", System.currentTimeMillis())

    private fun shareIntent(text: String): Intent {
        val directory = File(appContext.cacheDir, DiagnosticExporter.DIRECTORY_NAME).apply { mkdirs() }
        val file = File(directory, "zapret-kvn-path-test.txt").apply { writeText(text) }
        val uri = FileProvider.getUriForFile(appContext, "${BuildConfig.APPLICATION_ID}.fileprovider", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Zapret KVN — проверка соединения")
            clipData = ClipData.newRawUri("Zapret KVN path test", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /** The physical network, not the VPN: the answer to "wifi or mobile" must survive an active tunnel. */
    private fun underlyingNetworkType(): String {
        val manager = appContext.getSystemService(ConnectivityManager::class.java) ?: return "unknown"
        val capabilities = manager.allNetworks.mapNotNull { manager.getNetworkCapabilities(it) }
            .filter { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
        val best = capabilities.firstOrNull { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } ?: capabilities.firstOrNull()
        return when {
            best == null -> "none"
            best.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            best.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            best.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
    }

    private companion object {
        const val LAST_TEXT = "last.txt"
        const val LAST_JSONL = "last.jsonl"
    }
}
