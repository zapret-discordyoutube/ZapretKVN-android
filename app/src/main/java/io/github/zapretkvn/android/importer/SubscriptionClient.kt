package io.github.zapretkvn.android.importer

import io.github.zapretkvn.android.config.JsonConfig
import io.github.zapretkvn.android.profiles.AndroidAtomicProfileWriter
import io.github.zapretkvn.android.profiles.AtomicProfileWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * A subscription did not answer under its own link, for the report about it: neither a link nor an address of the person. [host] is the name in the link,
 * [error] and [status] its failure, [route] the last way (direct | tunnel), [direct] how the way past the VPN failed (null: there was none), [spare] helped |
 * failed | none, [spareHost] the name that helped.
 */
class FetchTrouble(
    val url: String,
    val host: String,
    val status: Int?,
    val error: Throwable,
    val route: String,
    val direct: Throwable?,
    val spare: String,
    val spareHost: String = "",
)

fun interface SubscriptionFetcher {
    fun fetch(source: SubscriptionSource): String
}

class HttpSubscriptionFetcher(
    private val device: DeviceIdentity = DeviceIdentity(),
    private val appVersion: String = "",
    // Opens one connection for [url]. When [direct] is true the connection is
    // bound to the non-VPN network so the fetch bypasses the tunnel. The
    // subscription host answers the same on every path, so it is tried directly
    // first; the default (VPN when connected) path is a fallback only when the
    // direct attempt returns no answer.
    private val openConnection: (url: URL, direct: Boolean) -> HttpURLConnection? =
        { url, direct -> if (direct) null else url.openConnection() as? HttpURLConnection },
    // Whether a non-VPN network exists right now, so a direct attempt is worth
    // making. Default: never, so behaviour is unchanged until it is wired.
    private val directAvailable: () -> Boolean = { false },
    // Connection explicitly bound to the running VPN network, or null when the
    // tunnel is down. Plain http:// links travel only this way.
    private val tunnelConnection: (url: URL) -> HttpURLConnection? = { null },
    // Direct path through the browser transport (Chrome on the wire); null result —
    // the transport is unavailable in this build and HttpURLConnection is used.
    private val browserDirect: ((url: String, headers: Map<String, String>) -> Reply?)? = null,
    // Когда ни один путь не ответил: проверка по стадиям и вывод, где оборвалось и кто виноват.
    // null — как раньше, сырой текст сетевого исключения.
    private val diagnose: ((host: String, port: Int) -> Diagnosis?)? = null,
    // Строки журнала загрузки (адрес замаскирован, путь и токен не пишутся никогда).
    private val log: (String) -> Unit = {},
    // Ответ подписки получен: url источника и есть ли в ответе заголовок [SERVICE_HEADER].
    private val onServiceMarker: (url: String, present: Boolean) -> Unit = { _, _ -> },
    /** `access_lost`, with the pages where the person pays (null = not named). */
    private val onAccessLost: (url: String, renewUrl: String?, renewWebUrl: String?) -> Unit = { _, _, _ -> },
    /** The link answered as our own service before ([onServiceMarker]). */
    private val isService: (url: String) -> Boolean = { false },
    // `profile-update-interval` of the reply (hours, null = not sent): the background pass refetches that link at least this often (Windows does the same).
    private val onUpdateInterval: (url: String, hours: Int?) -> Unit = { _, _ -> },
    // What the reply says about the subscription itself (traffic, expiry, notice, support page, a move to a new link, a backup link).
    private val onProviderInfo: (url: String, info: SubscriptionProviderInfo) -> Unit = { _, _ -> },
    /** The subscription has ended: only its names count, what it said about traffic and dates before stays. */
    private val onNames: (url: String, info: SubscriptionProviderInfo) -> Unit = { _, _ -> },
    // The other links of this subscription (`fallback-domains`, fallback-url, the old link after a move), asked when the link itself is silent or fails.
    private val fallbacks: (url: String) -> List<String> = { emptyList() },
    // Ответ подписки получен: заголовок id серверов каталога ([SERVER_IDS_HEADER]) для отчётов о подключениях.
    private val onServerIds: (url: String, serviceReply: Boolean, value: String?) -> Unit = { _, _, _ -> },
    // `zapret-row-caps`: which of the service's servers carry IPv6 (owner order «IPv6 equal to IPv4», 2026-12-03).
    private val onRowCaps: (url: String, serviceReply: Boolean, value: String?) -> Unit = { _, _, _ -> },
    // `zapret-check-sites`: the sites a line is checked by (owner 2026-12-31).
    private val onCheckSites: (serviceReply: Boolean, value: String?) -> Unit = { _, _ -> },
    // Ответ подписки получен: аккаунт WARP, который сервис отдаёт в заголовке [WARP_ACCOUNT_HEADER] (владелец 2026-11-27).
    private val onWarpAccount: (url: String, serviceReply: Boolean, value: String?, edges: String?) -> Unit = { _, _, _, _ -> },
    // Подписка не получена после попытки по сети: HTTP-статус ответа (null — ответа не было), ошибка и путь
    // последней попытки (direct | tunnel) — для отчёта об ошибке приложения (ни адреса, ни ссылки).
    private val onFailure: (FetchTrouble) -> Unit = {},
    // VPN поднят: «сеть по умолчанию» — туннель.
    private val vpnActive: () -> Boolean = { false },
) : SubscriptionFetcher {
    /** Путь и статус последней попытки одной загрузки (для [onFailure]). */
    private class Track {
        var path: Path? = null
        var status: Int? = null
        /** How the way past the VPN failed; null: it was not gone or it answered. */
        var direct: Throwable? = null
        /** The VPN is on and there is no network under it: nothing can answer, and that says nothing about the name. */
        var offline = false
    }

    /** The link that answered last instead of the stored one: asked first the next time. For the life of the process. */
    private val answered = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The link of [url] that answers now: another name when the stored one did not. */
    fun answeredLink(url: String): String = answered[url] ?: url

    /**
     * The stored link and its spare ones ([SpareNames]). Whatever name answers, the reply belongs to the subscription [SubscriptionSource.url]: its marks,
     * dates and notes are kept under the stored link. The stored link itself changes only by a move, and only to a name that has answered this device.
     */
    override fun fetch(source: SubscriptionSource): String {
        val spare = runCatching { fallbacks(source.url) }.getOrDefault(emptyList())
        val links = (listOfNotNull(answered[source.url]?.takeIf { it in spare }, source.url) + spare).distinct()
        val tracks = java.util.concurrent.ConcurrentHashMap<String, Track>()
        val won = try {
            SpareNames.race(links, isAnswer = { it is AccessLost }, late = { winner, link, error ->
                // the link of the person was only slower than the head start: it works and is asked first again; or it is silent to its end
                if (link == source.url) { if (error == null || error is AccessLost) answered.remove(source.url, winner) else fail(source.url, tracks, error, links, winner) }
            }) { link ->
                if (link != source.url) log("subscription: спрашиваю подписку по запасному имени")
                fetchTracked(source.copy(url = link), Track().also { tracks[link] = it }, source.url)
            }
        } catch (ended: AccessLost) {
            runCatching { onAccessLost(source.url, ended.answer.reply.renewUrl, ended.answer.reply.renewWebUrl) }
            runCatching { onNames(source.url, proven(source, ended.answer)) }
            throw ImportException(ACCESS_LOST_MESSAGE).also { fail(source.url, tracks, it, links) }
        } catch (transport: IOException) {
            fail(source.url, tracks, transport, links)
            throw explained(source.url, transport)
        } catch (error: ImportException) {
            throw error.also { fail(source.url, tracks, it, links) }
        }
        if (won.link == source.url) answered -= source.url
        else {
            answered[source.url] = won.link
            if (source.url !in won.failed) log("subscription: основное имя ещё молчит, запасное ответило раньше")
            won.failed[source.url]?.let { fail(source.url, tracks, it, links, won.link) }
            log("subscription: ответило запасное имя подписки")
        }
        accept(source, won.value)
        return won.value.text
    }

    private fun fail(url: String, tracks: Map<String, Track>, error: Throwable, links: List<String>, helped: String = "") {
        val track = tracks[url]?.takeUnless { it.offline } ?: return
        fun host(link: String) = runCatching { URI(link).host }.getOrNull().orEmpty().lowercase()
        val route = when (track.path ?: return) {
            Path.Direct -> "direct"
            Path.Tunnel -> "tunnel"
            Path.Default -> if (runCatching(vpnActive).getOrDefault(false)) "tunnel" else "direct"
        }
        val spare = if (helped.isNotEmpty()) "helped" else if (links.size > 1) "failed" else "none"
        runCatching { onFailure(FetchTrouble(url, host(url), track.status, error, route, track.direct, spare, host(helped))) }
    }

    /** No name answered at all: one check by stages names who is to blame. */
    private fun explained(url: String, transport: IOException): Exception {
        val parsed = URI(validatedUrl(url))
        val port = if (parsed.port > 0) parsed.port else if (parsed.scheme.equals("https", true)) 443 else 80
        val diagnosis = runCatching { diagnose?.invoke(parsed.host.orEmpty(), port) }.getOrNull() ?: return transport
        diagnosis.logLines.forEach(log)
        return SubscriptionUnreachableException(diagnosis.message(), transport, diagnosis.vpnUntried)
    }

    /** One answer of the subscription: [link] is the address that gave it, after the redirects. */
    private class Answer(val reply: Reply, val text: String, val asked: String, val link: String)

    private class AccessLost(val answer: Answer) : ImportException(ACCESS_LOST_MESSAGE)

    /** What the answer says about the names. A move counts only when the new name has answered this device: the old one may be the only one that works here. */
    private fun proven(source: SubscriptionSource, answer: Answer): SubscriptionProviderInfo {
        val info = SubscriptionProviderInfo.parse(answer.reply.providerHeaders, answer.text, if (answer.link == answer.asked) source.url else answer.link)
        val target = info.movedTo.takeIf(String::isNotEmpty) ?: return info
        if (runCatching { validatedUrl(target) }.getOrNull() == validatedUrl(answer.asked)) return info
        val works = try {
            fetchTracked(source.copy(url = target), Track(), source.url)
            true
        } catch (_: AccessLost) {
            true
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            false
        }
        if (!works) log("subscription: новый адрес подписки отсюда не отвечает, остаюсь на прежнем")
        return if (works) info else info.copy(movedTo = "")
    }

    private fun accept(source: SubscriptionSource, answer: Answer) {
        val reply = answer.reply
        val serviceReply = isServiceReply(reply.headerNames)
        val info = runCatching { proven(source, answer) }.getOrDefault(SubscriptionProviderInfo.EMPTY)
        // After a move the same words are kept under the new link too: the profile is bound to it from now on.
        for (url in listOf(source.url, info.movedTo).filter(String::isNotEmpty)) {
            onServiceMarker(url, serviceReply)
            onUpdateInterval(url, reply.updateIntervalHours)
            onServerIds(url, serviceReply, reply.serverIds)
            onRowCaps(url, serviceReply, reply.rowCaps)
            onCheckSites(serviceReply, reply.checkSites)
        }
        onWarpAccount(source.url, serviceReply, reply.warpAccount, reply.warpEdges)
        runCatching { onProviderInfo(source.url, info) }
    }

    private fun fetchTracked(source: SubscriptionSource, track: Track, stored: String): Answer {
        val url = validatedUrl(source.url)
        val parsed = URI(url)
        val host = parsed.host.orEmpty()
        val port = if (parsed.port > 0) parsed.port else if (parsed.scheme.equals("https", true)) 443 else 80
        val tag = FetchMasking.hostTag(host, port)
        val started = System.nanoTime()
        fun elapsed() = "%.1f".format((System.nanoTime() - started) / 1e9)
        // Ссылка без шифрования: токен в адресе и список серверов в ответе провайдер
        // прочитал бы целиком. Такая ссылка идёт только через туннель, напрямую — никогда.
        if (exposesCleartext(url)) {
            log("subscription $tag: http:// — только через туннель")
            return fetchVia(source, Path.Tunnel, track, stored)
        }
        val direct = directAvailable()
        val vpnUp = runCatching(vpnActive).getOrDefault(false)
        track.offline = vpnUp && !direct
        log("subscription $tag: загрузка начата, VPN=${if (vpnUp) "есть" else "нет"}, прямой путь=${if (direct) "есть" else "нет"}")
        // Through the VPN first when it is up, then direct (owner 2026-12-03: «make the subscription loading go THROUGH THE PROXY VPN FIRST
        // and then directly», «it's better this way, safer»: the provider never sees the request). The tunnel's own rule pins the
        // subscription hosts of this app to the VPN (RuntimeConfigBuilder.ownFetchRule), so a Russian host does not leave «directly» inside it.
        if (vpnUp) {
            try {
                return fetchVia(source, Path.Tunnel, track, stored).also { log("subscription $tag: ответ получен через VPN за ${elapsed()} с") }
            } catch (transport: IOException) {
                log(
                    "subscription $tag: ответа нет через VPN за ${elapsed()} с: " +
                        "${FetchMasking.redactHost(transport.message.orEmpty(), host)} [${transport.javaClass.simpleName}]",
                )
            } catch (noTunnel: ImportException) {
                // The VPN network went away between the check and the request: the same as no answer through it.
                if (noTunnel.message != CLEARTEXT_NEEDS_TUNNEL) throw noTunnel
                log("subscription $tag: сеть VPN недоступна, иду напрямую")
            }
        }
        if (direct) {
            try {
                return fetchVia(source, Path.Direct, track, stored).also { log("subscription $tag: ответ получен напрямую за ${elapsed()} с") }
            } catch (transport: IOException) {
                // No response reached us on the direct (non-VPN) path — only
                // this "no answer" case is retried through the default network,
                // which is the VPN tunnel when connected. A real HTTP answer
                // (ImportException, e.g. a 404 for a revoked link) is
                // authoritative and propagates instead of being masked here.
                track.direct = transport
                log(
                    "subscription $tag: ответа нет напрямую за ${elapsed()} с: " +
                        "${FetchMasking.redactHost(transport.message.orEmpty(), host)} [${transport.javaClass.simpleName}]",
                )
            }
        }
        try {
            return fetchVia(source, Path.Default, track, stored).also { log("subscription $tag: ответ получен через сеть по умолчанию за ${elapsed()} с") }
        } catch (transport: IOException) {
            log(
                "subscription $tag: ответа нет и по умолчанию за ${elapsed()} с: " +
                    "${FetchMasking.redactHost(transport.message.orEmpty(), host)} [${transport.javaClass.simpleName}]",
            )
            throw transport
        }
    }

    private enum class Path { Direct, Default, Tunnel }

    private fun open(url: URL, path: Path): HttpURLConnection? = when (path) {
        Path.Direct -> openConnection(url, true)
        Path.Default -> openConnection(url, false)
        Path.Tunnel -> tunnelConnection(url) ?: throw ImportException(CLEARTEXT_NEEDS_TUNNEL)
    }

    /** [stored]: the link of the subscription, whatever name is asked here. */
    private fun fetchVia(source: SubscriptionSource, path: Path, track: Track, stored: String): Answer {
        track.path = path
        track.status = null
        var current = validatedUrl(source.url)
        val origin = URI(current).host.orEmpty()
        repeat(MAX_REDIRECTS + 1) { redirectIndex ->
            // Идентификатор устройства принадлежит только исходному провайдеру:
            // на редиректе к чужому хосту он снимается, как браузеры снимают Authorization.
            val sameOrigin = URI(current).host.orEmpty().equals(origin, ignoreCase = true)
            val effective = if (sameOrigin) source else source.copy(sendHwid = false, hwid = "")
            val headers = SubscriptionIdentity.requestHeaders(effective, device, appVersion, ownService = sameOrigin && isService(stored))
            val reply = exchange(current, path, headers)
            if (reply.status in REDIRECT_CODES) {
                if (redirectIndex == MAX_REDIRECTS) {
                    throw ImportException("Слишком много перенаправлений подписки.")
                }
                val location = reply.location
                    ?: throw ImportException("Сервер вернул перенаправление без адреса.")
                val next = runCatching { URI(current).resolve(location).toString() }
                    .map(::validatedUrl)
                    .getOrElse {
                        throw ImportException("Сервер вернул некорректный адрес перенаправления.")
                    }
                if (current.startsWith("https://", true) && next.startsWith("http://", true)) {
                    throw ImportException("Переход подписки с HTTPS на HTTP запрещён.")
                }
                current = next
                return@repeat
            }
            // The service said it plainly: no talk of a refused client. The stored servers stay (owner 2026-12-26: a plain word, not an error).
            // With 200 too: other clients get a list of dead rows with it, and that list must never replace the servers here.
            // The entrance of the service may take the word off, the page of the payment stays: a 403 that names it says the same.
            val namesPayment = !reply.renewUrl.isNullOrBlank() || !reply.renewWebUrl.isNullOrBlank()
            if (reply.outcome.equals(OUTCOME_ACCESS_LOST, ignoreCase = true) || reply.status == 403 && namesPayment) {
                track.status = reply.status
                throw AccessLost(Answer(reply, "", validatedUrl(source.url), current))
            }
            if (reply.status !in 200..299) {
                track.status = reply.status
                throw ImportException(
                    FetchJudge.answeredMessage(
                        reply.status,
                        SubscriptionIdentity.describeHttpFailure(reply.status, reply.headerNames),
                    ),
                )
            }
            SubscriptionIdentity.describeHwidRefusal(reply.status, reply.headerNames)
                ?.let { throw ImportException(FetchJudge.answeredMessage(reply.status, it)) }
            val body = reply.body ?: throw ImportException("Подписка больше 4 МБ.")
            return Answer(reply, body.toString(Charsets.UTF_8), validatedUrl(source.url), current)
        }
        throw ImportException("Не удалось получить подписку.")
    }

    /** Один ответ сервера подписки, каким бы путём он ни пришёл. [body] null — больше лимита. */
    class Reply(
        val status: Int,
        val headerNames: Set<String>,
        val location: String?,
        val body: ByteArray?,
        /** Значение заголовка [SERVER_IDS_HEADER] (id серверов каталога сервиса) или null. */
        val serverIds: String? = null,
        /** Значение заголовка [WARP_ACCOUNT_HEADER] (аккаунт WARP, который отдаёт сервис) или null. */
        val warpAccount: String? = null,
        /** Значение заголовка [WARP_EDGES_HEADER] (другие края WARP от сервиса) или null. */
        val warpEdges: String? = null,
        /** Значение заголовка `zapret-row-caps` (какие серверы сервиса пропускают IPv6) или null. */
        val rowCaps: String? = null,
        /** Значение заголовка `zapret-check-sites`; null = нет. */
        val checkSites: String? = null,
        /** `profile-update-interval`: how often the provider asks to be refetched, hours; null = not sent. */
        val updateIntervalHours: Int? = null,
        /** Values of [SubscriptionProviderInfo.HEADERS] present in the reply, lower-case names. */
        val providerHeaders: Map<String, String> = emptyMap(),
        /** The value of [OUTCOME_HEADER]: what the service of the subscription decided. */
        val outcome: String? = null,
        val renewUrl: String? = null,
        val renewWebUrl: String? = null,
    ) {
        companion object {
            /** The one place that reads the headers of a reply: both transports come here, so a new header cannot be forgotten in one of them. */
            fun of(status: Int, headerNames: Set<String>, location: String?, body: ByteArray?, header: (String) -> String?): Reply = Reply(
                status, headerNames, location, body,
                serverIds = header(SERVER_IDS_HEADER),
                warpAccount = header(WARP_ACCOUNT_HEADER),
                warpEdges = header(WARP_EDGES_HEADER),
                rowCaps = header(io.github.zapretkvn.clientreports.RowCapsHeader.NAME),
                checkSites = header(io.github.zapretkvn.android.config.CheckSites.HEADER),
                updateIntervalHours = updateInterval(header(UPDATE_INTERVAL_HEADER)),
                providerHeaders = SubscriptionProviderInfo.HEADERS.mapNotNull { name -> header(name)?.let { name to it } }.toMap(),
                outcome = header(OUTCOME_HEADER),
                renewUrl = header(RENEW_HEADER),
                renewWebUrl = header(RENEW_WEB_HEADER),
            )
        }
    }

    /**
     * Прямой путь — браузерным транспортом, если он есть: ClientHello и HTTP/2 как у
     * Chrome. Иначе, и для туннеля, — HttpURLConnection на выбранной сети.
     */
    private fun exchange(url: String, path: Path, headers: Map<String, String>): Reply {
        if (path == Path.Direct) browserDirect?.invoke(url, headers)?.let { return it }
        val connection = open(URL(url), path) ?: throw ImportException("URL подписки не является HTTP(S).")
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = TIMEOUT_MILLIS
            connection.readTimeout = TIMEOUT_MILLIS
            // Subscription snapshots and HTTP validators are intentionally not cached.
            // Every user refresh is an unconditional fetch, so a parser/runtime revision can
            // never strand an old partially parsed body behind a newly stored ETag.
            connection.useCaches = false
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            val status = connection.responseCode
            val names = connection.headerFields.orEmpty().keys.filterNotNull().toSet()
            if (status !in 200..299) return Reply.of(status, names, connection.getHeaderField("Location"), null, connection::getHeaderField)
            if (connection.contentLengthLong > MAX_IMPORT_BYTES) return Reply(status, names, null, null)
            connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_IMPORT_BYTES) return Reply(status, names, null, null)
                    output.write(buffer, 0, count)
                }
                return Reply.of(status, names, null, output.toByteArray(), connection::getHeaderField)
            }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val CLEARTEXT_NEEDS_TUNNEL =
            "Ссылка подписки без шифрования (http://): без VPN её и список серверов видит провайдер. " +
                "Подключите VPN и обновите подписку или возьмите ссылку https://."

        /** http:// не к самому устройству: адрес и ответ уходят в сеть открытым текстом. */
        fun exposesCleartext(url: String): Boolean {
            val uri = runCatching { URI(url) }.getOrNull() ?: return false
            if (!uri.scheme.equals("http", ignoreCase = true)) return false
            val host = uri.host?.trim('[', ']')?.lowercase() ?: return false
            return host != "localhost" && host != "127.0.0.1" && host != "::1"
        }

        fun validatedUrl(raw: String): String {
            val value = raw.trim()
            val uri = runCatching { URI(value) }
                .getOrElse { throw ImportException("Некорректный URL подписки.") }
            if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank()) {
                throw ImportException("Поддерживаются только полные HTTP(S) URL подписок.")
            }
            // Fragments are client-side labels and are never sent in an HTTP request.
            // Drop them before fetching and persisting the refresh source.
            val fetchUri = if (uri.rawFragment != null) URI(value.substringBefore('#')) else uri
            return fetchUri.toASCIIString()
        }

        /**
         * Ответ подписки самого сервиса Zapret VPN (vpnbot, решение владельца 2026-11-16). Для
         * её профилей приложение не показывает адрес сервера и не берёт страну из GeoIP:
         * страна — только флаг в имени. Достаточно наличия заголовка; имя хоста подписки
         * в приложение не зашивается (домен сменяется и не должен попасть в открытый код).
         */
        const val SERVICE_HEADER = "zapret-vpn-service"

        /** Id серверов каталога сервиса для отчётов о подключениях (`client-reports`, решение владельца 19.11.2026). */
        const val SERVER_IDS_HEADER = io.github.zapretkvn.clientreports.ServerIdHeader.NAME

        /** Аккаунт WARP, который сервис отдаёт подписке (`docs/WARP_ACCOUNT_DELIVERY.md` of the Python app (tag v0.8.146)). */
        const val WARP_ACCOUNT_HEADER = io.github.zapretkvn.android.config.WarpAccountDelivery.HEADER

        /** Другие адреса, порты и имена WARP от сервиса (`WarpEdges`). */
        const val WARP_EDGES_HEADER = io.github.zapretkvn.android.config.WarpEdges.HEADER

        /** How often the provider asks to be refetched, hours (the header the Windows app and other clients honour). */
        const val UPDATE_INTERVAL_HEADER = "profile-update-interval"
        const val OUTCOME_HEADER = "X-VPnBot-Outcome"
        const val OUTCOME_ACCESS_LOST = "access_lost"
        const val RENEW_HEADER = "X-VPnBot-Renew"
        const val RENEW_WEB_HEADER = "X-VPnBot-Renew-Web"
        /** Until the service names the pages itself (agreed 2026-12-26). The label says only which app the person came from. The web page opens without a login (the tariffs page of the cabinet did not). */
        const val RENEW_BOT = "https://telegram.me/zapretvpns_bot?start=renew_kvn_android"
        const val RENEW_CABINET = "https://lk.zapret.moe/bot/renew_kvn_android"
        const val ACCESS_LOST_MESSAGE = "Подписка закончилась. Продлите её в боте. Список серверов сохранён."

        /** The header's hours, or null when it is missing or not a positive whole number (a week at most: a bigger value is a provider's typo, not a reason to stop refreshing). */
        fun updateInterval(value: String?): Int? = value?.trim()?.toIntOrNull()?.takeIf { it > 0 }?.coerceAtMost(168)

        fun isServiceReply(headerNames: Collection<String>): Boolean =
            headerNames.any { it.equals(SERVICE_HEADER, ignoreCase = true) }

        private const val TIMEOUT_MILLIS = 15_000
        private const val MAX_REDIRECTS = 3
        const val MAX_IMPORT_BYTES = 4 * 1024 * 1024
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}

