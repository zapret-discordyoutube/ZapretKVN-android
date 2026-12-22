package io.github.zapretkvn.android.importer

import io.github.zapretkvn.android.config.JsonConfig
import java.net.URI
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * The link of OUR OWN service: `https://<host>/<product>/v1/<public id>/<token>` (vpnbot, note link-devices 2026-12-21).
 * [origin] is where its doors `/devices/v1/…` are: always the host of the link itself, so a link is never told to another host.
 */
data class OurLink(val origin: String, val product: String) {
    companion object {
        private val SHAPE = Regex("^/(vless|mihomo|hysteria2|naive)/v1/[A-Za-z0-9_-]{4,128}/[A-Za-z0-9_-]{16,256}/?$")

        fun of(url: String?): OurLink? {
            val uri = runCatching { URI(url.orEmpty().trim()) }.getOrNull() ?: return null
            if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank() || uri.rawUserInfo != null) return null
            val product = SHAPE.find(uri.rawPath.orEmpty())?.groupValues?.get(1) ?: return null
            return OurLink("https://${uri.host.lowercase()}" + if (uri.port > 0 && uri.port != 443) ":${uri.port}" else "", product)
        }
    }
}

/** One working link of the person, as the service names it. */
data class DeviceLink(val product: String, val slot: Int, val url: String)

enum class DevicesReply {
    /** 200: the links are in the answer. */
    Ok,

    /** 401: the service does not know this device any more (the person took it off in the bot, or it did not ask for 90 days). */
    Refused,

    /** 403: the person's access ended. */
    AccessLost,

    /** No answer, 429, 503 or anything the contract does not name: the stored link goes on, the next refresh asks again. */
    Later,
}

data class DevicesAnswer(val reply: DevicesReply, val links: List<DeviceLink> = emptyList(), val credential: String = "") {
    override fun toString() = "DevicesAnswer($reply, links=${links.size}, credential=${credential.isNotEmpty()})" // neither a link nor the key may reach a log
}

/**
 * The subscription link follows the bot (owner 2026-12-21: «чтобы само KVN тоже обновляло все подписки, без участия человека»,
 * «речь ТОЛЬКО о наших подписках!»). A person who changes the link in the bot left the app with an address that answers 404. Now the app
 * is bound to the person once, by the link that works at that moment, gets a key of its own and asks for the working links before a refresh.
 *
 * The rules, without the network. The Windows twin is `Kvn.Services/Subscriptions/LinkDevices.cs`; both are held to
 * `shared/link-devices-cases.json`. The doors: `docs/ARCHITECTURE.md`, «The subscription link follows the bot».
 */
object LinkDevices {
    /** The service opens the doors on 2026-12-30; until then nothing is sent and nothing is replaced. */
    const val LIVE = false

    const val BIND_AGAIN =
        "Ссылка больше не действует, а это устройство отвязано. Откройте бота или личный кабинет, скопируйте новую ссылку и добавьте подписку заново"
    const val ACCESS_ENDED = "Подписка закончилась. Продлите её в боте или личном кабинете"

    private val CREDENTIAL = Regex("^[A-Za-z0-9_-]{43}$")

    fun parse(status: Int, body: String): DevicesAnswer {
        val json = runCatching { JsonConfig.parse(body) as? JsonObject }.getOrNull()
        return when (status) {
            401 -> DevicesAnswer(DevicesReply.Refused)
            // Another 403 is a filter on the way, not the service's word.
            403 -> DevicesAnswer(if (json.text("reason") == "access_lost") DevicesReply.AccessLost else DevicesReply.Later)
            200 -> {
                if (json == null || (json["schema"] as? JsonPrimitive)?.intOrNull != 1) return DevicesAnswer(DevicesReply.Later)
                val links = (json["links"] as? JsonArray).orEmpty().mapNotNull { item ->
                    val link = item as? JsonObject ?: return@mapNotNull null
                    val product = link.text("product")
                    val url = link.text("url")
                    if (OurLink.of(url)?.product != product) return@mapNotNull null
                    DeviceLink(product, (link["slot"] as? JsonPrimitive)?.intOrNull ?: 0, url)
                }
                DevicesAnswer(DevicesReply.Ok, links, json.text("credential").takeIf(CREDENTIAL::matches).orEmpty())
            }
            else -> DevicesAnswer(DevicesReply.Later)
        }
    }

    /**
     * Which of the person's links this subscription is now. The link the app already has wins; otherwise the same product and the slot it
     * had; otherwise the only link of that product. Several and no slot known: null, nothing is guessed.
     */
    fun choose(current: String, slot: Int?, links: List<DeviceLink>): DeviceLink? {
        val our = OurLink.of(current) ?: return null
        links.firstOrNull { sameLink(it.url, current) }?.let { return it }
        val product = links.filter { it.product == our.product }
        return product.firstOrNull { slot != null && it.slot == slot } ?: product.singleOrNull()
    }

    fun sameLink(a: String, b: String): Boolean = a.trim().trimEnd('/') == b.trim().trimEnd('/')

    private fun JsonObject?.text(key: String): String = (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull.orEmpty()
}
