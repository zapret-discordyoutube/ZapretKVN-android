package io.github.zapretkvn.android.link

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.core.content.ContextCompat
import io.github.zapretkvn.android.config.ConfigAnalyzer
import io.github.zapretkvn.android.diagnostics.RuntimeLog
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.network.BrowserTransport
import io.github.zapretkvn.android.network.geo.ServerCountryStore
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileServerCatalog
import io.github.zapretkvn.android.profiles.ProfileServerSummary
import io.github.zapretkvn.android.profiles.ProfileSource
import io.github.zapretkvn.android.profiles.ProfileStore
import io.github.zapretkvn.android.ui.UiSettings
import io.github.zapretkvn.android.ui.UiSettingsStore
import io.github.zapretkvn.android.vpn.LatencyProbeState
import io.github.zapretkvn.android.vpn.VpnConnectionState
import io.github.zapretkvn.android.vpn.VpnController
import io.github.zapretkvn.core.uimodel.endpointHostKey
import io.github.zapretkvn.devicelink.LinkFound
import io.github.zapretkvn.devicelink.LinkInvite
import io.github.zapretkvn.devicelink.LinkPairingSession
import io.github.zapretkvn.devicelink.LinkPeer
import io.github.zapretkvn.devicelink.LinkPhone
import io.github.zapretkvn.devicelink.LinkPhoneHost
import io.github.zapretkvn.devicelink.LinkRefusedException
import io.github.zapretkvn.devicelink.PairingStatus
import io.github.zapretkvn.devicelink.WifiCode
import io.github.zapretkvn.devicelink.flag
import io.github.zapretkvn.devicelink.text
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** What the screen «Устройства» shows. [remote]: the state of the picked PC in its own words (docs/DEVICE_LINK.md, «Commands»). */
data class DeviceLinkState(
    val peers: List<LinkPeer> = emptyList(),
    val online: Set<String> = emptySet(),
    val picked: String? = null,
    val remote: JsonObject? = null,
    val servers: JsonObject? = null,
    val downMbps: Double = 0.0,
    val upMbps: Double = 0.0,
    val hotspot: JsonObject? = null,
    val searching: Boolean = false,
    val found: List<LinkFound>? = null,
    val pairing: LinkPairingSession? = null,
    /** Changes with every step of [pairing]: the session itself is the same object. */
    val pairingStep: Int = 0,
    /** The PC added a moment ago: the page offers to go to the internet through it. */
    val offer: LinkPeer? = null,
    /** The Wi-Fi code read by the scanner of the app. */
    val wifi: WifiCode? = null,
    /** A code of this page was read somewhere else in the app: open the page. */
    val openPage: Boolean = false,
    val busy: Boolean = false,
    /** The PC gives this phone a login of its VPN share: the switch waits for it. */
    val joining: Boolean = false,
    /** The id of the PC the running VPN of this phone goes through; null: through none. */
    val through: String? = null,
    /** The PC is turning its hotspot on or off: Windows needs up to 20 s for it. */
    val hotspotBusy: Boolean = false,
    val message: String? = null,
)

/**
 * The phone in the device link (owner 2026-12-22): the paired PC sees and commands this phone and the other way round. Reachable while the VPN
 * is on, the app is on the screen, or «Всегда доступен» is on; otherwise nothing is open. The channel is [LinkPhone], here are the commands and the state.
 */