/**
 * A refresh binding may describe either one ordinary profile or one member of a split
 * subscription. Split metadata lets the updater reconcile the whole group after a single fetch.
 */
data class SubscriptionBinding(
    val source: SubscriptionSource,
    val splitGroupId: String? = null,
    val splitMemberKey: String? = null,
    val splitBaseName: String? = null,
    val knownMemberKeys: Set<String> = emptySet(),
) {
    val isSplit: Boolean get() = splitGroupId != null && splitMemberKey != null
}

/** Stores refresh URLs outside profiles/index.json, which remains credentials-free UI metadata. */
class SubscriptionSourceStore(
    private val root: File,
    private val writer: AtomicProfileWriter = AndroidAtomicProfileWriter(),
) {
    private val mutex = Mutex()
    private val serviceIds = MutableStateFlow<Set<String>>(emptySet())

    /**
     * Профили подписок сервиса Zapret VPN (ответ пришёл с [HttpSubscriptionFetcher.SERVICE_HEADER]).
     * Обновляется при каждой записи источников и отметок; до [refreshServiceProfileIds] пуст.
     */
    val serviceProfileIds: StateFlow<Set<String>> = serviceIds.asStateFlow()

    private val infos = MutableStateFlow<Map<String, SubscriptionProviderInfo>>(emptyMap())

    /** profile id -> what its provider last said about the subscription (traffic, expiry, notice, support page, a move). */
    val providerInfo: StateFlow<Map<String, SubscriptionProviderInfo>> = infos.asStateFlow()

    /** The service answered `access_lost`: the last known facts stay, the servers are not touched. Pages other than https are not taken. */
    fun noteEnded(url: String, renewUrl: String?, renewWebUrl: String?, nowMillis: Long = System.currentTimeMillis()) = runBlocking {
        mutex.withLock {
            val hash = urlHash(url) ?: return@withLock
            val stored = readInfos()
            val previous = stored[hash] ?: SubscriptionProviderInfo.EMPTY
            fun page(raw: String?, spare: String) = raw?.trim()?.takeIf { it.startsWith("https://", ignoreCase = true) && it.length <= 300 } ?: spare
            writeInfos(
                stored + (hash to previous.copy(
                    endedAtMillis = previous.endedAtMillis.takeIf { it > 0 } ?: nowMillis,
                    renewUrl = page(renewUrl, HttpSubscriptionFetcher.RENEW_BOT),
                    renewWebUrl = page(renewWebUrl, HttpSubscriptionFetcher.RENEW_CABINET),
                )),
            )
            publishServiceIds(read(), readMarks()) // the screens learn it now, not after a restart
        }
    }

    /**
     * Keeps what a reply said about the subscription of [url] (by the URL's hash, like [markService]) and acts on a move: every profile
     * bound to [url] gets the new link, the old one becomes its backup and the header shows «Подписка переехала на …» (owner 2026-12-13:
     * switch by itself, like Happ). Returns the ids of the moved profiles. Blocking, called from the fetch (IO thread).
     */
    fun noteProviderInfo(url: String, info: SubscriptionProviderInfo, nowMillis: Long = System.currentTimeMillis()): Set<String> = runBlocking {
        mutex.withLock {
            val hash = urlHash(url) ?: return@withLock emptySet()
            val stored = readInfos()
            val previous = stored[hash]
            // A move notice stays for three days after the move, also across later refreshes of the new link.
            val keep = previous?.takeIf { it.movedNotice.isNotEmpty() && nowMillis - it.movedAtMillis < MOVE_NOTICE_MILLIS }
            val kept = info.copy(movedTo = "", fallbackUrl = "", spareNames = null, movedNotice = keep?.movedNotice.orEmpty(), movedAtMillis = keep?.movedAtMillis ?: 0)
            if (kept.isEmpty) writeInfos(stored - hash) else if (previous != kept) writeInfos(stored + (hash to kept))
            applyNames(url, hash, info, nowMillis).also { if (it.isEmpty()) publishServiceIds(read(), readMarks()) }
        }
    }

    /** The subscription has ended and its reply still names where it answers: the names are taken, everything else stays as it was. */
    fun noteNames(url: String, info: SubscriptionProviderInfo, nowMillis: Long = System.currentTimeMillis()): Set<String> = runBlocking {
        mutex.withLock { urlHash(url)?.let { applyNames(url, it, info, nowMillis) }.orEmpty() }
    }

    /** The spare links of a reply and its move ([HttpSubscriptionFetcher] has proven the new name). A list of names is the whole truth: what it leaves out is dead. */
    private fun applyNames(url: String, hash: String, info: SubscriptionProviderInfo, nowMillis: Long): Set<String> {
            val backups = readBackups().toMutableMap()
            val names = info.spareNames
            if (names != null) {
                val links = SpareNames.links(url, names)
                if (links.isEmpty()) backups -= hash else backups[hash] = links
            } else if (info.fallbackUrl.isNotEmpty()) {
                val list = backups[hash].orEmpty()
                if (info.fallbackUrl !in list) backups[hash] = (listOf(info.fallbackUrl) + list).take(MAX_BACKUPS)
            }
            var moved = emptySet<String>()
            val target = info.movedTo.takeIf(String::isNotEmpty)?.let { runCatching { HttpSubscriptionFetcher.validatedUrl(it) }.getOrNull() }
            val entries = read()
            val normalized = runCatching { HttpSubscriptionFetcher.validatedUrl(url) }.getOrNull()
            if (target != null && normalized != null && target != normalized) {
                moved = entries.filterValues { it.source.url == normalized }.keys
                if (moved.isNotEmpty()) {
                    val next = entries.mapValues { (id, binding) -> if (id in moved) binding.copy(source = binding.source.copy(url = target)) else binding }
                    val newHash = urlHash(target)
                    if (newHash != null) {
                        backups[newHash] = if (names != null) SpareNames.links(target, names) else (backups[hash].orEmpty() + normalized).distinct().filter { it != target }.take(MAX_BACKUPS)
                        backups -= hash
                        val infos = readInfos()
                        val notice = (infos[hash] ?: SubscriptionProviderInfo.EMPTY).copy(movedNotice = runCatching { URI(target).host }.getOrNull().orEmpty(), movedAtMillis = nowMillis)
                        writeInfos(infos - hash + (newHash to notice))
                        readMarks().let { if (hash in it) writeMarks(it - hash + newHash) }
                        readIntervals().let { all -> all[hash]?.let { writeIntervals(all - hash + (newHash to it)) } }
                    }
                    writeBackups(backups.filterValues { it.isNotEmpty() })
                    write(next)
                    return moved
                }
            }
            if (backups != readBackups()) writeBackups(backups)
            return moved
    }

    /** The stored links, each once. Blocking (IO thread). */
    fun urls(): Set<String> = runBlocking { mutex.withLock { read().values.mapTo(linkedSetOf()) { it.source.url } } }

    /** The profiles whose link is [url] (compared without the name after «#»). */
    suspend fun profileIds(url: String): Set<String> = withContext(Dispatchers.IO) {
        val address = runCatching { HttpSubscriptionFetcher.validatedUrl(url) }.getOrNull() ?: return@withContext emptySet()
        mutex.withLock { read().filterValues { it.source.url == address }.keys }
    }

    /**
     * The person changed the link in the bot ([LinkFollowingFetcher]): every profile bound to [old] gets [new] with the service mark, the
     * interval and the notes of the old one. The old link is dead by the person's own will, so it is no backup.
     */
    fun replaceLink(old: String, new: String): Set<String> = runBlocking {
        mutex.withLock {
            val from = runCatching { HttpSubscriptionFetcher.validatedUrl(old) }.getOrNull() ?: return@withLock emptySet()
            val to = runCatching { HttpSubscriptionFetcher.validatedUrl(new) }.getOrNull() ?: return@withLock emptySet()
            val oldHash = urlHash(from)!!
            val newHash = urlHash(to)!!
            val entries = read()
            val moved = entries.filterValues { it.source.url == from }.keys
            if (moved.isEmpty() || oldHash == newHash) return@withLock emptySet()
            readMarks().let { if (oldHash in it) writeMarks(it - oldHash + newHash) }
            readIntervals().let { all -> all[oldHash]?.let { writeIntervals(all - oldHash + (newHash to it)) } }
            readInfos().let { all -> all[oldHash]?.let { writeInfos(all - oldHash + (newHash to it)) } }
            readBackups().let { all -> if (oldHash in all) writeBackups(all - oldHash + (newHash to all.getValue(oldHash).filter { it != from })) }
            write(entries.mapValues { (id, binding) -> if (id in moved) binding.copy(source = binding.source.copy(url = to)) else binding })
            moved
        }
    }

    /** The backup links stored for [url] (newest first). Blocking, called from the fetch (IO thread). */
    fun fallbacks(url: String): List<String> = runBlocking {
        mutex.withLock { urlHash(url)?.let { readBackups()[it] }.orEmpty() }
    }

    /**
     * Отметка «ответ этой ссылки — от сервиса». Хранится SHA-256 нормализованного URL, а не
     * сам URL: токен ссылки не копируется во второй файл. Вызывается из загрузчика подписки
     * (поток IO, блокирующий вызов).
     */
    /** Did this link answer with our service's header before (the mark of [markService])? */
    fun isService(url: String): Boolean = runBlocking {
        mutex.withLock { urlHash(url)?.let { it in readMarks() } ?: false }
    }

    /** Remembers the `profile-update-interval` of this link (by the URL's hash, like [markService]); null forgets it. Blocking, called from the fetch (IO thread). */
    fun noteUpdateInterval(url: String, hours: Int?) = runBlocking {
        mutex.withLock {
            val hash = urlHash(url) ?: return@withLock
            val intervals = readIntervals()
            val next = if (hours == null) intervals - hash else intervals + (hash to hours)
            if (next != intervals) writeIntervals(next)
        }
    }

    /** profile id -> the interval its provider asked for, hours (only the profiles whose provider sent one). */
    suspend fun updateIntervals(): Map<String, Int> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val intervals = readIntervals(); if (intervals.isEmpty()) return@withLock emptyMap()
            read().mapNotNull { (id, binding) -> urlHash(binding.source.url)?.let(intervals::get)?.let { id to it } }.toMap()
        }
    }

    /** The link answered with [HttpSubscriptionFetcher.SERVICE_HEADER] the last time it was fetched. */
    fun isServiceUrl(url: String): Boolean = runBlocking {
        mutex.withLock { urlHash(url)?.let { it in readMarks() } ?: false }
    }

    fun markService(url: String, present: Boolean) = runBlocking {
        mutex.withLock {
            val hash = urlHash(url) ?: return@withLock
            val marks = readMarks()
            val next = if (present) marks + hash else marks - hash
            if (next != marks) writeMarks(next)
            publishServiceIds(read(), next)
        }
    }

    suspend fun refreshServiceProfileIds() = withContext(Dispatchers.IO) {
        mutex.withLock { publishServiceIds(read(), readMarks()) }
    }

    suspend fun get(profileId: String): SubscriptionSource? = withContext(Dispatchers.IO) {
        mutex.withLock { read()[profileId]?.source }
    }

    suspend fun binding(profileId: String): SubscriptionBinding? = withContext(Dispatchers.IO) {
        mutex.withLock { read()[profileId] }
    }

    suspend fun splitGroup(profileId: String): Map<String, SubscriptionBinding> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val entries = read()
                val groupId = entries[profileId]?.splitGroupId ?: return@withLock emptyMap()
                entries.filterValues { it.splitGroupId == groupId }
            }
        }

    /** Atomically replaces every binding in a split group. An empty map removes the group. */
    suspend fun replaceSplitGroup(
        groupId: String,
        bindings: Map<String, SubscriptionBinding>,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            require(groupId.isNotBlank()) { "Пустой id группы подписки." }
            require(bindings.values.all { it.splitGroupId == groupId && it.isSplit }) {
                "Некорректная группа подписки."
            }
            val entries = read().filterValues { it.splitGroupId != groupId }.toMutableMap()
            bindings.forEach { (profileId, binding) ->
                entries[profileId] = binding.normalized()
            }
            write(entries)
        }
    }

    suspend fun ids(): Set<String> = withContext(Dispatchers.IO) {
        mutex.withLock { read().keys }
    }

    suspend fun put(profileId: String, source: SubscriptionSource) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val entries = read().toMutableMap()
            val normalized = source.normalized()
            val existing = entries[profileId]
            if (existing?.isSplit == true) {
                entries.replaceAll { _, binding ->
                    if (binding.splitGroupId == existing.splitGroupId) binding.copy(source = normalized)
                    else binding
                }
            } else {
                entries[profileId] = SubscriptionBinding(normalized)
            }
            write(entries)
        }
    }

    suspend fun remove(profileId: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val entries = read().toMutableMap()
            if (entries.remove(profileId) != null) write(entries)
        }
    }

    suspend fun retain(profileIds: Set<String>) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val entries = read()
            val retained = entries.filterKeys(profileIds::contains)
            if (retained.size != entries.size) write(retained)
        }
    }

    private fun read(): Map<String, SubscriptionBinding> {
        if (!file.isFile) return emptyMap()
        return try {
            val rootObject = JsonConfig.parse(file.readText(Charsets.UTF_8)) as? JsonObject
                ?: throw ImportException("Хранилище источников подписок повреждено.")
            rootObject.mapNotNull { (id, value) -> parseEntry(value)?.let { id to it } }.toMap()
        } catch (error: ImportException) {
            throw error
        } catch (error: Exception) {
            throw ImportException("Не удалось прочитать источники подписок.", error)
        }
    }

    /** Записи до появления настроек идентификации хранились одной строкой URL. */
    private fun parseEntry(value: JsonElement): SubscriptionBinding? = when (value) {
        is JsonPrimitive -> value.contentOrNull?.let { SubscriptionBinding(SubscriptionSource(it)) }
        is JsonObject -> value.string(URL_KEY)?.let { url ->
            val source = SubscriptionSource(
                url = url,
                clientProfile = SubscriptionClientProfile.parse(value.string(CLIENT_PROFILE_KEY)),
                sendHwid = value.boolean(SEND_HWID_KEY),
                hwid = value.string(HWID_KEY).orEmpty(),
                userAgent = value.string(USER_AGENT_KEY).orEmpty(),
            )
            val groupId = value.string(SPLIT_GROUP_KEY)
            val memberKey = value.string(SPLIT_MEMBER_KEY)
            SubscriptionBinding(
                source = source,
                splitGroupId = groupId?.takeIf { memberKey != null },
                splitMemberKey = memberKey?.takeIf { groupId != null },
                splitBaseName = value.string(SPLIT_BASE_NAME_KEY),
                knownMemberKeys = value.stringSet(KNOWN_MEMBERS_KEY),
            )
        }
        else -> null
    }

    private fun publishServiceIds(entries: Map<String, SubscriptionBinding>, marks: Set<String>) {
        val stored = readInfos()
        infos.value = if (stored.isEmpty()) emptyMap() else entries.mapNotNull { (id, binding) -> urlHash(binding.source.url)?.let(stored::get)?.let { id to it } }.toMap()
        serviceIds.value = if (marks.isEmpty()) {
            emptySet()
        } else {
            entries.filterValues { urlHash(it.source.url) in marks }.keys
        }
    }

    private fun readMarks(): Set<String> {
        if (!serviceFile.isFile) return emptySet()
        // Повреждённый файл отметок — не повод ломать подписки: отметки вернёт следующая загрузка.
        val array = runCatching { JsonConfig.parse(serviceFile.readText(Charsets.UTF_8)) as? JsonArray }
            .getOrNull() ?: return emptySet()
        return array.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }.toSet()
    }

    private fun readIntervals(): Map<String, Int> {
        if (!intervalFile.isFile) return emptyMap()
        val obj = runCatching { JsonConfig.parse(intervalFile.readText(Charsets.UTF_8)) as? JsonObject }.getOrNull() ?: return emptyMap()
        return obj.mapNotNull { (hash, value) -> (value as? JsonPrimitive)?.contentOrNull?.toIntOrNull()?.takeIf { it > 0 }?.let { hash to it } }.toMap()
    }

    private fun writeIntervals(intervals: Map<String, Int>) {
        val json = buildJsonObject { intervals.toSortedMap().forEach { (hash, hours) -> put(hash, hours) } }
        writer.writeAtomic(intervalFile, JsonConfig.format(json).toByteArray(Charsets.UTF_8))
    }

    private fun readInfos(): Map<String, SubscriptionProviderInfo> {
        if (!infoFile.isFile) return emptyMap()
        val obj = runCatching { JsonConfig.parse(infoFile.readText(Charsets.UTF_8)) as? JsonObject }.getOrNull() ?: return emptyMap()
        return obj.mapNotNull { (hash, value) ->
            val o = value as? JsonObject ?: return@mapNotNull null
            fun long(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L
            fun text(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull.orEmpty()
            hash to SubscriptionProviderInfo(
                uploadBytes = long("up"), downloadBytes = long("down"), totalBytes = long("total"), expireEpochSeconds = long("expire"),
                announce = text("announce"), supportUrl = text("support"), webPageUrl = text("web"),
                hasUsage = (o["usage"] as? JsonPrimitive)?.contentOrNull == "true",
                // Records written before 0.6.103 have no "traffic": they came only from lines with a counter.
                hasTraffic = ((o["traffic"] ?: o["usage"]) as? JsonPrimitive)?.contentOrNull == "true",
                movedNotice = text("moved"), movedAtMillis = long("moved_at"),
                endedAtMillis = long("ended"), renewUrl = text("renew"), renewWebUrl = text("renew_web"),
            )
        }.toMap()
    }

    private fun writeInfos(values: Map<String, SubscriptionProviderInfo>) {
        val json = buildJsonObject {
            values.toSortedMap().forEach { (hash, i) ->
                putJsonObject(hash) {
                    if (i.hasUsage) {
                        put("usage", true); put("up", i.uploadBytes); put("down", i.downloadBytes); put("total", i.totalBytes); put("expire", i.expireEpochSeconds)
                        put("traffic", i.hasTraffic)
                    }
                    if (i.announce.isNotEmpty()) put("announce", i.announce)
                    if (i.supportUrl.isNotEmpty()) put("support", i.supportUrl)
                    if (i.webPageUrl.isNotEmpty()) put("web", i.webPageUrl)
                    if (i.movedNotice.isNotEmpty()) { put("moved", i.movedNotice); put("moved_at", i.movedAtMillis) }
                    if (i.endedAtMillis > 0) { put("ended", i.endedAtMillis); put("renew", i.renewUrl); put("renew_web", i.renewWebUrl) }
                }
            }
        }
        writer.writeAtomic(infoFile, JsonConfig.format(json).toByteArray(Charsets.UTF_8))
    }

    /** Backup links hold the provider's token like index.json does, so they live in the same private folder, never in a log. */
    private fun readBackups(): Map<String, List<String>> {
        if (!backupFile.isFile) return emptyMap()
        val obj = runCatching { JsonConfig.parse(backupFile.readText(Charsets.UTF_8)) as? JsonObject }.getOrNull() ?: return emptyMap()
        return obj.mapNotNull { (hash, value) ->
            (value as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }?.takeIf { it.isNotEmpty() }?.let { hash to it }
        }.toMap()
    }

    private fun writeBackups(values: Map<String, List<String>>) {
        val json = buildJsonObject { values.toSortedMap().forEach { (hash, list) -> put(hash, buildJsonArray { list.forEach { add(JsonPrimitive(it)) } }) } }
        writer.writeAtomic(backupFile, JsonConfig.format(json).toByteArray(Charsets.UTF_8))
    }

    private fun writeMarks(marks: Set<String>) {
        val json = buildJsonArray { marks.sorted().forEach { add(JsonPrimitive(it)) } }
        writer.writeAtomic(serviceFile, JsonConfig.format(json).toByteArray(Charsets.UTF_8))
    }

    private fun write(entries: Map<String, SubscriptionBinding>) {
        publishServiceIds(entries, readMarks())
        val json = buildJsonObject {
            entries.toSortedMap().forEach { (id, binding) ->
                val source = binding.source
                putJsonObject(id) {
                    put(URL_KEY, source.url)
                    put(CLIENT_PROFILE_KEY, source.clientProfile.id)
                    put(SEND_HWID_KEY, source.sendHwid)
                    if (source.sendHwid && source.hwid.isNotBlank()) put(HWID_KEY, source.hwid)
                    if (source.userAgent.isNotBlank()) put(USER_AGENT_KEY, source.userAgent)
                    if (binding.isSplit) {
                        put(SPLIT_GROUP_KEY, binding.splitGroupId!!)
                        put(SPLIT_MEMBER_KEY, binding.splitMemberKey!!)
                        binding.splitBaseName?.takeIf(String::isNotBlank)
                            ?.let { put(SPLIT_BASE_NAME_KEY, it) }
                        put(
                            KNOWN_MEMBERS_KEY,
                            buildJsonArray {
                                binding.knownMemberKeys.sorted().forEach { add(JsonPrimitive(it)) }
                            },
                        )
                    }
                }
            }
        }
        writer.writeAtomic(file, JsonConfig.format(json).toByteArray(Charsets.UTF_8))
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.boolean(key: String): Boolean =
        (this[key] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() ?: false

    private fun JsonObject.stringSet(key: String): Set<String> =
        (this[key] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
            .toSet()

    private fun SubscriptionSource.normalized(): SubscriptionSource = copy(
        url = HttpSubscriptionFetcher.validatedUrl(url),
        hwid = if (sendHwid) SubscriptionIdentity.validateHwid(hwid) else "",
    )

    private fun SubscriptionBinding.normalized(): SubscriptionBinding = copy(
        source = source.normalized(),
        knownMemberKeys = knownMemberKeys.filter(String::isNotBlank).toSet(),
    )

    private val file: File get() = File(root, "index.json")
    private val serviceFile: File get() = File(root, "service.json")
    private val intervalFile: File get() = File(root, "update-intervals.json")
    private val infoFile: File get() = File(root, "provider-info.json")
    private val backupFile: File get() = File(root, "backup-links.json")

    companion object {
        /** SHA-256 of the normalised link: other files name a subscription by it, so the link's token is never copied. */
        internal fun urlHash(url: String): String? {
            val normalized = runCatching { HttpSubscriptionFetcher.validatedUrl(url) }.getOrNull() ?: return null
            return MessageDigest.getInstance("SHA-256")
                .digest(normalized.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }

        private const val URL_KEY = "url"
        private const val CLIENT_PROFILE_KEY = "client_profile"
        private const val SEND_HWID_KEY = "send_hwid"
        private const val HWID_KEY = "hwid"
        private const val USER_AGENT_KEY = "user_agent"
        private const val SPLIT_GROUP_KEY = "split_group"
        private const val SPLIT_MEMBER_KEY = "split_member"
        private const val SPLIT_BASE_NAME_KEY = "split_base_name"
        private const val KNOWN_MEMBERS_KEY = "known_members"
        private const val MAX_BACKUPS = 4
        private const val MOVE_NOTICE_MILLIS = 3L * 24 * 60 * 60 * 1000
    }
}
