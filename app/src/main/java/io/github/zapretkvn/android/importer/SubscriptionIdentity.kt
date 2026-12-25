package io.github.zapretkvn.android.importer

/** Платформенные признаки устройства, которые уходят в заголовки `X-Device-*`. */
data class DeviceIdentity(
    val os: String = "Android",
    val osVersion: String = "",
    val model: String = "",
    val locale: String = "ru-RU",
)

/** Сохранённый источник обновления профиля вместе с настройками идентификации. */
data class SubscriptionSource(
    val url: String,
    val clientProfile: SubscriptionClientProfile = SubscriptionClientProfile.Zapret,
    val sendHwid: Boolean = false,
    val hwid: String = "",
    val userAgent: String = "",
)

/** Результат разбора ссылки: адрес подписки и профиль клиента, если ссылка его задаёт. */
data class ResolvedSubscriptionSource(
    val url: String,
    val profileHint: SubscriptionClientProfile? = null,
)

object SubscriptionIdentity {

    const val MAX_HWID_LENGTH = 128

    private const val LEGACY_USER_AGENT = "Zapret-KVN-Android"

    const val APP_VERSION_HEADER = "X-Zapret-App"

    private val PRINTABLE_ASCII = 0x20..0x7e

    private val PANEL_HWID = Regex("[A-Za-z0-9=-]{10,64}")

    private val WRAPPED_SOURCE_PREFIXES = linkedMapOf(
        "happ://add/" to SubscriptionClientProfile.Happ,
        "incy://add/" to SubscriptionClientProfile.Incy,
        "incy://import/" to SubscriptionClientProfile.Incy,
        "v2raytun://import/" to SubscriptionClientProfile.V2RayTun,
    )

    private val DEEP_LINK_SCHEMES = setOf("happ", "incy", "v2raytun")

    // Веб-страница провайдера, которая лишь открывает клиент диплинком:
    // `https://host/incy/https://sub.host/token` → `incy://import/<base64>`.
    // Сам адрес подписки лежит в пути открытым текстом.
    private val LAUNCHER_PAGE_PATH = Regex(
        "/(happ|incy|v2raytun)(?:\\.html)?/+(https?(?::|%3a).+)",
        RegexOption.IGNORE_CASE,
    )

    // Remnawave отказывает по HWID ответом 2xx с узлами-заглушками `0.0.0.0:1`,
    // а причину называет только этими заголовками.
    private val HWID_REFUSAL_HEADERS = setOf("x-hwid-not-supported", "x-hwid-max-devices-reached")

    private val BASE64_ALPHABET = Regex("[A-Za-z0-9_+/=-]+")

    /**
     * HTTP-заголовок на Android собирает OkHttp и отвергает всё вне печатного ASCII,
     * причём его исключение печатает само значение. Поэтому проверка здесь строже
     * эталонной: непригодный HWID отбивается своим текстом, без утечки значения.
     */
    fun validateHwid(value: String): String {
        val text = value.trim()
        if (text.isEmpty()) throw ImportException("HWID не задан.")
        if (text.codePointCount(0, text.length) > MAX_HWID_LENGTH) {
            throw ImportException("HWID длиннее $MAX_HWID_LENGTH символов.")
        }
        if (text.any { it.code !in PRINTABLE_ASCII }) {
            throw ImportException(
                "HWID может содержать только печатные символы ASCII без пробелов по краям.",
            )
        }
        return text
    }

    /** Привести платформенное значение к тому, что примет заголовок. */
    fun headerSafeValue(value: String, fallback: String): String =
        value.trim().filter { it.code in PRINTABLE_ASCII }.take(MAX_HWID_LENGTH)
            .ifBlank { fallback }

    fun defaultUserAgent(appVersion: String): String =
        if (appVersion.isBlank()) LEGACY_USER_AGENT else "ZapretKVN/$appVersion"

