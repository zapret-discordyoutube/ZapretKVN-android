package io.github.zapretkvn.android.clientreports

import android.net.Network
import android.os.SystemClock
import io.github.zapretkvn.clientreports.ReportCheck
import io.github.zapretkvn.clientreports.ReportChecks
import io.github.zapretkvn.networkbootstrap.TrustedDnsOutcome
import io.github.zapretkvn.networkbootstrap.TrustedDohResolver
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Туннель поднят, данных нет (владелец 19.11.2026): тот же сервис проверки связи по адресу (`tunnel_a`: без DNS в
 * туннеле) и по имени (`tunnel_b`: DNS через туннель) через VPN, и те же два мимо VPN (`direct_a`/`direct_b`). Адрес
 * даёт наш DoH по основной сети. Внутри туннеля проба не видна ТСПУ как отдельная; прямые идут к обычному
 * generate_204, как у любой проверки связи. Сервер не трогается: путь до него туннель уже доказал. Те же шаги, что у
 * Windows `probe.NoDataProbe`.
 */
internal class NoDataProbe(
    private val physical: () -> Network?,
    private val vpn: () -> Network?,
    private val random: Random,
    private val trusted: TrustedDohResolver = TrustedDohResolver(),
) {
    /**
     * [onLine]: the tunnel still leads through the line the failure is about. The app may take another line within a second of a failure, and until
     * 0.7.40 the answers of that line were sent as if the failed one were alive; now an answer counts only when the line is the same before and after.
     */
    suspend fun run(onLine: () -> Boolean = { true }): Map<String, ReportCheck> = withContext(Dispatchers.IO) {
        val tunnel = vpn() ?: return@withContext emptyMap()
        val direct = physical()
        val (name, path) = ENDPOINTS.random(random)
        val address = direct?.let { network ->
            (runCatching { trusted.resolve(network, name) }.getOrNull() as? TrustedDnsOutcome.Addresses)
                ?.value?.firstOrNull { it is Inet4Address }
        }
        fun fetch(network: Network, at: InetAddress?, host: String, where: String): (Progress) -> String = { https(network, at, host, where, it); ReportChecks.ANSWERED }
        val plan = mutableListOf<Pair<String, (Progress) -> String>>("tunnel_b" to fetch(tunnel, null, name, path))
        if (address != null) plan += "tunnel_a" to fetch(tunnel, address, name, path)
        if (ReportChecks.v4Live) {
            // Reports v4: the same check on ANOTHER provider's network, and one query through the core's own resolver.
            val (other, otherPath) = otherProvider(name)
            plan += ReportChecks.TUNNEL_C to fetch(tunnel, null, other, otherPath)
            plan += ReportChecks.TUNNEL_DNS to { _ -> tunnelDns(tunnel) }
        }
        plan.shuffle(random)
        if (direct != null) {
            val straight = mutableListOf<Pair<String, (Progress) -> String>>("direct_b" to fetch(direct, null, name, path))
            if (address != null) straight += "direct_a" to fetch(direct, address, name, path)
            straight.shuffle(random)
            plan += straight
        }
        val found = LinkedHashMap<String, ReportCheck>()
        plan.forEach { (probe, work) ->
            val throughTunnel = probe.startsWith("tunnel_")
            if (throughTunnel && !onLine()) return@forEach
            val started = SystemClock.elapsedRealtime()
            val progress = Progress()
            val result = try {
                work(progress)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IOException) {
                val millis = SystemClock.elapsedRealtime() - started
                lookupResult(progress.stage, millis)
                    ?: ProbeErrors.result(error, connected = connectedFor(progress.stage, tunnel = throughTunnel))
            } catch (_: Exception) {
                ReportChecks.UNKNOWN
            }
            if (throughTunnel && !onLine()) return@forEach
            found[probe] = ReportCheck(result, ReportChecks.clampMillis(SystemClock.elapsedRealtime() - started))
        }
        found
    }

    /**
     * `tunnel_dns`: a fresh name (a random label under a large real domain, so no cache answers) through the VPN
     * network, whose DNS is the core's own resolver. An address is `answered`; a quick «no such host» is the resolver's
     * own `nxdomain` (the path works); a failure after [LOOKUP_SILENT_MILLIS] is `timeout`.
     */
    private fun tunnelDns(tunnel: Network): String {
        val started = SystemClock.elapsedRealtime()
        val label = "kvn" + (1..10).map { "0123456789abcdef"[random.nextInt(16)] }.joinToString("")
        return try {
            tunnel.getAllByName("$label.${DNS_PROBE_DOMAINS.random(random)}")
            ReportChecks.ANSWERED
        } catch (_: java.net.UnknownHostException) {
            if (SystemClock.elapsedRealtime() - started >= LOOKUP_SILENT_MILLIS) ReportChecks.TIMEOUT else ReportChecks.NXDOMAIN
        }
    }

    /** How far one probe got: the name lookup, the TCP connect, or the exchange over an open connection. */
    internal enum class Stage { LOOKUP, CONNECT, EXCHANGE }

    internal class Progress(var stage: Stage = Stage.LOOKUP)

    /** HEAD по HTTPS через [network]: к литеральному [address] (без DNS) или по имени (DNS этой сети). */
    private fun https(network: Network, address: InetAddress?, name: String, path: String, progress: Progress) {
        val target = address ?: network.getAllByName(name).first()
        progress.stage = Stage.CONNECT
        network.socketFactory.createSocket().use { raw ->
            raw.connect(InetSocketAddress(target, 443), TIMEOUT_MILLIS)
            progress.stage = Stage.EXCHANGE
            raw.soTimeout = TIMEOUT_MILLIS
            val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, name, 443, true) as SSLSocket
            tls.use { socket ->
                socket.startHandshake()
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(name, socket.session)) throw IOException("name")
                socket.outputStream.apply {
                    write("HEAD $path HTTP/1.1\r\nHost: $name\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    flush()
                }
                val head = ByteArray(5)
                var read = 0
                while (read < head.size) {
                    val count = socket.inputStream.read(head, read, head.size - read)
                    if (count < 0) throw java.io.EOFException("no HTTP answer")
                    read += count
                }
                if (String(head, Charsets.US_ASCII) != "HTTP/") throw IOException("no HTTP answer")
            }
        }
    }

    companion object {
        const val TIMEOUT_MILLIS = 8_000

        /** Large real domains for `tunnel_dns` (the same as Windows `ConnectionSession.DnsProbeDomains`). */
        val DNS_PROBE_DOMAINS = listOf("wikipedia.org", "github.com", "mozilla.org", "python.org", "debian.org", "kernel.org")

        /**
         * `tunnel_c` (reports v4): the other provider than the one picked for tunnel_a/b, so «the exit has no internet»
         * is told from «one site is blocked» (agreed with vpnbot 2026-12-03). Same as Windows `NoDataProbe.OtherProvider`.
         */
        fun otherProvider(picked: String): Pair<String, String> =
            if (picked.endsWith("cloudflare.com")) "www.gstatic.com" to "/generate_204" else "cp.cloudflare.com" to "/generate_204"

        /** A failed name lookup that took this long got no answer (Android reports a resolver timeout as EAI_NODATA too). */
        const val LOOKUP_SILENT_MILLIS = 5_000L

        /**
         * A failed name lookup: no answer in [LOOKUP_SILENT_MILLIS] is `timeout`, a quick failure proves nothing
         * (`unknown`). `null` when the probe got past the lookup (vpnbot 2026-11-19: tunnel_b «unknown» after 20.9 s).
         */
        internal fun lookupResult(stage: Stage, millis: Long): String? = when {
            stage != Stage.LOOKUP -> null
            millis >= LOOKUP_SILENT_MILLIS -> ReportChecks.TIMEOUT
            else -> ReportChecks.UNKNOWN
        }

        /**
         * Whether a RST or EOF came over an open connection (`reset`) rather than to the SYN (`refused`). Through the
         * tunnel the TUN served by sing-box completes the connect itself, before the core dials anything: a drop there
         * is the core's flow dropped, never a refusal (vpnbot 2026-11-19: tunnel_a «refused» after 2 s).
         */
        internal fun connectedFor(stage: Stage, tunnel: Boolean): Boolean = tunnel || stage == Stage.EXCHANGE

        /** Проверка связи, как у пробы сервера: узлы отвергают публичный DoH и сервисы «мой IP», эти — нет. */
        val ENDPOINTS = listOf(
            "www.google.com" to "/generate_204",
            "connectivitycheck.gstatic.com" to "/generate_204",
            "cp.cloudflare.com" to "/generate_204",
        )
    }
}
