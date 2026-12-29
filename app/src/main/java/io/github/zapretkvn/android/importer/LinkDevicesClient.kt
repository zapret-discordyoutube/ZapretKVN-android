package io.github.zapretkvn.android.importer

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One answer of a door of our own service. */
class DoorReply(val status: Int, val body: String, val retryAfterSeconds: Long? = null)

/**
 * The two doors `/devices/v1/bind` and `/devices/v1/links`. Only the link itself, the platform and the key go out: no install id, no KVN
 * code, no device model. Through the VPN first when it is up, then directly (owner 2026-12-03, the same order as the subscription
 * itself); the first route that brings any HTTP answer ends it. A redirect is never followed: the key goes only to the host it is for.
 */
class LinkDevicesClient(
    /** The connections to try, in order; null = this route does not exist now. */
    private val routes: () -> List<(URL) -> HttpURLConnection?>,
    /** The direct GET through the browser transport (Chrome on the wire); null = not in this build. A body cannot be sent through it, so the one binding goes without it. */
    private val browserDirect: ((url: String, headers: Map<String, String>) -> DoorReply?)? = null,
    private val vpnActive: () -> Boolean = { false },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val pausedUntil = mutableMapOf<String, Long>()

    /** [link] must be the one that has just answered: a working link is the proof that the device is the person's. [origin]: the name that answered. */
    fun bind(link: String, origin: String? = null): DevicesAnswer {
        val our = OurLink.of(link) ?: return LATER
        val json = buildJsonObject {
            put("schema", 1)
            put("link", LinkDevices.bare(link))
            put("platform", "android")
        }
        return send((origin ?: our.origin) + "/devices/v1/bind", "", json.toString())
    }

    /** [origins]: the names of the service, the one to ask first first; the next ones as with the subscription itself ([SpareNames.race]). */
    fun links(origins: List<String>, credential: String): DevicesAnswer = try {
        SpareNames.race(origins) { origin -> send("$origin/devices/v1/links", credential, null).also { if (it.reply == DevicesReply.Later && origins.size > 1) throw NoAnswer() } }.value
    } catch (_: NoAnswer) {
        LATER
    }

    private class NoAnswer : IOException()

    private fun send(url: String, credential: String, json: String?): DevicesAnswer {
        val door = url + credential.hashCode() + json.hashCode()
        synchronized(pausedUntil) { if ((pausedUntil[door] ?: 0) > now()) return LATER }
        val reply = exchange(url, credential, json) ?: return LATER
        // 409: the person has thirty devices. The app works on without a binding and does not knock at every refresh.
        (if (reply.status == 409) MAX_PAUSE_SECONDS else reply.retryAfterSeconds)?.let { synchronized(pausedUntil) { pausedUntil[door] = now() + it.coerceIn(1, MAX_PAUSE_SECONDS) * 1000 } }
        return LinkDevices.parse(reply.status, reply.body)
    }

    private fun exchange(url: String, credential: String, json: String?): DoorReply? {
        val headers = buildMap {
            put("User-Agent", "ZapretKVN")
            if (credential.isNotEmpty()) put("Authorization", "Bearer $credential")
        }
        if (json == null && !runCatching(vpnActive).getOrDefault(false)) {
            try {
                browserDirect?.invoke(url, headers)?.let { return it }
            } catch (_: IOException) {
                // No answer this way; the ordinary connection is next.
            }
        }
        for (route in routes()) {
            try {
                return ask(route(URL(url)) ?: continue, headers, json)
            } catch (_: IOException) {
                // No answer on this route; the next one is tried.
            }
        }
        return null
    }

    private fun ask(connection: HttpURLConnection, headers: Map<String, String>, json: String?): DoorReply? {
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = TIMEOUT_MILLIS
            connection.readTimeout = TIMEOUT_MILLIS
            connection.useCaches = false
            headers.forEach(connection::setRequestProperty)
            if (json != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            val stream = if (status in 200..399) connection.inputStream else connection.errorStream
            val body = stream?.use { it.readNBytesCompat(MAX_BYTES + 1) } ?: ByteArray(0)
            if (body.size > MAX_BYTES) return null
            val after = connection.getHeaderField("Retry-After")?.trim()
            val seconds = after?.toLongOrNull() ?: after?.let { (connection.getHeaderFieldDate("Retry-After", 0) - now()).takeIf { it > 0 }?.div(1000) }
            return DoorReply(status, String(body, Charsets.UTF_8), seconds)
        } finally {
            connection.disconnect()
        }
    }

    /** `InputStream.readNBytes` exists since API 33 only. */
    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (output.size() < limit) {
            val count = read(buffer, 0, minOf(buffer.size, limit - output.size()))
            if (count < 0) break
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private companion object {
        val LATER = DevicesAnswer(DevicesReply.Later)
        const val TIMEOUT_MILLIS = 8_000
        const val MAX_BYTES = 256 * 1024
        const val MAX_PAUSE_SECONDS = 6 * 3600L
    }
}

/**
 * The fetcher of subscriptions with the link of the person kept current: asks for the working link before a refresh of a subscription of
 * our service, and binds this device after one. Every way to refresh goes through it: by hand, by the clock, after a line stopped working.
 */
class LinkFollowingFetcher(
    private val inner: SubscriptionFetcher,
    private val sources: SubscriptionSourceStore,
    private val devices: LinkDeviceStore,
    private val client: LinkDevicesClient,
    private val live: () -> Boolean = { LinkDevices.LIVE },
    private val log: (String) -> Unit = {},
    /** The link of the subscription that answers now, see [HttpSubscriptionFetcher.answeredLink]. */
    private val answered: (String) -> String = { it },
) : SubscriptionFetcher {
    private val lock = Any()

    /** Where the doors of the service are for [url]: the name that answered last, the link's own, the spare ones. */
    private fun origins(url: String): List<String> =
        (listOf(answered(url), url) + sources.fallbacks(url)).mapNotNull { OurLink.of(it)?.origin }.distinct()

    override fun fetch(source: SubscriptionSource): String {
        if (!live() || OurLink.of(source.url) == null || !sources.isService(source.url)) return inner.fetch(source)
        val (url, refusal) = synchronized(lock) { follow(source.url) }
        val text = try {
            inner.fetch(source.copy(url = url))
        } catch (unreachable: SubscriptionUnreachableException) {
            throw unreachable // no answer at all says nothing about the link
        } catch (error: ImportException) {
            if (refusal.isEmpty()) throw error
            throw ImportException(refusal, error)
        }
        bind(url)
        return text
    }

    /** The subscription answers under another name now: the key of this device goes along with the link. */
    fun moved(old: String, new: String) {
        devices.get(old)?.let { devices.move(old, new, it) }
    }

    /** Binds this device for every stored link of our service that has no key yet: called when a subscription is added or replaced. */
    fun bindStored() {
        if (!live()) return
        val urls = sources.urls()
        devices.retain(urls)
        urls.forEach(::bind)
    }

    /** The link to use now, and what to tell the person should it fail (empty = the ordinary words). */
    private fun follow(url: String): Pair<String, String> {
        if (OurLink.of(url) == null) return url to ""
        val device = devices.get(url) ?: return url to ""
        if (device.credential.isEmpty()) return url to if (device.refused) LinkDevices.BIND_AGAIN else ""
        val answer = client.links(origins(url), device.credential)
        return when (answer.reply) {
            DevicesReply.Refused -> {
                sources.urls().filter { devices.get(it)?.credential == device.credential }.forEach { devices.put(it, LinkDevice(refused = true)) }
                devices.put(url, LinkDevice(refused = true))
                url to LinkDevices.BIND_AGAIN
            }
            DevicesReply.Unknown -> {
                // Forgotten by the service: a link that still works binds this phone again right after the refresh.
                devices.forget(device.credential)
                url to LinkDevices.BIND_AGAIN
            }
            DevicesReply.AccessLost -> url to LinkDevices.ACCESS_ENDED
            DevicesReply.Ok -> apply(url, device, answer) to ""
            DevicesReply.Later -> url to ""
        }
    }

    private fun apply(url: String, device: LinkDevice, answer: DevicesAnswer): String {
        val link = LinkDevices.choose(url, device.slot, answer.links) ?: return url
        if (LinkDevices.sameLink(link.url, url)) {
            if (device.slot != link.slot) devices.put(url, device.copy(slot = link.slot))
            return url
        }
        val fresh = LinkDevices.bare(link.url)
        devices.move(url, fresh, device.copy(slot = link.slot))
        sources.replaceLink(url, fresh)
        log("subscription: ссылку сменили в боте, приложение взяло новую само")
        return fresh
    }

    /** Once per subscription. A key another subscription already has is tried first: two subscriptions of one person are one device, a family's get one each. */
    private fun bind(url: String) = synchronized(lock) {
        val our = OurLink.of(url) ?: return@synchronized
        val urls = sources.urls()
        if (url !in urls || !sources.isService(url) || devices.get(url) != null) return@synchronized
        val known = urls.filter { OurLink.of(it)?.origin == our.origin }.mapNotNull { devices.get(it)?.credential?.takeIf(String::isNotEmpty) }.distinct()
        for (credential in known) {
            val mine = client.links(origins(url), credential)
            val link = mine.links.firstOrNull { LinkDevices.sameLink(it.url, url) } ?: continue
            devices.put(url, LinkDevice(credential, link.slot))
            return@synchronized
        }
        if (!devices.canKeep()) return@synchronized
        val bound = client.bind(url, OurLink.of(answered(url))?.origin)
        if (bound.reply != DevicesReply.Ok || bound.credential.isEmpty()) return@synchronized
        if (devices.put(url, LinkDevice(bound.credential))) log("subscription: если ссылку сменят в боте, приложение возьмёт новую само")
    }
}
