package io.github.zapretkvn.android.profiles

import android.net.Uri
import io.github.zapretkvn.android.config.ConfigValidationResult
import io.github.zapretkvn.android.config.ConfigValidator
import io.github.zapretkvn.android.config.QuietOutbounds
import io.github.zapretkvn.android.diagnostics.SecretRedactor
import io.github.zapretkvn.android.importer.AndroidImportReader
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportException
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.importer.SubscriptionBinding
import io.github.zapretkvn.android.importer.SubscriptionClientProfile
import io.github.zapretkvn.android.importer.SubscriptionFetcher
import io.github.zapretkvn.android.importer.SubscriptionIdentity
import io.github.zapretkvn.android.importer.SubscriptionSource
import io.github.zapretkvn.android.importer.SubscriptionSourceStore
import io.github.zapretkvn.android.routing.InstalledRuleSets
import io.github.zapretkvn.android.routing.RoutingConfigEditor
import io.github.zapretkvn.android.routing.RoutingPreset
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Источники сырых данных импорта: системный файл, буфер обмена, QR из галереи. */
internal interface ImportInputPort {
    suspend fun readDocument(uri: Uri): DocumentContent

    fun readClipboard(): String

    suspend fun readQrImage(uri: Uri): String
}

internal data class DocumentContent(val raw: String, val displayName: String?)

internal class AndroidImportInput(private val reader: AndroidImportReader) : ImportInputPort {
    override suspend fun readDocument(uri: Uri): DocumentContent = withContext(Dispatchers.IO) {
        val raw = reader.readDocument(uri)
        DocumentContent(raw, reader.documentDisplayName(uri))
    }

    override fun readClipboard(): String = reader.readClipboardAfterUserAction()

    override suspend fun readQrImage(uri: Uri): String =
        withContext(Dispatchers.IO) { reader.readSingleQrImage(uri) }
}

/** Исходные данные импорта, из которых строится предпросмотр. */
internal data class ImportRequest(
    val raw: String,
    val source: ProfileSource,
    val suggestedName: String,
    val sourceDescription: String,
    val subscription: SubscriptionSource? = null,
)

/**
 * Всё, что нужно импорту без состояния экрана: чтение источников, разбор, подготовка JSON,
 * проверка ядром и сборка предпросмотра. Состояние и показ сообщений остаются у контроллера.
 */
