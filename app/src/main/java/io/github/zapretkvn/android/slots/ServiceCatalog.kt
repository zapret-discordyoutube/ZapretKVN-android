package io.github.zapretkvn.android.slots

import io.github.zapretkvn.android.config.RegionLockedDomains
import io.github.zapretkvn.android.slots.telegram.TelegramSlot
import io.github.zapretkvn.android.slots.youtube.YoutubeSlot

/**
 * How a service of the «Сервисы» tab goes (owner 2026-12-18: «сделаем отдельные сервисы для ИИ и на андроид как на виндовс»): not
 * touched, through the main server, through a server of its own (a slot), or straight past the tunnel. Stored by [id].
 */
enum class ServiceMode(val id: String) {
    Off("off"), Main("main"), Own("own"), Direct("direct");

    companion object {
        fun of(id: String?): ServiceMode = entries.firstOrNull { it.id == id } ?: Off
    }
}

/** One built-in service: what it matches on Android and how the tab shows it. */
data class ServiceSpec(
    val id: String,
    val title: String,
    val covers: String,
    val group: String,
    val packages: Set<String> = emptySet(),
    val packagePrefixes: Set<String> = emptySet(),
    val domainSuffixes: Set<String> = emptySet(),
    val cidrs: Set<String> = emptySet(),
    val defaultMode: ServiceMode = ServiceMode.Own,
    val note: String = "",
)

/**
 * The services of the tab, in routing order (first match wins), the same list as Windows `SlotCatalog.BuiltIn` with Android packages.
 * The single AI slot of 0.6.4-0.6.116 became four ([AI_SPLIT]); YouTube and Telegram keep their own objects (and the YouTube switch).
 */
object ServiceCatalog {
    const val GROUP_AI = "ИИ"
    const val GROUP_MEDIA = "Видео и общение"
    const val GROUP_GAMES = "Игры"
    const val OPENAI = "openai"
    const val ANTHROPIC = "anthropic"
    const val GEMINI = "gemini"
    const val OTHER_AI = "otherai"
    val AI_SPLIT: List<String> = listOf(OPENAI, ANTHROPIC, GEMINI, OTHER_AI)

    val all: List<ServiceSpec> by lazy {
        listOf(
            ServiceSpec(
                OPENAI, "ChatGPT и Codex", "Приложение ChatGPT и сайты OpenAI", GROUP_AI,
                packages = setOf("com.openai.chatgpt"),
                domainSuffixes = RegionLockedDomains.openai.toSet(),
            ),
            ServiceSpec(
                ANTHROPIC, "Claude", "Приложение Claude и сайты Anthropic", GROUP_AI,
                packages = setOf("com.anthropic.claude"),
                domainSuffixes = RegionLockedDomains.anthropic.toSet(),
            ),
            ServiceSpec(
                GEMINI, "Gemini", "Приложение Gemini, Gemini в приложении Google, AI Studio, NotebookLM", GROUP_AI,
                // The Gemini assistant runs inside the Google app, so that app belongs here (as the old AI slot had it).
                packages = setOf("com.google.android.apps.bard", "com.google.android.googlequicksearchbox", "com.google.android.apps.labs.language.tailwind"),
                domainSuffixes = RegionLockedDomains.gemini.toSet(),
            ),
            ServiceSpec(
                OTHER_AI, "Другие ИИ", "Perplexity, DeepSeek, Grok, Copilot, Mistral", GROUP_AI,
                packages = setOf("ai.perplexity.app.android", "com.microsoft.copilot", "com.deepseek.chat", "ai.x.grok", "ai.mistral.chat"),
                domainSuffixes = setOf("perplexity.ai", "deepseek.com", "x.ai", "grok.com", "copilot.microsoft.com", "githubcopilot.com", "mistral.ai"),
            ),
            ServiceSpec(
                SlotIds.YOUTUBE, "YouTube", "YouTube, YouTube Music и их сборки (ReVanced и другие)", GROUP_MEDIA,
                packages = YoutubeSlot.packages, domainSuffixes = YoutubeSlot.domainSuffixes,
            ),
            ServiceSpec(
                SlotIds.TELEGRAM, "Telegram", "Telegram и его сборки", GROUP_MEDIA,
                packages = TelegramSlot.packages, packagePrefixes = TelegramSlot.packagePrefixes, domainSuffixes = TelegramSlot.domains, cidrs = TelegramSlot.cidrs,
            ),
            ServiceSpec(
                "discord", "Discord", "Приложение и сайт Discord", GROUP_MEDIA,
                packages = setOf("com.discord"),
                domainSuffixes = setOf("discord.com", "discord.gg", "discordapp.com", "discordapp.net", "discord.media", "discordcdn.com"),
                defaultMode = ServiceMode.Main,
            ),
            ServiceSpec(
                "whatsapp", "WhatsApp", "WhatsApp и WhatsApp Business", GROUP_MEDIA,
                packages = setOf("com.whatsapp", "com.whatsapp.w4b"),
                domainSuffixes = setOf("whatsapp.com", "whatsapp.net", "wa.me"),
                defaultMode = ServiceMode.Main,
            ),
            ServiceSpec(
                "meta", "Instagram и Facebook", "Instagram, Facebook, Messenger и Threads", GROUP_MEDIA,
                packages = setOf("com.instagram.android", "com.facebook.katana", "com.facebook.orca", "com.facebook.lite", "com.instagram.barcelona"),
                domainSuffixes = setOf("instagram.com", "cdninstagram.com", "facebook.com", "fbcdn.net", "facebook.net", "fb.com", "threads.net", "threads.com"),
                defaultMode = ServiceMode.Main,
            ),
            ServiceSpec(
                "twitter", "X (Twitter)", "Приложение и сайт X", GROUP_MEDIA,
                packages = setOf("com.twitter.android"),
                domainSuffixes = setOf("x.com", "twitter.com", "twimg.com", "t.co"),
                defaultMode = ServiceMode.Main,
            ),
            ServiceSpec(
                "spotify", "Spotify", "Приложение и сайт Spotify", GROUP_MEDIA,
                packages = setOf("com.spotify.music"),
                domainSuffixes = setOf("spotify.com", "scdn.co", "spotifycdn.com", "spotifycdn.net"),
                defaultMode = ServiceMode.Main,
            ),
            ServiceSpec(
                "battlenet", "Battle.net и игры Blizzard", "Приложение Battle.net, магазин и вход в игры Blizzard", GROUP_GAMES,
                packages = setOf("com.blizzard.messenger", "com.blizzard.bma"),
                domainSuffixes = setOf("blizzard.com", "battle.net", "battlenet.com", "blz-contentstack.com"),
                defaultMode = ServiceMode.Main,
                note = "Игру лучше пускать напрямую или через основной сервер: отдельный сервер добавляет пинг",
            ),
            ServiceSpec(
                "steam", "Steam", "Приложение Steam, магазин и сообщество", GROUP_GAMES,
                packages = setOf("com.valvesoftware.android.steam.community", "com.valvesoftware.steamlink"),
                domainSuffixes = setOf("steampowered.com", "steamcommunity.com", "steamstatic.com", "steamcontent.com", "steamserver.net", "steam-chat.com"),
                defaultMode = ServiceMode.Direct,
            ),
        )
    }

