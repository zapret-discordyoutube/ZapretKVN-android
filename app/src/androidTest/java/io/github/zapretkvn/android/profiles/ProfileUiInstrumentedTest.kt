package io.github.zapretkvn.android.profiles

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.zapretkvn.android.MainActivity
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.config.ConfigAnalyzer
import io.github.zapretkvn.android.config.DnsMode
import io.github.zapretkvn.android.config.DnsOverride
import io.github.zapretkvn.android.hardening.TunMtuMode
import io.github.zapretkvn.android.ui.NetworkTransportSetting
import io.github.zapretkvn.android.updates.UpdateChannel
import io.github.zapretkvn.android.vpn.VpnConnectionState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProfileUiInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val container
        get() = (composeRule.activity.application as ZapretApplication).container

    @Before
    fun clearProfiles() = runBlocking {
        resetDiagnostics()
        container.profileStore.initialize()
        container.profileStore.profiles.value.forEach { container.profileStore.delete(it.id) }
        container.uiSettingsStore.setActiveProfile(null)
        container.uiSettingsStore.setHideServerAddresses(true)
        container.uiSettingsStore.setDnsMode(DnsMode.FromJson)
        container.uiSettingsStore.setDnsOverride(
            DnsOverride.DEFAULT_HOSTNAME,
            DnsOverride.DEFAULT_IPV4_ADDRESS,
        )
        container.uiSettingsStore.setDnsOverrideEnabled(true)
        container.uiSettingsStore.setUpdateChannel(UpdateChannel.Stable)
        container.uiSettingsStore.setVpnHidingBlockLocalEndpoints(true)
        container.uiSettingsStore.setVpnHidingNeutralSessionName(false)
        container.uiSettingsStore.setVpnHidingTunMtuMode(TunMtuMode.CoreDefault)
        resetNetworkAutomation()
        container.appSelectionStore.replaceAllowlist(setOf("com.android.settings"))
    }

    @After
    fun cleanProfiles() = runBlocking {
        resetDiagnostics()
        container.profileStore.profiles.value.forEach { container.profileStore.delete(it.id) }
        container.uiSettingsStore.setActiveProfile(null)
        container.uiSettingsStore.setHideServerAddresses(true)
        container.uiSettingsStore.setDnsMode(DnsMode.FromJson)
        container.uiSettingsStore.setDnsOverride(
            DnsOverride.DEFAULT_HOSTNAME,
            DnsOverride.DEFAULT_IPV4_ADDRESS,
        )
        container.uiSettingsStore.setDnsOverrideEnabled(true)
        container.uiSettingsStore.setUpdateChannel(UpdateChannel.Stable)
        container.uiSettingsStore.setVpnHidingBlockLocalEndpoints(true)
        container.uiSettingsStore.setVpnHidingNeutralSessionName(false)
        container.uiSettingsStore.setVpnHidingTunMtuMode(TunMtuMode.CoreDefault)
        resetNetworkAutomation()
    }

    @Test
    fun userImportsValidatesEditsSavesAndReopensProfile() {
        composeRule.runOnUiThread {
            val clipboard = composeRule.activity.getSystemService(ClipboardManager::class.java)
            clipboard.setPrimaryClip(ClipData.newPlainText("profile", VALID_DIRECT))
        }

        composeRule.onNode(hasText("Серверы") and hasClickAction()).performClick()
        composeRule.onNodeWithText("Буфер").performClick()
        composeRule.waitUntil(timeoutMillis = UI_TIMEOUT_MILLIS) {
            runCatching {
                composeRule.onNodeWithText("Предпросмотр импорта").fetchSemanticsNode()
            }.isSuccess
        }
        composeRule.onNodeWithText("Предпросмотр импорта").assertExists()
        composeRule.onNodeWithText("Новый профиль").performClick()
        composeRule.waitUntil(timeoutMillis = UI_TIMEOUT_MILLIS) {
            container.profileStore.profiles.value.isNotEmpty()
        }
        composeRule.onNodeWithText("Профиль готов").assertDoesNotExist()
        // Вкладка «Серверы»: под заголовком мелко имя активной подписки (owner 2026-12-19: подписки — своя вкладка).
        composeRule.onNodeWithText("Профиль из буфера").assertExists()
        composeRule.onNode(hasText("Подписки") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        // Вкладка «Подписки»: карточка с источником, меню ⋮ → «Исходный JSON».
        composeRule.onNodeWithText("Профиль из буфера").assertExists()
        composeRule.onNodeWithText("Буфер обмена", substring = true).assertExists()
        openRawJsonOf("Профиль из буфера")
        composeRule.onNodeWithText("Показать адреса и разрешить редактирование").performClick()
        // The JSON field is a plain Android EditText since 2026-12-17 (a big profile crashed the Compose field), not a semantics node.
        composeRule.waitUntil(timeoutMillis = UI_TIMEOUT_MILLIS) { jsonField() != null }
        composeRule.runOnUiThread { jsonField()!!.setText(UPDATED_DIRECT) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Validate").performClick()
        // Проверка выполняется асинхронно в ядре — ждём сообщение.
        composeRule.waitUntil(timeoutMillis = UI_TIMEOUT_MILLIS) {
            runCatching {
                composeRule.onNodeWithText("Конфигурация корректна.").fetchSemanticsNode()
            }.isSuccess
        }
        composeRule.onNodeWithText("Конфигурация корректна.").assertExists()
        composeRule.onNodeWithText("Сохранить").performClick()
        val profileId = container.profileStore.profiles.value.single().id
        composeRule.waitUntil(timeoutMillis = UI_TIMEOUT_MILLIS) {
            runBlocking { container.profileStore.read(profileId).json == UPDATED_DIRECT }
        }
        composeRule.onNodeWithContentDescription("Назад").performClick()

        // Стек навигации переживает пересоздание Activity: снова вкладка «Подписки».
        composeRule.activityRule.scenario.recreate()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Профиль из буфера").assertExists()
        openRawJsonOf("Профиль из буфера")
        composeRule.onNodeWithText("Показать адреса и разрешить редактирование").performClick()
        composeRule.waitUntil(timeoutMillis = UI_TIMEOUT_MILLIS) { jsonField() != null }
        // The editor shows the saved JSON pretty-printed: compare the content, not the spacing.
        composeRule.runOnIdle {
            assertEquals(
                org.json.JSONObject(UPDATED_DIRECT).toString(),
                org.json.JSONObject(jsonField()!!.text.toString()).toString(),
            )
        }
    }

    @Test
    fun userSwitchesServerInsideSubscriptionProfileWithoutEditingJson() {
        composeRule.runOnUiThread {
            val clipboard = composeRule.activity.getSystemService(ClipboardManager::class.java)
            clipboard.setPrimaryClip(ClipData.newPlainText("subscription", SUBSCRIPTION_LINKS))
        }

        composeRule.onNode(hasText("Серверы") and hasClickAction()).performClick()
        composeRule.onNodeWithText("Буфер").performClick()
        composeRule.waitUntil(timeoutMillis = UI_TIMEOUT_MILLIS) {
            runCatching {
                composeRule.onNodeWithText("Предпросмотр импорта").fetchSemanticsNode()
            }.isSuccess
        }
        composeRule.onNodeWithText("Один профиль-группа").performClick()
        composeRule.waitUntil(timeoutMillis = UI_TIMEOUT_MILLIS) {
            container.profileStore.profiles.value.isNotEmpty()
        }
        val profileId = container.profileStore.profiles.value.single().id

        // Вкладка «Серверы» сразу показывает список серверов активного профиля.
        composeRule.waitUntil(timeoutMillis = UI_TIMEOUT_MILLIS) {
            runCatching {
                composeRule.onNodeWithTag("profile-servers-sheet").fetchSemanticsNode()
            }.isSuccess
        }
        // Both servers of the subscription are rows of the list (the «2 сервера» line moved to «Подписки» on 2026-12-19).
        composeRule.onNodeWithText("first").assertExists()
        composeRule.onNodeWithText("second").performClick()
        composeRule.waitUntil(timeoutMillis = UI_TIMEOUT_MILLIS) {
            runBlocking {
                ConfigAnalyzer.selectorGroups(container.profileStore.read(profileId).json)
                    .single()
                    .default == "second"
            }
        }
    }

    @Test
    fun userSplitsSubscriptionIntoOneProfilePerServer() {
        composeRule.runOnUiThread {
            val clipboard = composeRule.activity.getSystemService(ClipboardManager::class.java)
            clipboard.setPrimaryClip(ClipData.newPlainText("subscription", SUBSCRIPTION_LINKS))
        }

        composeRule.onNode(hasText("Серверы") and hasClickAction()).performClick()
        composeRule.onNodeWithText("Буфер").performClick()
        composeRule.waitUntil(timeoutMillis = UI_TIMEOUT_MILLIS) {
            runCatching {
                composeRule.onNodeWithText("Предпросмотр импорта").fetchSemanticsNode()
            }.isSuccess
        }
        composeRule.onNodeWithTag("import-split-profiles").performClick()
        composeRule.waitUntil(timeoutMillis = UI_TIMEOUT_MILLIS) {
            container.profileStore.profiles.value.size == 2
        }

        assertEquals(
            listOf("first", "second"),
            container.profileStore.profiles.value.map(ProfileMetadata::name),
        )
        val singleServerProfiles = runBlocking {
            container.profileStore.profiles.value.all { profile ->
                ConfigAnalyzer.selectorGroups(container.profileStore.read(profile.id).json)
                    .single()
                    .outbounds
                    .size == 1
            }
        }
        assertTrue("Каждый профиль должен содержать ровно один сервер", singleServerProfiles)
        // Все профили — на вкладке «Подписки».
        composeRule.onNode(hasText("Подписки") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("profiles-list").performScrollToNode(hasText("first"))
        composeRule.onNodeWithText("first").assertExists()
        composeRule.onNodeWithTag("profiles-list").performScrollToNode(hasText("second"))
        composeRule.onNodeWithText("second").assertExists()
    }

    @Test
    fun settingsExposeAllFourDnsModesAndPersistSelection() {
        openSettingsPage("Сеть и DNS")
        val modes = listOf(
            "Автоматически",
            "DNS Android",
            "DNS узла через VPN",
            "Из JSON",
        )
        modes.forEach { label ->
            composeRule.onNodeWithTag("settings-page-dns").performScrollToNode(hasText(label))
            composeRule.onNodeWithText(label).assertExists()
        }

        composeRule.onNodeWithTag("settings-page-dns")
            .performScrollToNode(hasText("DNS узла через VPN"))
        composeRule.onNodeWithText("DNS узла через VPN").performClick()
        composeRule.waitUntil(UI_TIMEOUT_MILLIS) {
            runBlocking { container.uiSettingsStore.settings.first().dnsMode == DnsMode.Secure }
        }
        composeRule.onNodeWithText(
            "Перехватывается TCP/UDP 53; встроенный DoH, DoT и mDNS не перехватываются.",
        ).assertExists()

        composeRule.onNodeWithContentDescription("Назад").performClick()

        openSettingsPage("Обновления")
        composeRule.onNodeWithText("Beta").performClick()
        composeRule.waitUntil(UI_TIMEOUT_MILLIS) {
            runBlocking {
                container.uiSettingsStore.settings.first().updateChannel == UpdateChannel.Beta
            }
        }
        composeRule.onNodeWithContentDescription("Назад").performClick()

        openSettingsPage("Дополнительно", "Скрытие VPN")
        composeRule.onNodeWithText("Возможности rootless-режима").assertExists()
        composeRule.onNodeWithTag("vpn-hiding-session-name").performScrollTo().performClick()
        composeRule.waitUntil(UI_TIMEOUT_MILLIS) {
            runBlocking {
                container.uiSettingsStore.settings.first().vpnHiding.neutralSessionName
            }
        }
        composeRule.waitUntil(UI_TIMEOUT_MILLIS) {
            runCatching {
                composeRule.onNodeWithTag("vpn-hiding-mtu-CoreDefault").assertIsSelected()
            }.isSuccess
        }
        composeRule.onNodeWithTag("vpn-hiding-mtu-Normalize1500")
            .performScrollTo()
            .performClick()
        composeRule.waitUntil(UI_TIMEOUT_MILLIS) {
            runBlocking {
                container.uiSettingsStore.settings.first().vpnHiding.let { options ->
                    options.neutralSessionName &&
                        options.tunMtuMode == TunMtuMode.Normalize1500
                }
            }
        }
        val persisted = runBlocking { container.uiSettingsStore.settings.first().vpnHiding }
        assertTrue("VPN hiding options were not persisted: $persisted", persisted.neutralSessionName)
        assertEquals(TunMtuMode.Normalize1500, persisted.tunMtuMode)
    }

    @Test
    fun settingsConfigureAndPersistNetworkAutomation() {
        openSettingsPage("Автоматизация VPN")

        composeRule.onNodeWithTag("network-automation-enabled").performClick()
        composeRule.onNodeWithTag("network-automation-wifi").performScrollTo().performClick()
        composeRule.onNodeWithTag("trusted-wifi-add-manual").performScrollTo().performClick()
        composeRule.onNodeWithText("Имя сети (SSID)").performTextReplacement("Office Wi-Fi")
        composeRule.onNodeWithText("Добавить").performClick()

        composeRule.waitUntil(UI_TIMEOUT_MILLIS) {
            runBlocking {
                container.uiSettingsStore.settings.first().networkAutomation.let { automation ->
                    automation.enabled &&
                        !automation.useVpnOnWifi &&
                        "Office Wi-Fi" in automation.trustedWifiSsids
                }
            }
        }
        composeRule.onNodeWithText("Office Wi-Fi").assertExists()

        composeRule.activityRule.scenario.recreate()
        composeRule.waitForIdle()
        val persisted = runBlocking { container.uiSettingsStore.settings.first().networkAutomation }
        assertTrue(persisted.enabled)
        assertTrue(!persisted.useVpnOnWifi)
        assertTrue("Office Wi-Fi" in persisted.trustedWifiSsids)
    }

    @Test
    fun settingsEditDisableAndPersistDnsOverride() {
        runBlocking { container.uiSettingsStore.setDnsMode(DnsMode.Secure) }
        openSettingsPage("Сеть и DNS")
        // Переопределение спрятано под «Дополнительно» внутри страницы.
        composeRule.onNodeWithTag("settings-page-dns").performScrollToNode(hasText("Дополнительно"))
        composeRule.onNodeWithText("Дополнительно").performClick()
        composeRule.onNodeWithTag("settings-page-dns")
            .performScrollToNode(hasText("ntc.party → 130.255.77.28"))
        composeRule.onNodeWithText("ntc.party → 130.255.77.28").assertExists()
        composeRule.onNodeWithTag("dns-override-edit").performScrollTo().performClick()
        composeRule.waitUntil(UI_TIMEOUT_MILLIS) {
            composeRule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 2
        }
        composeRule.onAllNodes(hasSetTextAction())[0]
            .performTextReplacement("Example.TEST.")
        composeRule.onAllNodes(hasSetTextAction())[1]
            .performTextReplacement("203.0.113.8")
        composeRule.onNodeWithText("Сохранить").performClick()
        composeRule.waitUntil(UI_TIMEOUT_MILLIS) {
            runBlocking {
                container.uiSettingsStore.settings.first().dnsOverride.let {
                    it.hostname == "example.test" && it.ipv4Address == "203.0.113.8"
                }
            }
        }
        composeRule.onNodeWithContentDescription("DNS-переопределение включено").performClick()
        composeRule.waitUntil(UI_TIMEOUT_MILLIS) {
            runBlocking { !container.uiSettingsStore.settings.first().dnsOverride.enabled }
        }

        composeRule.activityRule.scenario.recreate()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings-page-dns")
            .performScrollToNode(hasText("example.test → 203.0.113.8"))
        composeRule.onNodeWithText("example.test → 203.0.113.8").assertExists()
    }

    @Test
    fun aboutUsOpensFromTheBottomOfHomeWithBotChannelsAndResources() {
        // Owner 2026-12-19: «О нас» left the bottom bar for a tile at the end of Home.
        composeRule.onAllNodes(hasText("О нас") and hasClickAction()).fetchSemanticsNodes().let { nodes ->
            assertEquals("only the Home tile opens «О нас»", 1, nodes.size)
        }
        // Scroll to the version line below the tile: scrolled only to the tile itself, it sat under the bottom bar and the tap hit the bar.
        composeRule.onNodeWithTag("home-list").performScrollToNode(hasText("Версия приложения", substring = true))
        composeRule.onNodeWithTag("home-about-us").performClick()
        composeRule.onNodeWithTag("about-us-screen").assertExists()
        composeRule.onNodeWithText("Zapret VPN bot").assertExists()
        composeRule.onNodeWithText("Zapret KVN").assertExists()
        composeRule.onNodeWithText("Zapret VPN").assertExists()
        composeRule.onNodeWithText("VPN Discord YouTube").assertExists()
        composeRule.onNodeWithTag("about-us-screen").performScrollToNode(hasText("Zastogram"))
        composeRule.onNodeWithTag("about-us-screen").performScrollToNode(hasText("Вики"))
        composeRule.onNodeWithTag("about-us-screen").performScrollToNode(hasText("Ещё один резервный список"))
        // «О нас» is a screen over the tabs: «Назад» returns to Home with the bottom bar.
        composeRule.onNodeWithContentDescription("Назад").performClick()
        composeRule.onNodeWithTag("home-list").assertExists()
        // Страница «Сообщество» из настроек переехала сюда и больше не открывается оттуда.
        composeRule.onNode(hasText("Настройки") and hasClickAction()).performClick()
        composeRule.onNodeWithTag("settings-list").assertExists()
        composeRule.onNodeWithText("Сообщество").assertDoesNotExist()
    }

    @Test
    fun settingsSubpagesHaveBackNavigation() {

        composeRule.runOnUiThread {
            val token = container.vpnController.nextGeneration()
            container.vpnController.publish(
                token,
                VpnConnectionState.Error("DNS через VPN заблокирован token=visible-secret"),
            )
            container.vpnController.publishCoreDiagnosticLog(token, 3, "token=visible-secret")
        }
        openSettingsPage("Дополнительно", "Диагностика")
        composeRule.onNodeWithText("Текущее состояние").assertExists()
        composeRule.onNodeWithText("DNS-200 · DNS через VPN").assertExists()
        composeRule.onNodeWithText("DNS через VPN заблокирован token=•••").assertExists()
        composeRule.onNodeWithText("visible-secret", substring = true).assertDoesNotExist()
        composeRule.waitUntil(UI_TIMEOUT_MILLIS) {
            container.vpnController.diagnosticsVisible.value
        }
        composeRule.onNodeWithTag("diagnostics-screen")
            .performScrollToNode(hasTestTag("diagnostic-logs-toggle"))
        composeRule.onNodeWithTag("diagnostic-logs-toggle").performClick()
        composeRule.onNodeWithText("Скрыть", substring = true).assertExists()
        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitUntil(UI_TIMEOUT_MILLIS) {
            !container.vpnController.diagnosticsVisible.value
        }
        // Назад из диагностики ведёт на «Дополнительно», а оттуда — в список настроек.
        composeRule.onNodeWithText("Скрытие VPN").assertExists()
        composeRule.onNodeWithContentDescription("Назад").performClick()

        openSettingsPage("О приложении")
        composeRule.onNodeWithText("Ядро").assertExists()
        composeRule.onNodeWithText("Известные ограничения MVP").performClick()
        composeRule.onNodeWithText("Clash YAML", substring = true).assertExists()
    }

    /** Открывает страницы настроек по цепочке названий, начиная со списка вкладки «Настройки». */
    private fun openSettingsPage(first: String, vararg next: String) {
        composeRule.onNode(hasText("Настройки") and hasClickAction()).performClick()
        composeRule.onNodeWithTag("settings-list").performScrollToNode(hasText(first))
        // Строка может оказаться под нижней панелью: нажимаем семантическим действием.
        composeRule.onNodeWithText(first).performSemanticsAction(SemanticsActions.OnClick)
        next.forEach { title ->
            composeRule.onNodeWithText(title).performClick()
        }
    }

    /** The editor's JSON field (an Android EditText found by its accessibility description), or null while it is not shown. */
    private fun jsonField(): android.widget.EditText? {
        var found: android.widget.EditText? = null
        composeRule.runOnUiThread {
            val views = ArrayList<android.view.View>()
            composeRule.activity.window.decorView.findViewsWithText(views, io.github.zapretkvn.android.ui.JsonEditText.DESCRIPTION, android.view.View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
            found = views.filterIsInstance<android.widget.EditText>().firstOrNull()
        }
        return found
    }

    /** Меню ⋮ карточки профиля → «Исходный JSON». */
    private fun openRawJsonOf(profileName: String) {
        composeRule.onNodeWithContentDescription("Действия с профилем $profileName").performClick()
        composeRule.onNodeWithText("Исходный JSON").performClick()
    }

    private fun resetDiagnostics() {
        container.vpnController.setDiagnosticsVisible(false)
        val token = container.vpnController.nextGeneration()
        container.vpnController.publish(token, VpnConnectionState.Starting("", "Сброс теста"))
        container.vpnController.publish(token, VpnConnectionState.Stopped)
    }

    private suspend fun resetNetworkAutomation() {
        val trusted = container.uiSettingsStore.settings.first()
            .networkAutomation
            .trustedWifiSsids
        trusted.forEach { container.uiSettingsStore.removeTrustedWifi(it) }
        container.uiSettingsStore.setUseVpnOnNetwork(NetworkTransportSetting.Wifi, true)
        container.uiSettingsStore.setUseVpnOnNetwork(NetworkTransportSetting.Cellular, true)
        container.uiSettingsStore.setUseVpnOnNetwork(NetworkTransportSetting.Ethernet, true)
        container.uiSettingsStore.setUseVpnOnNetwork(NetworkTransportSetting.Other, true)
        container.uiSettingsStore.setPauseOnTrustedWifi(true)
        container.uiSettingsStore.setNetworkAutomationEnabled(false)
    }

    private companion object {
        const val UI_TIMEOUT_MILLIS = 120_000L
        const val VALID_DIRECT =
            """{"outbounds":[{"type":"direct","tag":"direct"}],"route":{"final":"direct"}}"""
        const val UPDATED_DIRECT =
            """{"outbounds":[{"type":"direct","tag":"edited"}],"route":{"final":"edited"}}"""
        val SUBSCRIPTION_LINKS = listOf(
            "vless://11111111-1111-4111-8111-111111111111@one.example:443" +
                "?security=tls&sni=one.example#first",
            "vless://22222222-2222-4222-8222-222222222222@two.example:8443" +
                "?security=tls&sni=two.example#second",
        ).joinToString("\n")
    }
}