class DeviceLinkController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val vpn: VpnController,
    private val profiles: ProfileStore,
    private val settings: UiSettingsStore,
    private val countries: ServerCountryStore,
    private val foreground: StateFlow<Boolean>,
    private val appVersion: String,
) {
    private val file = File(context.noBackupFilesDir, "paired-devices.json")
    private val threads = Executors.newCachedThreadPool { Thread(it, "device-link").apply { isDaemon = true } }
    private val mutableState = MutableStateFlow(DeviceLinkState(peers = load()))
    val state: StateFlow<DeviceLinkState> = mutableState
    private val pageOpen = MutableStateFlow(false)
    @Volatile private var allowControl = true

    /** The profile that was chosen before this phone went to a PC; lives as long as the process. */
    @Volatile private var beforePc: BeforePc? = null

    /**
     * The profile that runs, or whose start has just failed, and the PC it goes through. The profile is kept without a PC too: a phone that was
     * forgotten there fails first and is added again after that, and only then the login can be renewed.
     */
    private class PcWay(val peer: String?, val profile: String, val start: Int, val starting: Boolean, val failedAt: Long?)
    @Volatile private var pcWay: PcWay? = null
    private val pcStarts = MutableStateFlow<Triple<String, String, Int>?>(null)
    @Volatile private var told: JsonObject? = null
    private val summaries = HashMap<String, Pair<Long, ProfileServerSummary>>()

    private val phone by lazy {
        LinkPhone(
            LinkPhoneHost(
                key = DeviceLinkKey.loadOrCreate(),
                name = ::deviceName,
                app = "android $appVersion",
                peers = { mutableState.value.peers },
                savePeers = ::save,
                allowControl = { allowControl },
                handle = { _, method, args -> runBlocking { handle(method, args) } },
                socket = ::outsideSocket,
                datagram = ::outsideDatagram,
                broadcasts = ::broadcasts,
                log = { RuntimeLog.app(4, "устройства: $it") },
            ),
            threads,
        ).also { link ->
            link.onChanged = ::peersChanged
            link.onPairing = ::pairingMoved
            link.onNews = ::news
            link.onWatched = { vpn.setLinkWatched(link.watched) }
        }
    }

    /** Called once when the process starts. Costs nothing until a device is paired or the page is opened. */
    fun start() {
        scope.launch { settings.settings.map { it.allowDeviceControl }.distinctUntilChanged().collect { allowControl = it } }
        scope.launch {
            val reachable = combine(vpn.state, foreground, settings.settings) { state, open, ui -> state.running || open || ui.deviceLinkAlways }
            combine(reachable, pageOpen, mutableState.map { it.peers.isNotEmpty() }) { can, page, paired -> page || (can && paired) }
                .distinctUntilChanged().collect { on -> background { if (on) phone.start() else phone.stop() } }
        }
        scope.launch {
            combine(settings.settings.map { it.deviceLinkAlways }, mutableState.map { it.peers.isNotEmpty() }, foreground) { always, paired, open -> (always && paired) to open }
                .distinctUntilChanged().collect { (wanted, open) ->
                    // Android lets an app start such a service only while it is on the screen
                    if (!wanted) DeviceLinkService.stop(context) else if (open) DeviceLinkService.start(context)
                }
        }
        BrowserTransport.SocketGuard.onAttach = { sockets.filterNot(::outside).forEach { runCatching { it.close() } } }
        // whoever is not on line may be reached now
        scope.launch { vpn.state.map { it is VpnConnectionState.Connected }.distinctUntilChanged().collect { background { if (paired()) phone.callAll() } } }
        scope.launch {
            combine(vpn.state, vpn.selectorGroups, settings.settings, profiles.profiles) { _, _, _, _ -> }.collect { if (paired()) tellState() }
        }
        scope.launch {
            combine(vpn.state, profiles.profiles, mutableState.map { it.peers }.distinctUntilChanged()) { now, known, peers ->
                val kept = pcWay
                val failed = now is VpnConnectionState.Error
                val used = if (failed) kept?.profile else now.profile
                val name = known.firstOrNull { it.id == used && it.source in PC_SOURCES }?.name
                val peer = peers.firstOrNull { name == pcProfileName(it.name) }?.id
                if (used == null) null else PcWay(
                    peer, used,
                    start = if (now is VpnConnectionState.Starting && kept?.starting != true) (kept?.start ?: 0) + 1 else kept?.start ?: 0,
                    starting = now is VpnConnectionState.Starting,
                    failedAt = if (failed) kept?.failedAt ?: System.nanoTime() else null,
                )
            }.collect { way ->
                pcWay = way
                mutableState.update { it.copy(through = way?.takeIf { w -> w.failedAt == null }?.peer) }
                pcStarts.value = way?.peer?.let { Triple(it, way.profile, way.start) }
            }
        }
        scope.launch {
            // on every return of a PC and on every start through it; not while the switch takes a login itself
            combine(pcStarts, mutableState.map { it.online to it.joining }.distinctUntilChanged()) { way, (online, joining) -> if (joining) null else online to way?.takeIf { it.first in online } }
                .distinctUntilChanged().collect { now -> now?.first?.forEach { id -> background { renewLogin(id) } } }
        }
        scope.launch {
            vpn.sessionStats.collect { stats ->
                val sample = stats.samples.lastOrNull()
                if (paired() && sample != null && phone.watched) phone.tell("live", buildJsonObject {
                    put("down", sample.downloadBytesPerSecond * 8 / 1e6)
                    put("up", sample.uploadBytesPerSecond * 8 / 1e6)
                }, live = true)
            }
        }
        context.getSystemService(ConnectivityManager::class.java)?.registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (paired()) background { phone.renew() }
                }
            },
        )
    }

    private fun paired() = mutableState.value.peers.isNotEmpty()
    private fun background(work: () -> Unit) = threads.execute { runCatching(work).onFailure { RuntimeLog.app(5, "устройства: ${it.javaClass.simpleName} ${it.message.orEmpty()}") } }

    // ---- sockets: the home network is outside our own VPN ----

    /**
     * The sockets of the link that are open. Android sends a socket made before the VPN into the tunnel as soon as the tunnel is up, and the
     * core resets it (measured 2026-12-22): the open ones are taken out of the VPN when its service comes, before the tunnel.
     */
    private val sockets: MutableSet<Closeable> = ConcurrentHashMap.newKeySet()

    private fun outside(socket: Closeable): Boolean = when (socket) {
        is Socket -> socket.isClosed || BrowserTransport.SocketGuard.protect(socket)
        is DatagramSocket -> socket.isClosed || BrowserTransport.SocketGuard.protect(socket)
        else -> true
    }

    private fun <T : Closeable> takeOutside(socket: T): T {
        sockets.removeAll { (it as? Socket)?.isClosed ?: (it as? DatagramSocket)?.isClosed ?: true }
        sockets += socket // before the call below: a VPN that comes in between finds it here
        if (!outside(socket)) { socket.close(); throw IOException("VpnService.protect refused") }
        return socket
    }

    private fun outsideSocket(): Socket = takeOutside(Socket().apply { bind(null) })

    private fun outsideDatagram(port: Int): DatagramSocket = takeOutside(DatagramSocket(null).apply {
        reuseAddress = true
        bind(InetSocketAddress(port))
    })

    private fun broadcasts(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
            .flatMap { it.interfaceAddresses }.filter { it.address.isSiteLocalAddress }.mapNotNull { it.broadcast?.hostAddress }
    }.getOrDefault(emptyList())

    // ---- what is kept ----

    private fun load(): List<LinkPeer> = runCatching {
        Json.parseToJsonElement(file.readText()).jsonArray.map { it.jsonObject }.map { o ->
            fun field(key: String) = o[key]?.jsonPrimitive?.contentOrNull.orEmpty()
            LinkPeer(field("id"), field("name"), field("kind"), o["at"]?.jsonPrimitive?.longOrNull ?: 0, field("address"), o["port"]?.jsonPrimitive?.longOrNull?.toInt() ?: 0)
        }
    }.getOrDefault(emptyList())

    private fun save(peers: List<LinkPeer>) {
        val text = buildJsonArray {
            peers.forEach { p -> add(buildJsonObject { put("id", p.id); put("name", p.name); put("kind", p.kind); put("at", p.pairedAt); put("address", p.address); put("port", p.port) }) }
        }.toString()
        val part = File(file.path + ".part")
        part.writeText(text)
        part.renameTo(file)
        mutableState.update { it.copy(peers = peers) }
    }

    private fun deviceName(): String =
        android.provider.Settings.Global.getString(context.contentResolver, android.provider.Settings.Global.DEVICE_NAME)?.takeIf(String::isNotBlank)
            ?: listOf(Build.MANUFACTURER, Build.MODEL).joinToString(" ").trim()

    // ---- commands of the PC ----

    private suspend fun handle(method: String, args: JsonObject): JsonElement = when (method) {
        "state.get", "state.watch" -> stateJson()
        "servers.list" -> serversJson()
        "vpn.on" -> { args.text("server", 600)?.let { select(it) }; turnOn(); stateJson() }
        "vpn.off" -> { if (vpn.state.value.running) vpn.stop(); stateJson() }
        "server.select" -> { select(args.text("server", 600) ?: throw LinkRefusedException("no-server")); stateJson() }
        "ping.start" -> {
            val group = vpn.selectorGroups.value.firstOrNull { it.primary }?.takeIf { vpn.state.value is VpnConnectionState.Connected } ?: throw LinkRefusedException("vpn-off")
            vpn.measureGroup(group.tag)
            buildJsonObject { put("count", group.items.size) }
        }
        else -> throw LinkRefusedException("unknown")
    }.also { if (method !in READING) RuntimeLog.app(4, "устройства: команда $method") }

    private suspend fun turnOn() {
        when (vpn.state.value) {
            is VpnConnectionState.Paused -> vpn.resumePaused()
            is VpnConnectionState.Stopped, is VpnConnectionState.Error -> {
                val active = settings.settings.first().activeProfileId?.takeIf { id -> profiles.initialize().any { it.id == id } } ?: throw LinkRefusedException("no-server")
                val noNotifications = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                // the system asks for the consent only from a window
                if (noNotifications || vpn.permissionIntent() != null) throw LinkRefusedException("consent")
                vpn.start(active)
            }
            else -> Unit
        }
    }

    /** [ref] is «profile|tag», the form the slots keep their servers in. While the VPN is off a choice only chooses, as in the app. */
    private suspend fun select(ref: String) {
        val profileId = ref.substringBefore('|')
        val tag = ref.substringAfter('|', "")
        val group = summary(profileId)?.primaryGroup?.takeIf { g -> g.options.any { it.tag == tag } } ?: throw LinkRefusedException("no-server")
        val running = vpn.state.value
        if ((running as? VpnConnectionState.Connected)?.profileId == profileId) {
            vpn.selectOutbound(profileId, group.tag, tag)
            return
        }
        val stored = profiles.read(profileId)
        profiles.update(profileId, withContext(Dispatchers.Default) { ConfigAnalyzer.selectServer(stored.json, group.tag, tag) })
        settings.setActiveProfile(profileId)
        if (running.running) vpn.start(profileId)
    }

    private suspend fun summary(profileId: String): ProfileServerSummary? {
        val meta = profiles.initialize().firstOrNull { it.id == profileId } ?: return null
        synchronized(summaries) { summaries[profileId] }?.takeIf { it.first == meta.updatedAtEpochMillis }?.let { return it.second }
        val made = runCatching { val json = profiles.read(profileId).json; withContext(Dispatchers.Default) { ProfileServerCatalog.summarize(json) } }.getOrNull() ?: return null
        synchronized(summaries) { summaries[profileId] = meta.updatedAtEpochMillis to made }
        return made
    }

    private fun countryOf(endpoint: String?): String = endpointHostKey(endpoint)?.let { countries.countries.value[it] }.orEmpty().lowercase(java.util.Locale.ROOT)

    /** The server whose start failed, «profile|tag»: another one chosen after it has not failed. */
    @Volatile private var failedServer: String? = null

    private suspend fun stateJson(): JsonObject {
        val ui: UiSettings = settings.settings.first()
        val now = vpn.state.value
        val profileId = now.profile ?: ui.activeProfileId
        val summary = profileId?.let { summary(it) }
        val live = vpn.selectorGroups.value.firstOrNull { it.primary }?.takeIf { now is VpnConnectionState.Connected }
        val tag = live?.selected?.takeIf(String::isNotBlank) ?: summary?.selectedLabel
        val option = summary?.groups?.firstNotNullOfOrNull { g -> g.options.firstOrNull { it.tag == tag } }
        val chosen = if (profileId != null && tag != null) "$profileId|$tag" else null
        failedServer = if (now is VpnConnectionState.Error) failedServer ?: chosen else null
        return buildJsonObject {
            put("vpn", when (now) {
                is VpnConnectionState.Connected -> "on"
                is VpnConnectionState.Starting, is VpnConnectionState.Reconnecting -> "connecting"
                is VpnConnectionState.Stopping -> "stopping"
                else -> "off"
            })
            // without it the PC could only say «VPN выключен» (the owner's phone, 2026-12-25)
            if (now is VpnConnectionState.Error && chosen != null && failedServer == chosen) put("failed", true)
            put("control", ui.allowDeviceControl)
            put("share", ui.lanShare)
            put("servers", summary?.groups?.sumOf { it.options.size } ?: 0)
            if (now is VpnConnectionState.Connected) put("since", now.connectedAtEpochMillis / 1000)
            if (chosen != null && tag != null) put("server", buildJsonObject {
                put("id", chosen); put("name", tag); put("country", countryOf(option?.endpoint)); put("proto", option?.kindWords().orEmpty())
            })
        }
    }

    private fun io.github.zapretkvn.android.profiles.ProfileServerOption.kindWords() = kind.ifEmpty { io.github.zapretkvn.core.uimodel.protocolLabel(type) }

    private suspend fun serversJson(): JsonObject {
        val all = profiles.initialize()
        val pings = vpn.selectorGroups.value.firstOrNull { it.primary }?.items.orEmpty()
            .mapNotNull { item -> (item.relay as? LatencyProbeState.Success)?.let { item.tag to it.sample.millis } }.toMap()
        val connected = vpn.state.value.profile
        var left = MAX_SERVERS
        return buildJsonObject {
            put("subs", buildJsonArray { all.forEach { p -> add(buildJsonObject { put("id", p.id); put("name", p.name) }) } })
            put("servers", buildJsonArray {
                for (profile in all) for (option in summary(profile.id)?.primaryGroup?.options.orEmpty()) {
                    if (left-- <= 0) break
                    add(buildJsonObject {
                        put("id", "${profile.id}|${option.tag}"); put("name", option.tag); put("country", countryOf(option.endpoint)); put("proto", option.kindWords()); put("sub", profile.id)
                        put("ping", if (profile.id == connected) pings[option.tag] ?: 0 else 0)
                    })
                }
            })
        }
    }

    private suspend fun tellState() {
        val state = runCatching { stateJson() }.getOrNull() ?: return
        if (state == told) return
        told = state
        if (phone.running) phone.tell("state", state)
    }

    // ---- the screen ----

    fun setPageOpen(open: Boolean) {
        pageOpen.value = open
        background {
            phone.visible = open
            if (open) { phone.callAll(); watch(mutableState.value.picked, true) } else watch(mutableState.value.picked, false)
        }
        if (!open) mutableState.update { it.copy(found = null) }
    }

    fun pick(id: String) {
        val old = mutableState.value.picked
        if (old == id) return
        mutableState.update { it.copy(picked = id, remote = null, servers = null, hotspot = null, downMbps = 0.0, upMbps = 0.0) }
        background { watch(old, false); watch(id, true) }
    }

    private fun watch(id: String?, on: Boolean) {
        if (id == null || !phone.isOnline(id)) return
        runCatching {
            val state = phone.ask(id, "state.watch", LinkPhone.watch(on)) as? JsonObject
            if (!on) return
            val servers = phone.ask(id, "servers.list") as? JsonObject
            mutableState.update { if (it.picked == id) it.copy(remote = state, servers = servers) else it }
            readHotspot(id)
        }
    }

    /** The state says only that the hotspot is on; its name and password, which the phone joins it by, are asked for apart. */
    private fun readHotspot(id: String) {
        val now = mutableState.value
        if (!hotspotOn(now.remote) || now.hotspot != null || now.picked != id) return
        val hotspot = phone.ask(id, "hotspot.get") as? JsonObject
        mutableState.update { if (it.picked == id && hotspotOn(it.remote)) it.copy(hotspot = hotspot) else it }
    }

    private fun hotspotOn(state: JsonObject?) = (state?.get("hotspot") as? JsonObject)?.get("on") == JsonPrimitive(true)

    private fun peersChanged() {
        val online = mutableState.value.peers.map { it.id }.filterTo(HashSet(), phone::isOnline)
        val before = mutableState.value
        val picked = before.picked?.takeIf { id -> before.peers.any { it.id == id } } ?: before.peers.firstOrNull { it.id in online }?.id ?: before.peers.firstOrNull()?.id
        val gone = picked !in online
        mutableState.update { it.copy(online = online, picked = picked, remote = it.remote.takeUnless { gone }, servers = it.servers.takeUnless { gone }, hotspot = it.hotspot.takeUnless { gone }) }
        if (pageOpen.value && picked != null && picked in online && (picked !in before.online || before.picked != picked)) background { watch(picked, true) }
    }

    private fun news(id: String, what: String, body: JsonObject) {
        if (id != mutableState.value.picked) return
        when (what) {
            "state" -> {
                mutableState.update { it.copy(remote = body, hotspot = it.hotspot.takeIf { hotspotOn(body) }) }
                if (pageOpen.value && hotspotOn(body)) background { readHotspot(id) }
            }
            "live" -> mutableState.update { it.copy(downMbps = body.real("down"), upMbps = body.real("up")) }
            "servers" -> if (pageOpen.value) background {
                val servers = phone.ask(id, "servers.list") as? JsonObject
                mutableState.update { if (it.picked == id) it.copy(servers = servers) else it }
            }
        }
    }

    /** A command to the picked PC. */
    fun command(method: String, args: JsonObject = JsonObject(emptyMap())) {
        val id = mutableState.value.picked ?: return
        if (mutableState.value.busy) return
        mutableState.update { it.copy(busy = true, hotspotBusy = method == "hotspot.set") }
        background {
            try {
                val answer = phone.ask(id, method, args) as? JsonObject
                mutableState.update { s ->
                    when {
                        s.picked != id || answer == null -> s
                        method.startsWith("hotspot.") -> s.copy(hotspot = answer)
                        "vpn" in answer && method != "ping.start" -> s.copy(remote = answer)
                        method == "ping.start" -> s.copy(message = if (answer["count"] == JsonPrimitive(0)) "Проверять сейчас нечего: пинги свежие" else "Компьютер проверяет пинг серверов")
                        else -> s
                    }
                }
            } catch (error: IOException) {
                // the phone on the hotspot of the PC has just switched it off: the network went before the answer, and that is what was asked for
                val leaving = method == "hotspot.set" && !args.flag("on") && error !is LinkRefusedException
                if (!leaving) mutableState.update { it.copy(message = words(error)) }
            } finally {
                mutableState.update { it.copy(busy = false, hotspotBusy = false) }
            }
        }
    }

    /**
     * «Выходить в интернет через этот компьютер»: the PC gives this phone a login of its VPN share (as its QR code does), it is kept as an ordinary
     * server «Компьютер …» and connected. Works over the PC's hotspot too, also when the PC is in the proxy mode. [start] runs on the main thread.
     * The PC may restart its VPN to let the phone in: an answer that does not come is asked for again until the time is over.
     */
    fun usePc(start: (profileId: String) -> Unit) {
        val id = mutableState.value.picked ?: return
        if (mutableState.value.busy) return
        mutableState.update { it.copy(busy = true, joining = true) }
        background {
            try {
                if ((phone.ask(id, "state.get") as? JsonObject)?.get("vpn") == JsonPrimitive("off")) {
                    mutableState.update { it.copy(message = "VPN на компьютере выключен. Подключите его кнопкой «Подключить VPN» и повторите") }
                    return@background
                }
                val profile = readyLogin(id)?.let { answer -> runBlocking { keepPc(answer, addressOf(id)) } }
                if (profile == null) mutableState.update { it.copy(message = "Компьютер ещё не раздаёт VPN. Проверьте, что VPN на нём подключён, и повторите") }
                else scope.launch(Dispatchers.Main) { start(profile) }
            } catch (error: IOException) {
                mutableState.update { it.copy(message = words(error)) }
            } finally {
                mutableState.update { it.copy(busy = false, joining = false) }
            }
        }
    }

    /** The switch goes back, and everything is as it was: the profile chosen before the PC is chosen again, and its VPN runs if it ran then. */
    fun leavePc(start: (profileId: String) -> Unit) {
        val before = beforePc
        beforePc = null
        if (before?.ran != true && vpn.state.value.running) vpn.stop()
        if (before == null) return
        scope.launch {
            if (profiles.initialize().any { it.id == before.profile }) {
                settings.setActiveProfile(before.profile)
                if (before.ran) launch(Dispatchers.Main) { start(before.profile) }
            } else if (before.ran) {
                vpn.stop()
            }
        }
    }

    private fun addressOf(id: String) = mutableState.value.peers.first { it.id == id }.address

    /** A share that has just been switched on needs a few seconds before it takes the phone; null: it did not. */
    private fun readyLogin(id: String): JsonObject? {
        val until = System.nanoTime() + SHARE_READY_NANOS
        var login = askLogin(id, until)
        while (login?.flag("ready") != true && System.nanoTime() < until) {
            Thread.sleep(1_000)
            login = askLogin(id, until)
        }
        return login?.takeIf { it.flag("ready") }
    }

    /**
     * The server «Компьютер …» of this phone may hold a login or an address that is out of date: the phone was forgotten on the PC and added again,
     * the port or the address has changed. The core of the PC then refuses every connection, the phone advised a new subscription or went to the
     * ordinary one and knocked with the dead login once a minute (a real phone, 2026-12-25). The link does not go through that VPN, so the phone
     * asks for the login of today and puts it in place, whether that server runs now or not. A share the person has switched off on the PC stays
     * off: asking for a login would switch it on.
     */
    private fun renewLogin(id: String) {
        val name = mutableState.value.peers.firstOrNull { it.id == id }?.let { pcProfileName(it.name) } ?: return
        val mine = runBlocking { pcProfiles(name) }
        if (mine.isEmpty() || (phone.ask(id, "state.get") as? JsonObject)?.flag("share") != true) return
        val fresh = pcProfile(readyLogin(id) ?: return, addressOf(id))
        val login = PcLogin.of(fresh.json)
        val renewed = mine.filterValues { it != login }.keys
        if (renewed.isEmpty()) return
        runBlocking { renewed.forEach { profiles.update(it, fresh.json) } }
        RuntimeLog.app(4, "устройства: вход через компьютер устарел и обновлён")
        scope.launch(Dispatchers.Main) {
            // the start that failed because of the old login is repeated; an old failure is not: nobody waits for a VPN that comes on by itself
            val way = pcWay?.takeIf { it.profile in renewed } ?: return@launch
            if (way.failedAt == null || System.nanoTime() - way.failedAt < START_AGAIN_NANOS) vpn.start(way.profile)
        }
    }

    /** The servers of this name whose login a PC gave to this phone, by id. */
    private suspend fun pcProfiles(name: String): Map<String, PcLogin> = profiles.initialize().filter { it.name == name && it.source in PC_SOURCES }
        .mapNotNull { known -> PcLogin.of(profiles.read(known.id).json)?.takeIf { it.ofPc }?.let { known.id to it } }.toMap()

    /** Null: the PC is busy restarting its VPN. A refusal, or silence at the end of the time, goes to the person. */
    private fun askLogin(id: String, until: Long): JsonObject? = try {
        phone.ask(id, "share.login") as? JsonObject
    } catch (error: IOException) {
        if (error is LinkRefusedException || System.nanoTime() >= until) throw error
        null
    }

    /** One profile per PC: a new address (its Wi-Fi hotspot) or a new login replaces the old one. */
    private suspend fun keepPc(login: JsonObject, address: String): String {
        val fresh = pcProfile(login, address)
        val now = vpn.state.value.profile ?: settings.settings.first().activeProfileId
        // the QR code of the older versions left a server of the same name: its login is dead as soon as the phone is added anew
        val same = pcProfiles(fresh.name).keys
        val profile = (same.firstOrNull { it == now } ?: same.firstOrNull())?.also { profiles.update(it, fresh.json) } ?: profiles.create(fresh.name, fresh.json, ProfileSource.Link).id
        (same - profile).forEach { profiles.delete(it) }
        settings.settings.first().activeProfileId?.takeIf { it != profile }?.let { beforePc = BeforePc(it, vpn.state.value.running) }
        settings.setActiveProfile(profile)
        RuntimeLog.app(4, "устройства: компьютер выбран сервером")
        return profile
    }

    /** One question to the picked PC, answered to the caller: for the test on a device. */
    internal fun askForTest(method: String, args: JsonObject = JsonObject(emptyMap())): JsonElement =
        phone.ask(mutableState.value.picked ?: throw IOException("нет компьютера"), method, args)

    fun search() {
        if (mutableState.value.searching) return
        mutableState.update { it.copy(searching = true, found = null) }
        background {
            val found = phone.find(LinkPhone.SEARCH_MILLIS).filter { f -> f.kind == "windows" && mutableState.value.peers.none { it.id == f.id } }
            mutableState.update { it.copy(searching = false, found = found) }
        }
    }

    fun pair(device: LinkFound) = pairing { phone.pair(device) }

    /** False: the text is not an invitation of a PC. */
    fun pairByCode(text: String): Boolean {
        val invite = LinkInvite.parse(text) ?: return false
        pairing { phone.pair(invite) }
        return true
    }

    /** Any scanner of the app may read a code of this page. False: the text is neither an invitation of a PC nor a Wi-Fi code. */
    fun takeCode(text: String): Boolean {
        val code = text.trim()
        if (!pairByCode(code)) {
            val wifi = WifiCode.parse(code) ?: return false
            mutableState.update { it.copy(wifi = wifi) }
        }
        mutableState.update { it.copy(openPage = true) }
        return true
    }

    fun pageOpened() = mutableState.update { it.copy(openPage = false) }
    fun consumeWifi() = mutableState.update { it.copy(wifi = null) }

    /** The answer to «Выходить в интернет через этот компьютер» after a pairing; null: not now. */
    fun answerOffer(start: ((profileId: String) -> Unit)?) {
        val peer = mutableState.value.offer ?: return
        mutableState.update { it.copy(offer = null) }
        if (start != null) { pick(peer.id); usePc(start) }
    }

    private fun pairing(start: () -> Unit) = background {
        try {
            phone.start()
            start()
        } catch (error: IOException) {
            mutableState.update { it.copy(message = "Компьютер не ответил. Проверьте, что телефон и компьютер в одной сети и на компьютере открыт Zapret KVN") }
        }
    }

    private fun pairingMoved(session: LinkPairingSession) {
        mutableState.update {
            when (session.status) {
                PairingStatus.Paired -> it.copy(pairing = null, found = null, offer = it.peers.firstOrNull { peer -> peer.id == session.peerId })
                PairingStatus.Failed -> it.copy(pairing = null, found = null, message = "Не добавлено: ${session.why}")
                else -> it.copy(pairing = session, pairingStep = it.pairingStep + 1)
            }
        }
    }

    fun confirmPairing() { mutableState.value.pairing?.let { background { it.confirm() } } }
    fun rejectPairing() { mutableState.value.pairing?.let { background { it.reject() } } }
    fun forget(id: String) = background { phone.forget(id) }
    fun consumeMessage() = mutableState.update { it.copy(message = null) }

    private fun words(error: IOException): String = when ((error as? LinkRefusedException)?.code) {
        null -> "Компьютер не отвечает"
        "denied" -> "На компьютере запрещено управление"
        "unpaired" -> "Компьютер забыл этот телефон: добавьте его заново"
        "no-server" -> "На компьютере нет такого сервера"
        "limit" -> "Через компьютер уже выходят в интернет столько устройств, сколько разрешает тариф. Уберите лишнее на компьютере, страница «Устройства»"
        "hotspot" -> "Точка доступа не включилась: причина показана на компьютере"
        "unknown" -> "На компьютере старая версия программы"
        else -> "Компьютер не смог выполнить команду"
    }

    private class PcProfile(val name: String, val json: String)

    private fun pcProfile(login: JsonObject, address: String): PcProfile {
        val name = login.text("name") ?: PC_PREFIX
        val port = login["port"]?.jsonPrimitive?.longOrNull ?: throw IOException("нет порта")
        val link = "socks5://${login.text("user")}:${login.text("password")}@$address:$port#${java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20")}"
        return PcProfile(name, ManagedProfileFactory.single((ImportParser.parse(link, ProfileSource.Link) as ImportCandidate.Managed).servers.single()))
    }

    private class BeforePc(val profile: String, val ran: Boolean)

    private companion object {
        /** The PC names its profile itself (`share.login`): this word and its own name. */
        const val PC_PREFIX = "Компьютер"
        fun pcProfileName(pc: String) = "$PC_PREFIX $pc"

        /** By the link of the two devices, or by the QR code of the versions before it. */
        val PC_SOURCES = setOf(ProfileSource.Link, ProfileSource.Qr)

        const val MAX_SERVERS = 5_000
        const val SHARE_READY_NANOS = 25_000_000_000L
        const val START_AGAIN_NANOS = 120_000_000_000L
        val READING = setOf("state.get", "state.watch", "servers.list")
        fun JsonObject.real(key: String): Double = (this[key] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.takeIf(Double::isFinite) ?: 0.0
    }
}

private val VpnConnectionState.running: Boolean get() = this !is VpnConnectionState.Stopped && this !is VpnConnectionState.Error
private val VpnConnectionState.profile: String? get() = when (this) {
    is VpnConnectionState.Connected -> profileId
    is VpnConnectionState.Starting -> profileId
    is VpnConnectionState.Reconnecting -> profileId
    is VpnConnectionState.Paused -> profileId
    is VpnConnectionState.Stopping -> profileId
    else -> null
}
