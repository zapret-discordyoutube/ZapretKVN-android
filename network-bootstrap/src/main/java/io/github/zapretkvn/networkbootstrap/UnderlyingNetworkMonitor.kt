package io.github.zapretkvn.networkbootstrap

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

enum class PrivateDnsMode {
    Off,
    Automatic,
    Strict,
}

object PrivateDnsClassifier {
    fun classify(apiLevel: Int, active: Boolean, serverName: String?): PrivateDnsMode = when {
        apiLevel < Build.VERSION_CODES.P -> PrivateDnsMode.Off
        !serverName.isNullOrBlank() -> PrivateDnsMode.Strict
        active -> PrivateDnsMode.Automatic
        else -> PrivateDnsMode.Off
    }
}

data class UnderlyingNetworkState(
    val network: Network? = null,
    val transport: String = "other",
    val interfaceName: String? = null,
    val interfaceIndex: Int = -1,
    val metered: Boolean = false,
    val validated: Boolean = false,
    val captivePortal: Boolean = false,
    val privateDnsMode: PrivateDnsMode = PrivateDnsMode.Off,
    val privateDnsActive: Boolean = false,
    val privateDnsServerName: String? = null,
    val dnsServers: List<String> = emptyList(),
    val wifiSsid: String? = null,
    /** The IPv4 networks of the interface («192.168.1.0/24» form: address/prefix of each link address). A server with a private
     *  address (a computer of the home sharing its VPN) is reachable only when it lies inside one of them. */
    val ipv4Prefixes: List<String> = emptyList(),
) {
    val identity: String?
        get() = network?.let { "${it.networkHandle}:${interfaceName.orEmpty()}" }
}

data class StableNetworkResult<T>(
    val network: UnderlyingNetworkState,
    val value: T,
)

private data class BootstrapNetworkKey(
    val identity: String?,
    val validated: Boolean,
    val captivePortal: Boolean,
    val privateDnsMode: PrivateDnsMode,
    val privateDnsActive: Boolean,
    val privateDnsServerName: String?,
    val dnsServers: List<String>,
)

private fun UnderlyingNetworkState.bootstrapKey() = BootstrapNetworkKey(
    identity = identity,
    validated = validated,
    captivePortal = captivePortal,
    privateDnsMode = privateDnsMode,
    privateDnsActive = privateDnsActive,
    privateDnsServerName = privateDnsServerName,
    dnsServers = dnsServers,
)

/**
 * Tracks a non-VPN network from ordered callback payloads. A network is published only after
 * both capabilities and link properties have been delivered for it.
 */