    fun userAgent(
        profile: SubscriptionClientProfile,
        device: DeviceIdentity,
        appVersion: String,
    ): String = when (profile) {
        SubscriptionClientProfile.Happ -> "Happ/${appVersionOf(profile, appVersion)}"
        SubscriptionClientProfile.Incy -> "INCY/${appVersionOf(profile, appVersion)}/${device.os}"
        SubscriptionClientProfile.V2RayTun -> "v2rayTun/${appVersionOf(profile, appVersion)}"
        // Прежние подписки создавались без выбора профиля и уже известны панелям
        // под этим User-Agent, поэтому базовый профиль его сохраняет.
        SubscriptionClientProfile.Zapret, SubscriptionClientProfile.Custom -> LEGACY_USER_AGENT
    }

    /**
     * Имитация клиента должна совпадать с оригиналом, а не быть похожей: панели
     * матчат запрос правилами по заголовкам, и лишний заголовок отличает подделку
     * не хуже отсутствующего. Набор Happ снят с реального клиента — там нет ни
     * `Accept`, ни `X-App-Version`, а локаль короткая (`ru`, не `ru-RU`).
     */
    fun requestHeaders(
        source: SubscriptionSource,
        device: DeviceIdentity,
        appVersion: String,
        ownService: Boolean = false,
    ): Map<String, String> {
        val profile = source.clientProfile
        val headers = linkedMapOf(
            "User-Agent" to safeHeaderValue(
                source.userAgent.trim().ifEmpty { userAgent(profile, device, appVersion) },
                "User-Agent",
            ),
        )
        when (profile) {
            SubscriptionClientProfile.Happ -> Unit
            SubscriptionClientProfile.Incy -> {
                headers["Accept"] = "*/*"
                headers["X-App-Version"] = appVersionOf(profile, appVersion)
                headers["X-Client"] = "INCY"
                headers["X-Device-Locale"] = safeHeaderValue(device.locale, "X-Device-Locale")
            }
            SubscriptionClientProfile.V2RayTun -> {
                headers["Accept"] = "*/*"
                headers["X-App-Version"] = appVersionOf(profile, appVersion)
            }
            SubscriptionClientProfile.Zapret -> {
                headers["Accept"] = "application/json, text/plain, */*"
                // The User-Agent of this profile is kept without a version (panels know it), so the version
                // travels in its own header: the key service tells the fixed app versions apart by it
                // (agreed with the key-service session 2026-12-01). Presented profiles never send it.
                if (appVersion.isNotBlank()) headers[APP_VERSION_HEADER] = "android/${appVersion.trim()}"
            }
            SubscriptionClientProfile.Custom ->
                headers["Accept"] = "application/json, text/plain, */*"
        }
        // A link that answered as our own service: it must know this app under any name, or it would answer an ended subscription with lines of
        // text in place of the servers (agreed with the key service 2026-12-26). A panel of somebody else never sees the header with such a name.
        if (ownService && appVersion.isNotBlank()) headers[APP_VERSION_HEADER] = "android/${appVersion.trim()}"
        if (source.sendHwid) {
            val hwid = validateHwid(source.hwid)
            // Регистр имён повторяет оригинальный клиент: HTTP/1.1 его не различает,
            // но промежуточные прокси и правила панелей сравнивают строки как есть.
            val hwidHeader = if (profile == SubscriptionClientProfile.Happ) "X-Hwid" else "X-HWID"
            val osHeader = if (profile == SubscriptionClientProfile.Happ) "X-Device-Os" else "X-Device-OS"
            val verHeader = if (profile == SubscriptionClientProfile.Happ) "X-Ver-Os" else "X-Ver-OS"
            headers[hwidHeader] = safeHeaderValue(hwid, hwidHeader)
            headers[osHeader] = safeHeaderValue(device.os.ifBlank { "Android" }, osHeader)
            headers[verHeader] = safeHeaderValue(device.osVersion.ifBlank { "Android" }, verHeader)
            headers["X-Device-Model"] =
                safeHeaderValue(device.model.ifBlank { "Android" }, "X-Device-Model")
            if (profile == SubscriptionClientProfile.Incy) {
                headers["X-Device-ID"] = safeHeaderValue(hwid, "X-Device-ID")
            }
            if (profile == SubscriptionClientProfile.Happ) {
                headers["X-Device-Locale"] =
                    safeHeaderValue(shortLocale(device.locale), "X-Device-Locale")
            }
        }
        return headers
    }

