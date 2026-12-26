package io.github.zapretkvn.android.profiles

import android.net.Uri
import io.github.zapretkvn.android.config.ConfigAnalyzer
import io.github.zapretkvn.android.config.DnsMode
import io.github.zapretkvn.android.importer.ImportException
import io.github.zapretkvn.android.importer.SubscriptionFetcher
import io.github.zapretkvn.android.importer.SubscriptionSource
import io.github.zapretkvn.android.importer.SubscriptionSourceStore
import io.github.zapretkvn.android.importer.SubscriptionUnreachableException
import io.github.zapretkvn.android.routing.InstalledRuleSets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImportControllerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.Default + Job())
    private val state = MutableStateFlow(ProfilesUiState())
    private val vpn = FakeVpnPort()
    private val settings = FakeSettingsPort()
    private var feed = ""
    private val deviceCodes = java.util.concurrent.CopyOnWriteArrayList<String>()
    private var fetchFailure: Throwable? = null
    private lateinit var store: ProfileStore
    private lateinit var sources: SubscriptionSourceStore
    private lateinit var pending: PendingSubscriptions
    private lateinit var controller: ImportController
    private lateinit var service: ImportService

    /** Stops at the first outbound with a REALITY key that is not one, in the words of the real core (Xray 26.12.22 inside our sing-box). */
    private var coreRefusesBrokenKeys = false
    private var checks = 0
    private val validator = io.github.zapretkvn.android.config.ConfigValidator { raw ->
        val outbounds = (io.github.zapretkvn.android.config.JsonConfig.parse(raw) as kotlinx.serialization.json.JsonObject)["outbounds"]
        val index = (outbounds as? kotlinx.serialization.json.JsonArray)?.indexOfFirst { "pbk=not-a-key" in it.toString() } ?: -1
        checks++
        if (!coreRefusesBrokenKeys || index < 0) {
            JsonSyntaxValidator.validate(raw)
        } else {
            val message = "initialize outbound[$index]: infra/conf: failed to build outbound config with tag proxy > infra/conf: failed to build " +
                "stream settings for outbound detour > infra/conf: Failed to build REALITY config. > infra/conf: invalid \"password\": not-a-key"
            io.github.zapretkvn.android.config.ConfigValidationResult.Invalid(message, io.github.zapretkvn.android.config.CoreRefusal.outboundIndex(message))
        }
    }

    private fun brokenKey(name: String) =
        "vless://11111111-1111-4111-8111-111111111111@$name.example:443?type=tcp&security=reality&pbk=not-a-key&sid=ab&sni=example.com&fp=chrome#$name"

    private val one = vlessLink("one.example", "One", '1')
    private val two = vlessLink("two.example", "Two", '2')

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun setUp() = runBlocking {
        store = ProfileStore(temporaryFolder.newFolder("profiles"), JsonSyntaxValidator, JvmAtomicProfileWriter())
        store.initialize()
        sources = SubscriptionSourceStore(temporaryFolder.newFolder("subs"), JvmAtomicProfileWriter())
        pending = PendingSubscriptions(
            SubscriptionSourceStore(temporaryFolder.newFolder("pending"), JvmAtomicProfileWriter()),
            limit = 2,
        )
        val installed = InstalledRuleSets(
            1,
            mapOf("zapret-ru-domains" to "/rs/domains.srs", "zapret-ru-ip" to "/rs/ip.srs"),
        )
        val install: suspend () -> InstalledRuleSets = { installed }
        val operations = ProfilesOperations(state, scope)
        service = ImportService(
            store = store,
            validator = validator,
            input = object : ImportInputPort {
                override suspend fun readDocument(uri: Uri): DocumentContent = error("не используется")
                override fun readClipboard(): String = feed
                override suspend fun readQrImage(uri: Uri): String = error("не используется")
            },
            subscriptionFetcher = SubscriptionFetcher { fetchFailure?.let { throw it }; feed },
            subscriptionSourceStore = sources,
            settings = settings,
            vpn = vpn,
            installRuleSets = install,
        )
        controller = ImportController(
            state = state,
            operations = operations,
            service = service,
            committer = ImportCommitter(store, sources, settings, install),
            splitCommitter = SplitRefreshCommitter(store, sources, {}, ::newProfileId),
            store = store,
            vpn = vpn,
            settings = settings,
            pending = pending,
            deviceCode = { text -> text.startsWith("kvnlink://").also { if (it) deviceCodes += text } },
        )
    }

    @Test
    fun `an invitation of a computer goes to the devices page and is not imported`() = runBlocking {
        setUp()

        controller.importQr(" kvnlink://pair?id=1 ")
        awaitCondition { deviceCodes.isNotEmpty() }
        idle()

        assertEquals(listOf("kvnlink://pair?id=1"), deviceCodes)
        assertNull(state.value.importPreview)
        assertNull(state.value.message)
    }

    @Test
    fun `servers the core refuses are left out and the rest of the list is added`() = runBlocking {
        setUp()
        coreRefusesBrokenKeys = true
        feed = listOf(one, brokenKey("Bad"), two, brokenKey("Worse")).joinToString("\n")

        controller.importClipboard()
        awaitCondition { state.value.importPreview != null || state.value.message != null }

        val preview = checkNotNull(state.value.importPreview) { state.value.message.orEmpty() }
        assertEquals(2, preview.serverCount)
        assertEquals(3, checks)
        assertTrue(preview.importWarnings.any { "не принимает ядро: 2 (например, «Bad»)" in it })
        assertFalse(preview.preparedJson.contains("not-a-key"))
    }

    @Test
    fun `a list of refused servers only is refused with the words of the core`() = runBlocking {
        setUp()
        coreRefusesBrokenKeys = true
        feed = listOf(brokenKey("Bad"), brokenKey("Worse")).joinToString("\n")

        controller.importClipboard()
        awaitCondition { state.value.importPreview != null || state.value.message != null }

        assertNull(state.value.importPreview)
        assertTrue(state.value.message.orEmpty().contains("REALITY"))
    }

    private fun unreachable(vpnUntried: Boolean) = SubscriptionUnreachableException(
        "Не удалось загрузить подписку. Виноват: блокировка сети или провайдера (вероятно).",
        java.io.IOException("timeout"),
        vpnUntried,
    )

    private suspend fun idle() {
        awaitCondition { !state.value.busy }
    }

    @Test
    fun `subscription that is unreachable only because the vpn is down is remembered`() = runBlocking {
        setUp()
        fetchFailure = unreachable(vpnUntried = true)

        controller.importUrl("https://sub.example/list?token=abc")
        idle()

        val remembered = pending.all()
        assertEquals(1, remembered.size)
        assertEquals("https://sub.example/list?token=abc", remembered.single().second.url)
        assertTrue(state.value.message.orEmpty().contains("блокировка сети"))
        assertNull(state.value.importPreview)
        assertTrue(store.profiles.value.isEmpty())
    }

    @Test
    fun `unreachable with the vpn already tried is not remembered`() = runBlocking {
        setUp()
        fetchFailure = unreachable(vpnUntried = false)

        controller.importUrl("https://sub.example/list")
        idle()

        assertTrue(pending.all().isEmpty())
    }

    @Test
    fun `an answer of the server is final and not remembered`() = runBlocking {
        setUp()
        fetchFailure = ImportException("Не удалось загрузить подписку. Виноват: сервер подписки (бот). Ответ сервера: 404")

        controller.importUrl("https://sub.example/revoked")
        idle()

        assertTrue(pending.all().isEmpty())
        assertTrue(state.value.message.orEmpty().contains("404"))
    }

    @Test
    fun `a full queue says so instead of promising a retry`() = runBlocking {
        setUp()
        fetchFailure = unreachable(vpnUntried = true)
        for (name in listOf("a", "b", "c")) {
            controller.importUrl("https://sub.example/$name")
            idle()
        }

        assertEquals(2, pending.all().size)
        assertTrue(state.value.message.orEmpty().contains("эта не запомнена"))
    }

    @Test
    fun `remembered subscription becomes a profile when the vpn is up`() = runBlocking {
        setUp()
        fetchFailure = unreachable(vpnUntried = true)
        controller.importUrl("https://sub.example/list")
        idle()
        assertEquals(1, pending.all().size)

        fetchFailure = null
        feed = "$one\n$two"
        controller.retryPendingSubscriptions()

        assertTrue(pending.all().isEmpty())
        val profiles = store.profiles.value
        assertEquals(1, profiles.size)
        assertTrue(state.value.refreshableProfileIds.contains(profiles.single().id))
        assertTrue(state.value.message.orEmpty().startsWith("Запомненная подписка загружена"))
        assertEquals(profiles.single().id, settings.settings.value.activeProfileId)
        assertEquals("https://sub.example/list", sources.get(profiles.single().id)?.url)
    }

    @Test
    fun `retry keeps the subscription while the server is still unreachable`() = runBlocking {
        setUp()
        fetchFailure = unreachable(vpnUntried = true)
        controller.importUrl("https://sub.example/list")
        idle()

        controller.retryPendingSubscriptions()

        assertEquals(1, pending.all().size)
        assertTrue(store.profiles.value.isEmpty())
    }

    @Test
    fun `retry drops a subscription the server refuses and says why`() = runBlocking {
        setUp()
        fetchFailure = unreachable(vpnUntried = true)
        controller.importUrl("https://sub.example/list")
        idle()
        fetchFailure = ImportException("Ответ сервера: лимит устройств исчерпан")

        controller.retryPendingSubscriptions()

        assertTrue(pending.all().isEmpty())
        assertTrue(store.profiles.value.isEmpty())
        assertTrue(state.value.message.orEmpty().contains("лимит устройств"))
    }

    @Test
    fun `retry with an empty queue changes nothing`() = runBlocking {
        setUp()
        feed = "$one"

        controller.retryPendingSubscriptions()

        assertTrue(store.profiles.value.isEmpty())
        assertNull(state.value.message)
    }

    @Test
    fun `server link in a qr code opens a preview with default routing`() = runBlocking {
        setUp()

        controller.importQr(one)
        awaitCondition { state.value.importPreview != null }
        idle()

        val preview = checkNotNull(state.value.importPreview)
        assertEquals(1, preview.serverCount)
        assertTrue(preview.isSingleManaged)
        assertFalse(preview.isRefresh)
        assertEquals("QR-код", preview.sourceDescription)
        assertTrue(preview.preparedJson.contains("zapret-ru-domains"))
        assertNull(state.value.message)
    }

    @Test
    fun `subscription link in a qr code asks for identity instead of previewing`() = runBlocking {
        setUp()

        controller.importQr("  https://sub.example/list?token=abc  ")
        awaitCondition { state.value.subscriptionLinkPrompt != null }

        assertEquals("https://sub.example/list?token=abc", state.value.subscriptionLinkPrompt?.url)
        assertEquals(SubscriptionLinkOrigin.Qr, state.value.subscriptionLinkPrompt?.origin)
        assertNull(state.value.importPreview)
        controller.closeSubscriptionLinkPrompt()
        assertNull(state.value.subscriptionLinkPrompt)
    }

    @Test
    fun `core rejection of the prepared json is reported and no preview is shown`() = runBlocking {
        setUp()
        feed = "{broken"

        controller.importClipboard()
        awaitCondition { state.value.message != null }
        idle()

        assertNull(state.value.importPreview)
        assertFalse(state.value.busy)
    }

    @Test
    fun `confirming creates the profile makes it active on first import and closes the preview`() = runBlocking {
        setUp()
        controller.importQr(one)
        awaitCondition { state.value.importPreview != null }
        idle()

        controller.confirmImport("Мой профиль")
        awaitCondition { state.value.importCompletion != null }
        idle()

        val completion = checkNotNull(state.value.importCompletion)
        assertEquals("Мой профиль", completion.profileName)
        assertNull(state.value.importPreview)
        assertEquals(completion.profileId, settings.settings.value.activeProfileId)
        assertEquals(listOf(DnsMode.Automatic), settings.dnsModes)
        assertEquals("Профиль сохранён. Подключение не запускалось.", state.value.message)
        assertEquals(1, store.profiles.value.size)
        controller.consumeCompletion()
        assertNull(state.value.importCompletion)
    }

    @Test
    fun `second import keeps the active profile`() = runBlocking {
        setUp()
        state.value = state.value.copy(settings = state.value.settings.copy(activeProfileId = "existing"))
        controller.importQr(one)
        awaitCondition { state.value.importPreview != null }
        controller.confirmImport("Второй")
        awaitCondition { state.value.importCompletion != null }

        assertNull(settings.settings.value.activeProfileId)
        assertTrue(settings.dnsModes.isEmpty())
    }

    @Test
    fun `confirm without preview fails with a clear message`() = runBlocking {
        setUp()

        controller.confirmImport("x")
        awaitCondition { state.value.message != null }

        assertEquals("Предпросмотр импорта уже закрыт.", state.value.message)
    }

    @Test
    fun `subscription is split into one profile per server`() = runBlocking {
        setUp()
        feed = "$one\n$two"
        controller.importUrl("https://sub.example/list", review = true)
        awaitCondition { state.value.importPreview != null }
        idle()
        val preview = checkNotNull(state.value.importPreview)
        assertTrue(preview.splitSupported)
        assertTrue(preview.hasSubscriptionUrl)

        controller.confirmImportPerServer("Группа")
        awaitCondition { state.value.importCompletion != null }
        idle()

        assertEquals(2, store.profiles.value.size)
        assertEquals("Создано профилей: 2. Подключение не запускалось.", state.value.message)
        assertEquals(2, state.value.refreshableProfileIds.size)
        val bindings = store.profiles.value.map { checkNotNull(sources.binding(it.id)) }
        assertEquals(1, bindings.map { it.splitGroupId }.distinct().size)
        assertTrue(bindings.all { it.isSplit })
    }

    @Test
    fun `a subscription is added by one confirmation and the first one leads to the home page`() = runBlocking {
        setUp()
        feed = "$one\n$two"
        controller.importUrl("https://sub.example/list#Name", name = "Мой VPN")
        awaitCondition { state.value.importCompletion != null }
        idle()

        val profile = store.profiles.value.single()
        assertEquals("Мой VPN", profile.name)
        assertEquals("https://sub.example/list", sources.get(profile.id)?.url)
        assertTrue(checkNotNull(state.value.importCompletion).openHome)
        assertNull(state.value.importPreview)
        assertFalse(state.value.addingSubscription)
        assertEquals("Подписка «Мой VPN» добавлена, серверов: 2. Нажмите «Подключить».", state.value.message)

        // The button pressed a second time: nothing is added twice, the name after «#» makes no other link of it.
        controller.consumeCompletion()
        controller.importUrl("https://sub.example/list")
        awaitCondition { state.value.message == "Эта подписка уже добавлена: «Мой VPN»." }
        idle()
        assertEquals(1, store.profiles.value.size)
    }

    @Test
    fun `a subscription with remarks is shown before it is added`() = runBlocking {
        setUp()
        coreRefusesBrokenKeys = true
        feed = listOf(one, brokenKey("Bad")).joinToString("\n")
        controller.importUrl("https://sub.example/list")
        awaitCondition { state.value.importPreview != null }
        idle()

        assertTrue(store.profiles.value.isEmpty())
        assertFalse(state.value.addingSubscription)
    }

    @Test
    fun `a tapped link waits for the word of the person and a pasted one is unwrapped`() = runBlocking {
        setUp()
        controller.importTapped("happ://add/https://sub.example/list", "Имя")
        awaitCondition { state.value.subscriptionLinkPrompt != null }
        idle()
        assertEquals(SubscriptionLinkPrompt("happ://add/https://sub.example/list", SubscriptionLinkOrigin.Link, "Имя"), state.value.subscriptionLinkPrompt)
        assertTrue(store.profiles.value.isEmpty())

        controller.closeSubscriptionLinkPrompt()
        controller.importLink("zapretkvn://import?url=https%3A%2F%2Fsub.example%2Flist")
        awaitCondition { state.value.subscriptionLinkPrompt != null }
        assertEquals("https://sub.example/list", state.value.subscriptionLinkPrompt?.url)
    }

    @Test
    fun `single server cannot be split`() = runBlocking {
        setUp()
        controller.importQr(one)
        awaitCondition { state.value.importPreview != null }
        idle()

        controller.confirmImportPerServer("x")
        awaitCondition { state.value.message != null }

        assertEquals("Разделять можно только подписку с несколькими серверами.", state.value.message)
        assertTrue(store.profiles.value.isEmpty())
    }

    @Test
    fun `single server is appended to a managed profile`() = runBlocking {
        setUp()
        feed = one
        val base = store.create("База", ManagedProfileFactory.single(managedServers(one).single()), ProfileSource.Link)
        state.value = state.value.copy(profiles = store.profiles.value)
        controller.importQr(two)
        awaitCondition { state.value.importPreview != null }
        idle()
        assertEquals(listOf(base.id), state.value.importPreview?.appendTargets?.map { it.id })

        controller.confirmAppend(base.id)
        awaitCondition { state.value.importPreview == null }
        idle()

        assertEquals("Сервер добавлен в База. Работающий VPN не изменён.", state.value.message)
        assertEquals(2, ConfigAnalyzer.selectorGroups(store.read(base.id).json).single().outbounds.size)
    }

    @Test
    fun `manual refresh previews and applies new servers without restarting an idle vpn`() = runBlocking {
        setUp()
        val profile = store.create("Подписка", ManagedProfileFactory.single(managedServers(one).single()), ProfileSource.Url)
        sources.put(profile.id, SubscriptionSource("https://sub.example/list"))
        state.value = state.value.copy(profiles = store.profiles.value)
        feed = "$one\n$two"

        controller.refreshSubscription(profile.id)
        awaitCondition { state.value.importPreview != null }
        idle()
        val preview = checkNotNull(state.value.importPreview)
        assertTrue(preview.isRefresh)
        assertEquals(profile.id, preview.refreshProfileId)
        assertEquals(2, preview.serverCount)

        controller.confirmRefresh(restartConnected = false)
        awaitCondition { state.value.importPreview == null }
        idle()

        assertEquals("Подписка обновлена. Работающий VPN не изменён.", state.value.message)
        assertEquals(2, ConfigAnalyzer.selectorGroups(store.read(profile.id).json).single().outbounds.size)
        assertTrue(vpn.restarts.isEmpty())
    }

    @Test
    fun `refresh does not bring back the server chosen before the selection changed`() = runBlocking {
        setUp()
        val profile = store.create("Подписка", ManagedProfileFactory.subscription(managedServers(one, two)), ProfileSource.Url)
        sources.put(profile.id, SubscriptionSource("https://sub.example/list"))
        state.value = state.value.copy(profiles = store.profiles.value)
        feed = "$one\n$two"

        controller.refreshSubscription(profile.id)
        awaitCondition { state.value.importPreview != null }
        idle()
        // Пока открыт предпросмотр, пользователь выбрал другой сервер.
        val stored = store.read(profile.id).json
        val group = ConfigAnalyzer.selectorGroups(stored).single()
        val other = group.outbounds.first { it != group.default }
        store.update(profile.id, ConfigAnalyzer.selectServer(stored, group.tag, other))

        controller.confirmRefresh(restartConnected = false)
        awaitCondition { state.value.importPreview == null }
        idle()

        assertEquals(other, ConfigAnalyzer.selectorGroups(store.read(profile.id).json).single().default)
    }

    @Test
    fun `subscription link in the clipboard opens the url form instead of a format error`() = runBlocking {
        setUp()
        feed = "https://sub.example/list?token=abc\n"

        controller.importClipboard()
        awaitCondition { state.value.subscriptionLinkPrompt != null }
        idle()

        assertEquals("https://sub.example/list?token=abc", state.value.subscriptionLinkPrompt?.url)
        assertEquals(SubscriptionLinkOrigin.Clipboard, state.value.subscriptionLinkPrompt?.origin)
        assertNull(state.value.importPreview)
        assertNull(state.value.message)
    }

    @Test
    fun `server link in the clipboard still opens a preview`() = runBlocking {
        setUp()
        feed = one

        controller.importClipboard()
        awaitCondition { state.value.importPreview != null }

        assertNull(state.value.subscriptionLinkPrompt)
    }

    @Test
    fun `background refresh leaves out a server the core refuses`() = runBlocking {
        setUp()
        val profile = store.create("Подписка", ManagedProfileFactory.single(managedServers(one).single()), ProfileSource.Url).id
        sources.put(profile, SubscriptionSource("https://sub.example/list"))
        coreRefusesBrokenKeys = true
        feed = listOf(one, brokenKey("Bad"), two).joinToString("\n")

        val report = SubscriptionAutoRefresher(service, store, sources).refreshAll()

        assertEquals(SubscriptionAutoRefreshReport(1, 0), report)
        val json = store.read(profile).json
        assertFalse(json.contains("not-a-key"))
        assertTrue(json.contains("two.example"))
    }

    @Test
    fun `background refresh applies new servers without restarting the vpn`() = runBlocking {
        setUp()
        val profile = store.create("Подписка", ManagedProfileFactory.single(managedServers(one).single()), ProfileSource.Url)
        sources.put(profile.id, SubscriptionSource("https://sub.example/list"))
        vpn.connected = profile.id
        feed = "$one\n$two"

        val report = SubscriptionAutoRefresher(service, store, sources).refreshAll()

        assertEquals(SubscriptionAutoRefreshReport(updated = 1, skipped = 0), report)
        assertEquals(2, ConfigAnalyzer.selectorGroups(store.read(profile.id).json).single().outbounds.size)
        assertTrue(vpn.restarts.isEmpty())
    }

    @Test
    fun `background refresh waits for the chosen interval and does nothing when manual`() = runBlocking {
        setUp()
        val profile = store.create("Подписка", ManagedProfileFactory.single(managedServers(one).single()), ProfileSource.Url)
        sources.put(profile.id, SubscriptionSource("https://sub.example/list"))
        feed = "$one\n$two"
        val created = store.profiles.value.single { it.id == profile.id }.updatedAtEpochMillis
        val hour = 60L * 60 * 1000
        var clock = created + 5 * hour

        val refresher = SubscriptionAutoRefresher(service, store, sources, now = { clock })
        // Список свежее шести часов: подписку не трогаем.
        assertEquals(SubscriptionAutoRefreshReport(0, 0), refresher.refreshDue(6))
        assertEquals(1, ConfigAnalyzer.selectorGroups(store.read(profile.id).json).single().outbounds.size)
        // «Только вручную»: не трогаем никогда.
        clock = created + 100 * hour
        assertEquals(SubscriptionAutoRefreshReport(0, 0), refresher.refreshDue(0))
        // Срок вышел: обновляем.
        assertEquals(SubscriptionAutoRefreshReport(1, 0), refresher.refreshDue(6))
        assertEquals(2, ConfigAnalyzer.selectorGroups(store.read(profile.id).json).single().outbounds.size)
    }

    @Test
    fun `background refresh keeps the profile when the subscription answers garbage`() = runBlocking {
        setUp()
        val profile = store.create("Подписка", ManagedProfileFactory.single(managedServers(one).single()), ProfileSource.Url)
        sources.put(profile.id, SubscriptionSource("https://sub.example/list"))
        val before = store.read(profile.id).json
        feed = "<html>temporarily unavailable</html>"

        val report = SubscriptionAutoRefresher(service, store, sources).refreshAll()

        assertEquals(SubscriptionAutoRefreshReport(updated = 0, skipped = 1), report)
        assertEquals(before, store.read(profile.id).json)
    }

    @Test
    fun `refresh of a connected profile restarts the vpn only with consent`() = runBlocking {
        setUp()
        val profile = store.create("Подписка", ManagedProfileFactory.single(managedServers(one).single()), ProfileSource.Url)
        sources.put(profile.id, SubscriptionSource("https://sub.example/list"))
        vpn.connected = profile.id
        feed = "$one\n$two"
        controller.refreshSubscription(profile.id)
        awaitCondition { state.value.importPreview != null }
        assertTrue(checkNotNull(state.value.importPreview).activeRefresh)

        controller.confirmRefresh(restartConnected = true)
        awaitCondition { vpn.restarts.isNotEmpty() }

        assertEquals(listOf("Подписка обновлена пользователем"), vpn.restarts)
    }

    @Test
    fun `refresh without a stored url fails`() = runBlocking {
        setUp()

        controller.refreshSubscription("missing")
        awaitCondition { state.value.message != null }

        assertEquals("Для этого профиля не сохранён URL ручного обновления.", state.value.message)
        assertNotNull(state.value)
    }
}