internal class ImportService(
    private val store: ProfileStore,
    private val validator: ConfigValidator,
    private val input: ImportInputPort,
    private val subscriptionFetcher: SubscriptionFetcher,
    private val subscriptionSourceStore: SubscriptionSourceStore,
    private val settings: ProfilesSettingsPort,
    private val vpn: ProfilesVpnPort,
    private val installRuleSets: suspend () -> InstalledRuleSets,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    suspend fun documentRequest(uri: Uri): ImportRequest {
        val document = input.readDocument(uri)
        val displayName = document.displayName
        val suggestedName = displayName
            ?.substringBeforeLast('.', displayName)
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: "Профиль из файла"
        val sourceDescription = displayName
            ?.let(SecretRedactor::redactInline)
            ?.let { "Системный файл: $it" }
            ?: "Системный файл"
        return ImportRequest(document.raw, ProfileSource.File, suggestedName, sourceDescription)
    }

    fun clipboardRequest(): ImportRequest = ImportRequest(
        raw = input.readClipboard(),
        source = ProfileSource.Clipboard,
        suggestedName = "Профиль из буфера",
        sourceDescription = "Буфер обмена",
    )

    suspend fun qrImageContents(uri: Uri): String = input.readQrImage(uri)

    /** Содержимое QR — ссылка на подписку (нужна форма идентификации) или обычный профиль. */
    suspend fun isSubscriptionLink(contents: String): Boolean = withContext(defaultDispatcher) {
        runCatching { SubscriptionIdentity.resolveSource(contents) }.isSuccess
    }

    /** The profile that already has the subscription [url] points to. */
    suspend fun storedProfile(url: String): ProfileMetadata? {
        val address = withContext(defaultDispatcher) { runCatching { SubscriptionIdentity.resolveSource(url).url }.getOrNull() } ?: return null
        val stored = subscriptionSourceStore.profileIds(address)
        return store.profiles.value.firstOrNull { it.id in stored }
    }

    fun qrRequest(contents: String, sourceDescription: String) = ImportRequest(
        raw = contents,
        source = ProfileSource.Qr,
        suggestedName = "Профиль из QR",
        sourceDescription = sourceDescription,
    )

    /** Ссылка или конфигурация, вставленная в карточке протокола на листе «Добавить сервер». */
    fun linkRequest(contents: String) = ImportRequest(
        raw = contents,
        source = ProfileSource.Link,
        suggestedName = "Профиль из ссылки",
        sourceDescription = "Ссылка",
    )

    suspend fun urlRequest(url: String, identity: SubscriptionIdentityInput): ImportRequest =
        requestFor(resolveSubscription(url, identity))

    /** Запрос импорта по уже разобранному источнику: так повторяется подписка, запомненная при отказе. */
    suspend fun requestFor(subscription: SubscriptionSource): ImportRequest {
        val raw = fetch(subscription)
        return ImportRequest(
            raw = raw,
            source = ProfileSource.Url,
            suggestedName = "Подписка",
            sourceDescription = SecretRedactor.redactInline(subscription.url),
            subscription = subscription,
        )
    }

    /** Пустой HWID означает постоянный идентификатор этой установки. */
    suspend fun resolveSubscription(
        url: String,
        identity: SubscriptionIdentityInput,
    ): SubscriptionSource {
        // Расшифровка happ://crypt* — RSA-4096, поэтому не на главном потоке.
        val resolved = withContext(defaultDispatcher) { SubscriptionIdentity.resolveSource(url) }
        val profile = identity.clientProfile
            ?: resolved.profileHint
            ?: SubscriptionClientProfile.Zapret
        val hwid = if (identity.sendHwid) {
            SubscriptionIdentity.validateHwid(
                identity.hwid.ifBlank { settings.subscriptionDeviceId() },
            )
        } else {
            ""
        }
        return SubscriptionSource(
            url = resolved.url,
            clientProfile = profile,
            sendHwid = identity.sendHwid,
            hwid = hwid,
        )
    }

    suspend fun requireValid(rawJson: String) {
        when (val result = withContext(ioDispatcher) { validator.validate(rawJson) }) {
            ConfigValidationResult.Valid -> Unit
            is ConfigValidationResult.Invalid -> throw ImportException(result.message)
        }
    }

    /** The servers of [candidate] the core takes and what [build] made of them; the refused ones are named in a warning. */
    private suspend fun <T> accepted(
        candidate: ImportCandidate.Managed,
        json: (T) -> String,
        build: suspend (ImportCandidate.Managed) -> T,
    ): Pair<ImportCandidate.Managed, T> {
        var current = candidate
        val dropped = mutableListOf<ManagedServer>()
        while (true) {
            val built = build(current)
            val text = json(built)
            val result = withContext(ioDispatcher) { validator.validate(text) }
            if (result !is ConfigValidationResult.Invalid) {
                if (dropped.isEmpty()) return current to built
                val name = SecretRedactor.redactInline(RefusedServers.warning(dropped))
                return current.copy(importWarnings = current.importWarnings + name) to built
            }
            val left = result.refusedOutbound?.takeIf { dropped.size < RefusedServers.MAX }?.let { index ->
                withContext(defaultDispatcher) { RefusedServers.without(current.servers, text, index) }
            } ?: throw ImportException(result.message)
            dropped += current.servers - left.toSet()
            current = current.copy(servers = left)
        }
    }

    /** Разбирает [request], применяет к серверным ссылкам маршрутизацию по умолчанию и проверяет итог ядром. */
    suspend fun preview(request: ImportRequest, profiles: List<ProfileMetadata>): ImportPreviewState {
        val parsed = withContext(defaultDispatcher) {
            ImportParser.parse(request.raw, request.source, request.suggestedName)
        }
        val quiet: QuietOutbounds.JsonResult
        val candidate: ImportCandidate
        val json: String
        if (parsed is ImportCandidate.Managed) {
            val installed = installRuleSets()
            val (servers, built) = accepted(parsed, { it }) { list ->
                withContext(defaultDispatcher) { withDefaultRouting(list.toJson(), installed) }
            }
            candidate = servers
            json = built
            quiet = QuietOutbounds.JsonResult(built, emptyList())
        } else {
            candidate = parsed
            quiet = quietRawJson(parsed, parsed.toJson())
            json = quiet.json
            requireValid(json)
        }
        val baseJson = candidate.toJson()
        val appendTargets = if (candidate is ImportCandidate.Managed && candidate.servers.size == 1) {
            managedProfiles(profiles)
        } else {
            emptyList()
        }
        val name = SubscriptionNaming.renamed(candidate.suggestedName, request.source, baseJson) ?: candidate.suggestedName
        return ImportPreviewState(
            suggestedName = SecretRedactor.redactInline(name),
            sourceDescription = request.sourceDescription,
            serverCount = candidate.serverCount(),
            serverLabels = candidate.serverLabels(),
            activityWarning = importActivityWarnings(json),
            appendTargets = appendTargets,
            // Замена urltest меняет поведение — это предупреждение, а не «техническая заметка».
            importWarnings = candidate.importWarnings() + quiet.notes,
            importNotes = candidate.importNotes(),
            candidate = candidate,
            preparedJson = json,
            source = request.subscription,
        )
    }

    /** Профили, в которые можно дописать сервер: только те, что собраны приложением. */
    private suspend fun managedProfiles(profiles: List<ProfileMetadata>): List<ProfileMetadata> =
        buildList {
            for (profile in profiles) {
                if (runCatching { ManagedProfileEditor.isManaged(store.read(profile.id).json) }
                        .getOrDefault(false)
                ) {
                    add(profile)
                }
            }
        }

    /** Предпросмотр ручного обновления подписки профиля [profileId]. */
    suspend fun refreshPreview(profileId: String, profiles: List<ProfileMetadata>): ImportPreviewState {
        val binding = subscriptionSourceStore.binding(profileId)
            ?: throw ImportException("Для этого профиля не сохранён URL ручного обновления.")
        val stored = store.read(profileId)
        val raw = fetch(binding.source)
        // The fetch may have moved the profile to a new link (the provider's `new-url`, a link changed in the bot): what is written later must not bring the old one back.
        val subscription = subscriptionSourceStore.binding(profileId)?.source ?: binding.source
        val parsed = withContext(defaultDispatcher) {
            ImportParser.parse(raw, ProfileSource.Url, stored.metadata.name)
        }
        if (binding.isSplit) {
            // One server per profile: the list as a whole is asked first, so a refused row does not stop the refresh of the others.
            val usable = if (parsed is ImportCandidate.Managed) accepted(parsed, { it }) { it.toJson() }.first else parsed
            return splitRefreshPreview(profileId, binding, subscription, usable, profiles)
        }
        val quiet = quietRawJson(parsed, parsed.toJson())
        val candidate: ImportCandidate
        val update: ManagedProfileUpdate
        if (parsed is ImportCandidate.Managed) {
            val managed = ManagedProfileEditor.isManaged(stored.json)
            val (servers, built) = accepted(parsed, ManagedProfileUpdate::json) { list ->
                if (managed) {
                    ManagedProfileEditor.refreshServers(stored.json, list.servers)
                } else {
                    ManagedProfileUpdate(list.toJson(), selectedTag = "", selectionChanged = false)
                }
            }
            candidate = servers
            update = built
        } else {
            candidate = parsed
            update = if (parsed is ImportCandidate.RawJson) {
                ManagedProfileEditor.preserveSelectorDefaults(stored.json, quiet.json)
            } else {
                ManagedProfileUpdate(quiet.json, selectedTag = "", selectionChanged = false)
            }
            requireValid(update.json)
        }
        return ImportPreviewState(
            suggestedName = stored.metadata.name,
            sourceDescription = SecretRedactor.redactInline(subscription.url),
            serverCount = candidate.serverCount(),
            serverLabels = candidate.serverLabels(),
            activityWarning = importActivityWarnings(update.json),
            appendTargets = emptyList(),
            // Замена urltest меняет поведение — это предупреждение, а не «техническая заметка».
            importWarnings = candidate.importWarnings() + quiet.notes,
            importNotes = candidate.importNotes(),
            refreshProfileId = profileId,
            refreshProfileName = stored.metadata.name,
            activeRefresh = vpn.isConnectedTo(profileId),
            selectionChanged = update.selectionChanged,
            candidate = candidate,
            preparedJson = update.json,
            source = subscription,
        )
    }

    private suspend fun splitRefreshPreview(
        profileId: String,
        binding: SubscriptionBinding,
        subscription: SubscriptionSource,
        candidate: ImportCandidate,
        profiles: List<ProfileMetadata>,
    ): ImportPreviewState {
        val managed = candidate as? ImportCandidate.Managed
            ?: throw ImportException("Раздельная подписка должна возвращать список серверных ссылок.")
        val groupId = checkNotNull(binding.splitGroupId)
        val group = subscriptionSourceStore.splitGroup(profileId)
        if (group.isEmpty()) throw ImportException("Группа раздельной подписки повреждена.")
        val storedJson = group.keys.associateWith { id -> store.read(id).json }
        val installed = installRuleSets()
        val planner = SplitRefreshPlanner(
            validate = ::requireValid,
            buildNewProfile = { server ->
                withContext(defaultDispatcher) {
                    withDefaultRouting(ManagedProfileFactory.single(server), installed)
                }
            },
        )
        val plan = planner.plan(
            groupId = groupId,
            subscription = subscription,
            servers = managed.servers,
            group = group,
            storedJson = storedJson,
            connectedProfileId = vpn.connectedProfileId(),
        )
        return ImportPreviewState(
            suggestedName = plan.baseName,
            sourceDescription = SecretRedactor.redactInline(subscription.url),
            serverCount = managed.servers.size,
            serverLabels = candidate.serverLabels(),
            activityWarning = null,
            appendTargets = emptyList(),
            importWarnings = candidate.importWarnings(),
            importNotes = candidate.importNotes(),
            refreshProfileId = profileId,
            refreshProfileName = profiles.firstOrNull { it.id == profileId }?.name,
            activeRefresh = plan.connectedProfileId != null,
            splitRefreshSummary = plan.summary(),
            candidate = candidate,
            preparedJson = plan.previewJson(managed.servers),
            source = subscription,
            splitRefreshPlan = plan,
        )
    }

    private suspend fun fetch(subscription: SubscriptionSource): String =
        withContext(ioDispatcher) { subscriptionFetcher.fetch(subscription) }

    /** Сырой JSON без urltest и multiplex (аудит незаметности); ссылки приложение собирает само. */
    private suspend fun quietRawJson(candidate: ImportCandidate, json: String): QuietOutbounds.JsonResult =
        if (candidate is ImportCandidate.RawJson) {
            withContext(defaultDispatcher) { QuietOutbounds.applyToJson(json) }
        } else {
            QuietOutbounds.JsonResult(json, emptyList())
        }

    private fun withDefaultRouting(json: String, installed: InstalledRuleSets): String =
        RoutingConfigEditor.apply(json, RoutingPreset.RussiaDirect, emptyList(), installed).json
}