    /** Happ передаёт только язык: `ru`, а не `ru-RU`. */
    private fun shortLocale(locale: String): String =
        locale.substringBefore('-').substringBefore('_').ifBlank { "ru" }

    /**
     * Панели с лимитом устройств принимают идентификатор по образцу Happ:
     * латиница, цифры, `-` и `=`, от 10 до 64 символов. Более длинный или
     * содержащий иные символы заголовок панель молча игнорирует, и лимит
     * устройств перестаёт работать вместо явной ошибки.
     */
    fun isPanelCompatibleHwid(value: String): Boolean =
        PANEL_HWID.matches(value.trim())

    /**
     * Панели с лимитом устройств отвечают обычным 404 и называют причину отдельным
     * заголовком. Без их разбора пользователь видит «HTTP 404» и не понимает, что
     * упёрся в лимит устройств.
     */
    fun describeHttpFailure(status: Int, headerNames: Collection<String?>): String {
        val normalized = headerNames.filterNotNull().map { it.lowercase() }.toSet()
        // Remnawave шлёт `x-hwid-limit` вместе с обеими причинами, поэтому
        // отсутствие HWID проверяется первым: иначе оно выдаётся за лимит.
        if ("x-hwid-not-supported" in normalized) {
            return "Провайдер требует идентификатор устройства (HWID). " +
                "Включите отправку HWID в настройках подписки."
        }
        if ("x-hwid-max-devices-reached" in normalized || "x-hwid-limit" in normalized) {
            return "Достигнут лимит устройств подписки. Отвяжите лишнее устройство " +
                "в личном кабинете или у провайдера."
        }
        return "Сервер подписки вернул HTTP $status."
    }

    /**
     * Отказ по HWID под видом успешного ответа: тело содержит лишь узлы-заглушки,
     * и импортировать их нельзя — они затрут рабочий список серверов подписки.
     */
    fun describeHwidRefusal(status: Int, headerNames: Collection<String?>): String? {
        val normalized = headerNames.filterNotNull().map { it.lowercase() }.toSet()
        if (HWID_REFUSAL_HEADERS.none { it in normalized }) return null
        return describeHttpFailure(status, headerNames)
    }

    /** Развернуть открытую add/import-ссылку клиента в обычный HTTP(S) URL подписки. */
    fun resolveSource(value: String): ResolvedSubscriptionSource {
        val text = value.trim()
        val lowered = text.lowercase()
        val scheme = text.substringBefore("://", missingDelimiterValue = "").lowercase()
        if (scheme == "http" || scheme == "https") {
            return resolveLauncherPage(text)
                ?: ResolvedSubscriptionSource(HttpSubscriptionFetcher.validatedUrl(text))
        }
        if (HappCrypt.isCryptLink(text)) {
            val decrypted = decodeWrappedHttpUrl(HappCrypt.decrypt(text).trim())
            if (isHttpUrl(decrypted)) {
                return ResolvedSubscriptionSource(
                    HttpSubscriptionFetcher.validatedUrl(decrypted),
                    SubscriptionClientProfile.Happ,
                )
            }
            throw ImportException(
                "Расшифрованная ссылка Happ не содержит адрес подписки HTTP/HTTPS.",
            )
        }
        if (scheme in DEEP_LINK_SCHEMES) {
            val body = text.substringAfter("://", missingDelimiterValue = "")
            if (body.substringBefore('?').lowercase().trimStart('/').startsWith("crypt")) {
                throw ImportException(
                    "Зашифрованные proprietary deep links этим клиентом не расшифровываются.",
                )
            }
            val queryUrl = queryParameter(text, "url") ?: queryParameter(text, "data")
            var candidate = queryUrl?.trim().orEmpty()
            var hint = if (candidate.isNotEmpty()) {
                SubscriptionClientProfile.parse(scheme)
            } else {
                null
            }
            if (candidate.isEmpty()) {
                for ((prefix, profile) in WRAPPED_SOURCE_PREFIXES) {
                    if (lowered.startsWith(prefix)) {
                        candidate = urlDecode(text.substring(prefix.length).substringBefore('#'))
                            .trim()
                        hint = profile
                        break
                    }
                }
            }
            if (candidate.isNotEmpty() && hint != null) {
                val decoded = decodeWrappedHttpUrl(candidate)
                if (isHttpUrl(decoded)) {
                    return ResolvedSubscriptionSource(
                        HttpSubscriptionFetcher.validatedUrl(decoded),
                        hint,
                    )
                }
            }
        }
        throw ImportException(
            "URL подписки должен использовать HTTP/HTTPS или открытую add/import-ссылку " +
                "Happ, INCY, v2RayTun.",
        )
    }