    fun byId(id: String): ServiceSpec? = all.firstOrNull { it.id == id }

    internal fun definition(spec: ServiceSpec, pinned: String? = null, pool: List<String>? = null): SlotDefinition =
        SlotDefinition(spec.id, spec.title, spec.packages, spec.packagePrefixes, spec.domainSuffixes, spec.cidrs, pool, pinned)
}

/**
 * The modes of the services as stored (`service id -> mode id`), with the migration from the single switch «Раздельные серверы» of
 * 0.6.4-0.6.116: when nothing was stored yet and that switch was on, YouTube, Telegram and the four AI services go on servers of their own.
 */
object ServiceModes {
    val LEGACY_OWN: List<String> = listOf(SlotIds.YOUTUBE, SlotIds.TELEGRAM) + ServiceCatalog.AI_SPLIT

    fun decode(stored: String?, legacySlotsOn: Boolean): Map<String, ServiceMode> {
        if (stored == null) return if (legacySlotsOn) LEGACY_OWN.associateWith { ServiceMode.Own } else emptyMap()
        return stored.split(';').mapNotNull { part ->
            val (id, mode) = part.split('=', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
            if (ServiceCatalog.byId(id) != null || OwnApps.isOwn(id)) id to ServiceMode.of(mode) else null
        }.filter { it.second != ServiceMode.Off }.toMap()
    }

    fun encode(modes: Map<String, ServiceMode>): String =
        ids(modes).mapNotNull { id -> modes[id]?.takeIf { it != ServiceMode.Off }?.let { "$id=${it.id}" } }.joinToString(";")

    /** The ready services in catalog order, then the person's own apps ([OwnApps]). */
    private fun ids(modes: Map<String, ServiceMode>): List<String> = ServiceCatalog.all.map { it.id } + modes.keys.filter(OwnApps::isOwn).sorted()

    /** The pins of older versions name the single AI slot: the four AI services take that pin. */
    fun migratePins(pins: Map<String, String>): Map<String, String> {
        val legacy = pins[SlotIds.AI] ?: return pins
        return (pins - SlotIds.AI) + ServiceCatalog.AI_SPLIT.filter { it !in pins }.associateWith { legacy }
    }

    fun own(modes: Map<String, ServiceMode>): List<String> = ids(modes).filter { modes[it] == ServiceMode.Own }

    /** What each service that is on matches, in routing order. */
    fun specs(modes: Map<String, ServiceMode>): List<ServiceSpec> = ids(modes).filter { it in modes }.map { ServiceCatalog.byId(it) ?: OwnApps.spec(it) }
}