class UnderlyingNetworkMonitor(context: Context) : AutoCloseable {
    private val connectivity = context.applicationContext
        .getSystemService(ConnectivityManager::class.java)
    private val wifiManager = context.applicationContext.getSystemService(WifiManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val observers = CopyOnWriteArraySet<(UnderlyingNetworkState) -> Unit>()
    private val candidates = ConcurrentHashMap<Network, CandidateParts>()
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    @Volatile
    var current: UnderlyingNetworkState = UnderlyingNetworkState()
        private set

    /** Since when the default network is this one (elapsedRealtime); 0 = not seen yet. A network that was there before the app is as old as the app's look at it. */
    @Volatile
    var identitySinceElapsedMillis = 0L
        private set

    /** Когда [current] менялся последний раз (elapsedRealtime); 0 — ещё ни разу. */
    @Volatile
    private var lastChangeElapsedMillis = 0L

    private inner class UnderlyingNetworkCallback : ConnectivityManager.NetworkCallback {
        constructor() : super()

        @TargetApi(Build.VERSION_CODES.S)
        constructor(flags: Int) : super(flags)

        override fun onAvailable(network: Network) {
            candidates.putIfAbsent(network, CandidateParts())
            seedNetwork(network)
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            candidates.compute(network) { _, previous ->
                CandidateParts(
                    capabilities = capabilities,
                    linkProperties = previous?.linkProperties
                        ?: connectivity.getLinkProperties(network),
                )
            }
            publishBestCandidate()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            candidates.compute(network) { _, previous ->
                CandidateParts(
                    capabilities = previous?.capabilities
                        ?: connectivity.getNetworkCapabilities(network),
                    linkProperties = linkProperties,
                )
            }
            publishBestCandidate()
        }

        override fun onLost(network: Network) {
            candidates.remove(network)
            publishBestCandidate()
        }
    }

    private val callback: ConnectivityManager.NetworkCallback =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            UnderlyingNetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO)
        } else {
            UnderlyingNetworkCallback()
        }

    fun start() {
        check(!closed.get()) { "Network monitor is already closed." }
        if (!started.compareAndSet(false, true)) return
        try {
            registerCallback()
            seedActiveNetwork()
        } catch (error: Throwable) {
            started.set(false)
            throw error
        }
    }

    /**
     * A callback registered while Android is switching transports is allowed to
     * arrive in pieces. Seed the already active physical network synchronously so
     * callers do not wait for a capabilities/link-properties event that may have
     * happened just before registration. Later callbacks remain authoritative.
     */
    private fun seedActiveNetwork() {
        val network = connectivity.activeNetwork ?: return
        seedNetwork(network)
    }

    private fun seedNetwork(network: Network) {
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return
        val linkProperties = connectivity.getLinkProperties(network) ?: return
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
        candidates.compute(network) { _, previous ->
            CandidateParts(
                capabilities = previous?.capabilities ?: capabilities,
                linkProperties = previous?.linkProperties ?: linkProperties,
            )
        }
        publishBestCandidate()
    }

    fun observe(observer: (UnderlyingNetworkState) -> Unit): AutoCloseable {
        check(!closed.get()) { "Network monitor is already closed." }
        observers += observer
        observer(current)
        return AutoCloseable { observers -= observer }
    }

    /**
     * Ждёт сеть, удовлетворяющую [accept]. Предикат позволяет вызывающему коду
     * требовать не просто наличие `Network`, а завершённую настройку линка:
     * во время Wi‑Fi ↔ cellular Android публикует кандидата раньше, чем тот
     * становится пригодным для bootstrap.
     */
    suspend fun awaitUnderlying(
        timeoutMillis: Long = DEFAULT_NETWORK_TIMEOUT_MILLIS,
        accept: (UnderlyingNetworkState) -> Boolean = ACCEPT_ANY,
    ): UnderlyingNetworkState {
        val result = try {
            withTimeoutOrNull(timeoutMillis) {
                current.takeIf { it.network != null && accept(it) }
                    ?: suspendCancellableCoroutine { continuation ->
                        val delivered = AtomicBoolean(false)
                        var registration: AutoCloseable? = null
                        registration = observe { state ->
                            if (
                                state.network != null &&
                                accept(state) &&
                                delivered.compareAndSet(false, true)
                            ) {
                                registration?.close()
                                continuation.resume(state)
                            }
                        }
                        if (delivered.get() || !continuation.isActive) registration.close()
                        continuation.invokeOnCancellation {
                            delivered.set(true)
                            registration.close()
                        }
                    }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        }
        return result ?: throw BootstrapFailureException(
            BootstrapFailureCode.NetworkUnavailable,
            technicalDetail = "timeout_ms=$timeoutMillis",
        )
    }

    suspend fun awaitStableUnderlying(
        timeoutMillis: Long = DEFAULT_NETWORK_TIMEOUT_MILLIS,
        settleMillis: Long = DEFAULT_SETTLE_MILLIS,
        settleAttempts: Int = DEFAULT_SETTLE_ATTEMPTS,
        accept: (UnderlyingNetworkState) -> Boolean = ACCEPT_ANY,
    ): UnderlyingNetworkState {
        require(settleAttempts > 0)
        var candidate = awaitUnderlying(timeoutMillis, accept)
        // Окно устоя защищает от только что появившейся, мигающей сети. Его не ждём,
        // если сеть уже простояла без изменений дольше окна или Android её уже
        // подтвердил (VALIDATED: системная проверка интернета прошла, сеть не «только
        // что мигнула»). Монитор создаётся вместе со службой, поэтому на холодном
        // подключении его собственный возраст меньше окна — без признака VALIDATED
        // каждое подключение платило бы лишние settleMillis (250 мс). Смену сети во
        // время операции по-прежнему ловит runOnStableNetwork.
        val changedAt = lastChangeElapsedMillis
        val settledByAge = changedAt > 0 && SystemClock.elapsedRealtime() - changedAt >= settleMillis
        if (candidate == current && !candidate.captivePortal && (candidate.validated || settledByAge)) {
            return candidate
        }
        repeat(settleAttempts) {
            delay(settleMillis)
            val latest = current
            if (latest.network == null || !accept(latest)) return@repeat
            if (latest == candidate) return latest
            candidate = latest
        }
        throw BootstrapFailureException(
            BootstrapFailureCode.NetworkChanged,
            technicalDetail = "settle_ms=$settleMillis,attempts=$settleAttempts," +
                "identity=${candidate.identity.orEmpty()}",
        )
    }

    suspend fun <T> runOnStableNetwork(
        maxNetworkChanges: Int = DEFAULT_MAX_NETWORK_CHANGES,
        timeoutMillis: Long = DEFAULT_NETWORK_TIMEOUT_MILLIS,
        settleMillis: Long = DEFAULT_SETTLE_MILLIS,
        settleAttempts: Int = DEFAULT_SETTLE_ATTEMPTS,
        accept: (UnderlyingNetworkState) -> Boolean = ACCEPT_ANY,
        operation: suspend (UnderlyingNetworkState) -> T,
    ): StableNetworkResult<T> {
        require(maxNetworkChanges >= 0)
        var state = awaitStableUnderlying(timeoutMillis, settleMillis, settleAttempts, accept)
        repeat(maxNetworkChanges + 1) { attempt ->
            val outcome = try {
                Result.success(operation(state))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Result.failure(error)
            }
            val latest = current
            when (
                NetworkTransitionPolicy.decide(
                    startedKey = state.bootstrapKey(),
                    currentKey = latest.bootstrapKey(),
                    attempt = attempt,
                    maxNetworkChanges = maxNetworkChanges,
                )
            ) {
                NetworkTransitionDecision.Accept ->
                    return StableNetworkResult(state, outcome.getOrThrow())
                NetworkTransitionDecision.Retry -> {
                    state = awaitStableUnderlying(timeoutMillis, settleMillis, settleAttempts, accept)
                    return@repeat
                }
                NetworkTransitionDecision.Fail -> throw BootstrapFailureException(
                    BootstrapFailureCode.NetworkChanged,
                    technicalDetail = "network_or_dns_policy_changed",
                    cause = outcome.exceptionOrNull(),
                )
            }
        }
        throw BootstrapFailureException(
            BootstrapFailureCode.NetworkChanged,
            technicalDetail = "identity=${state.identity.orEmpty()}",
        )
    }

    @SuppressLint("MissingPermission")
    private fun registerCallback() {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            connectivity.registerBestMatchingNetworkCallback(request, callback, handler)
        } else {
            connectivity.registerNetworkCallback(request, callback, handler)
        }
    }

    private fun publishBestCandidate() {
        if (closed.get()) return
        val ready = candidates.mapNotNull { (network, parts) -> parts.toCandidate(network) }
        val active = connectivity.activeNetwork
        val selected = ready.firstOrNull { it.state.network == active }
            ?: ready.maxWithOrNull(
                compareBy<Candidate> { it.score }
                    .thenBy { it.state.network?.networkHandle ?: Long.MIN_VALUE },
            )
        publish(selected?.state ?: UnderlyingNetworkState())
    }

    private fun CandidateParts.toCandidate(network: Network): Candidate? {
        val capabilities = capabilities ?: return null
        val linkProperties = linkProperties ?: return null
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return null
        val interfaceName = linkProperties.interfaceName ?: return null
        val interfaceIndex = runCatching {
            NetworkInterface.getByName(interfaceName)?.index ?: -1
        }.getOrDefault(-1)
        if (interfaceIndex < 0) return null
        val privateDnsName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            linkProperties.privateDnsServerName?.trim()?.takeIf(String::isNotEmpty)
        } else {
            null
        }
        val privateDnsActive =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && linkProperties.isPrivateDnsActive
        return Candidate(
            state = UnderlyingNetworkState(
                network = network,
                transport = transportName(capabilities),
                interfaceName = interfaceName,
                interfaceIndex = interfaceIndex,
                metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                captivePortal = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
                privateDnsMode = PrivateDnsClassifier.classify(
                    apiLevel = Build.VERSION.SDK_INT,
                    active = privateDnsActive,
                    serverName = privateDnsName,
                ),
                privateDnsActive = privateDnsActive,
                privateDnsServerName = privateDnsName,
                dnsServers = linkProperties.dnsServers
                    .mapNotNull { it.hostAddress }
                    .distinct()
                    .sorted(),
                wifiSsid = wifiSsid(capabilities)
                    ?.let(::normalizeWifiSsid),
                ipv4Prefixes = linkProperties.linkAddresses
                    .filter { it.address is java.net.Inet4Address }
                    .mapNotNull { link -> link.address.hostAddress?.let { "$it/${link.prefixLength}" } }
                    .distinct()
                    .sorted(),
            ),
            score = candidateScore(capabilities),
        )
    }

    private fun candidateScore(capabilities: NetworkCapabilities): Int {
        var score = 0
        if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 1_000
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) score += 100
        score += when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 40
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 30
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 20
            else -> 10
        }
        if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) score += 1
        return score
    }

    private fun transportName(capabilities: NetworkCapabilities): String = when {
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
        else -> "other"
    }

    private fun normalizeWifiSsid(value: String): String? {
        if (value == WifiManager.UNKNOWN_SSID) return null
        return value
            .removeSurrounding("\"")
            .takeIf(String::isNotBlank)
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun wifiSsid(capabilities: NetworkCapabilities): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            (capabilities.transportInfo as? WifiInfo)?.ssid
        } else {
            wifiManager.connectionInfo?.ssid
        }

    private fun publish(next: UnderlyingNetworkState) {
        if (next == current) return
        if (next.identity != current.identity) identitySinceElapsedMillis = SystemClock.elapsedRealtime()
        current = next
        lastChangeElapsedMillis = SystemClock.elapsedRealtime()
        observers.forEach { observer -> observer(next) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        observers.clear()
        candidates.clear()
        if (started.compareAndSet(true, false)) {
            runCatching { connectivity.unregisterNetworkCallback(callback) }
        }
        current = UnderlyingNetworkState()
    }

    private data class CandidateParts(
        val capabilities: NetworkCapabilities? = null,
        val linkProperties: LinkProperties? = null,
    )

    private data class Candidate(
        val state: UnderlyingNetworkState,
        val score: Int,
    )

    companion object {
        const val DEFAULT_NETWORK_TIMEOUT_MILLIS = 8_000L
        const val DEFAULT_SETTLE_MILLIS = 250L
        const val DEFAULT_SETTLE_ATTEMPTS = 8
        const val DEFAULT_MAX_NETWORK_CHANGES = 1
        private val ACCEPT_ANY: (UnderlyingNetworkState) -> Boolean = { true }
    }
}