    /**
     * Достать подписку из страницы-запускалки клиента. Страница отвечает HTML с
     * редиректом на диплинк, а правила панели настроены под клиента из пути, —
     * поэтому возвращается и подсказка профиля.
     */
    private fun resolveLauncherPage(text: String): ResolvedSubscriptionSource? {
        val afterAuthority = text.substringAfter("://")
        val pathStart = afterAuthority.indexOf('/')
        if (pathStart < 0) return null
        val rest = afterAuthority.substring(pathStart)
        val path = rest.substringBefore('?').substringBefore('#')
        val match = LAUNCHER_PAGE_PATH.matchEntire(path) ?: return null
        var tail = match.groupValues[2]
        if (!tail.lowercase().startsWith("http:/") && !tail.lowercase().startsWith("https:/")) {
            tail = urlDecode(tail)
        }
        // Прокси и мессенджеры склеивают «//» в пути: `https:/sub.host`.
        tail = tail.replaceFirst(Regex("^(https?):/+", RegexOption.IGNORE_CASE), "$1://")
        val candidate = tail + rest.substring(path.length)
        if (!isHttpUrl(candidate)) return null
        return ResolvedSubscriptionSource(
            HttpSubscriptionFetcher.validatedUrl(candidate),
            SubscriptionClientProfile.parse(match.groupValues[1].lowercase()),
        )
    }

    private val EMULATED_PROFILES = setOf(
        SubscriptionClientProfile.Happ,
        SubscriptionClientProfile.Incy,
        SubscriptionClientProfile.V2RayTun,
    )

    private fun appVersionOf(profile: SubscriptionClientProfile, appVersion: String): String =
        when (profile) {
            SubscriptionClientProfile.Happ -> "3.13.0"
            SubscriptionClientProfile.Incy -> "1.0"
            SubscriptionClientProfile.V2RayTun -> "2.3.5"
            else -> appVersion.ifBlank { "1.0" }
        }

    private fun safeHeaderValue(value: String, name: String): String {
        val text = value.trim()
        if (text.isEmpty() || text.any { it.code !in PRINTABLE_ASCII }) {
            throw ImportException("$name содержит недопустимое значение.")
        }
        return text
    }

    private fun isHttpUrl(value: String): Boolean {
        val scheme = value.substringBefore("://", missingDelimiterValue = "").lowercase()
        return (scheme == "http" || scheme == "https") &&
            value.substringAfter("://").substringBefore('/').substringBefore('?').isNotBlank()
    }

    private fun queryParameter(url: String, name: String): String? {
        val query = url.substringAfter('?', missingDelimiterValue = "").substringBefore('#')
        if (query.isEmpty()) return null
        return query.split('&')
            .firstOrNull { it.substringBefore('=').equals(name, ignoreCase = true) }
            ?.substringAfter('=', missingDelimiterValue = "")
            ?.takeIf { it.isNotEmpty() }
            ?.let(::urlDecode)
    }

    private fun urlDecode(value: String): String = runCatching {
        java.net.URLDecoder.decode(value, Charsets.UTF_8.name())
    }.getOrDefault(value)

    /** Клиенты оборачивают адрес подписки в base64; открытый URL возвращается как есть. */
    private fun decodeWrappedHttpUrl(value: String): String {
        if (isHttpUrl(value)) return value
        val compact = value.filterNot(Char::isWhitespace)
        if (compact.isEmpty() || !BASE64_ALPHABET.matches(compact)) return value
        return runCatching { decodeBase64(compact.trimEnd('=')).trim() }.getOrDefault(value)
    }
}
