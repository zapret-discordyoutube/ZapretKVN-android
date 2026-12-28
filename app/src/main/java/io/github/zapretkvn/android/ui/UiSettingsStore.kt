package io.github.zapretkvn.android.ui

import io.github.zapretkvn.android.slots.SlotPins
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.github.zapretkvn.android.BuildConfig
import io.github.zapretkvn.android.config.DnsMode
import io.github.zapretkvn.android.config.DnsOverride
import io.github.zapretkvn.android.hardening.TunMtuMode
import io.github.zapretkvn.android.hardening.VpnHidingOptions
import io.github.zapretkvn.android.network.NetworkAutomationSettings
import io.github.zapretkvn.android.network.TrustedWifiName
import io.github.zapretkvn.android.network.probes.services.ServiceId
import io.github.zapretkvn.android.network.probes.services.ServiceSelection
import io.github.zapretkvn.android.updates.UpdateChannel
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.uiSettingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "ui_settings",
)

class UiSettingsStore(
    context: Context,
    private val buildDefaultUpdateChannel: UpdateChannel =
        UpdateChannel.valueOf(BuildConfig.DEFAULT_UPDATE_CHANNEL),
    private val updateChannelBuildId: String =
        "${BuildConfig.VERSION_CODE}:${BuildConfig.VERSION_NAME}",
) {
    private val dataStore = context.applicationContext.uiSettingsDataStore

    val settings: Flow<UiSettings> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { preferences ->
            UiSettings(
                themeMode = preferences[THEME_MODE]
                    ?.let { stored -> ThemeMode.entries.firstOrNull { it.name == stored } }
                    ?: ThemeMode.System,
                activeProfileId = preferences[ACTIVE_PROFILE_ID],
                rawEditorLineWrap = preferences[RAW_EDITOR_LINE_WRAP] ?: false,
                dynamicColor = preferences[DYNAMIC_COLOR] ?: false,
                hideServerAddresses = preferences[HIDE_SERVER_ADDRESSES] ?: true,
                dnsMode = preferences[DNS_MODE]
                    ?.let { stored -> DnsMode.entries.firstOrNull { it.name == stored } }
                    ?: DnsMode.FromJson,
                proxyIpv4Only = preferences[PROXY_IPV4_ONLY] ?: true,
                // Never chosen: a person who had turned the old «Только IPv4» off keeps IPv4 and IPv6, everyone else gets «Авто».
                appsFamily = preferences[APPS_FAMILY]?.takeIf { it in APPS_FAMILIES }
                    ?: if (preferences[PROXY_IPV4_ONLY] == false) "dual" else "auto",
                serverIpv6First = preferences[SERVER_IPV6_FIRST] ?: true,
                warpEntryHop = preferences[WARP_ENTRY_HOP] ?: false,
                blockQuic = preferences[BLOCK_QUIC] ?: true,
                resetStalledFlows = preferences[RESET_STALLED_FLOWS] ?: true,
                youtubeSwitch = preferences[YOUTUBE_SWITCH] ?: false,
                returnToPick = preferences[RETURN_TO_PICK] ?: true,
                holdTraffic = preferences[HOLD_TRAFFIC] ?: true,
                serviceSlots = preferences[SERVICE_SLOTS] ?: false,
                slotPins = io.github.zapretkvn.android.slots.ServiceModes.migratePins(SlotPins.decode(preferences[SLOT_PINS])),
                serviceModes = preferences[SERVICE_MODES],
                slotCountries = SlotPins.decode(preferences[SLOT_COUNTRIES]),
                ownApps = SlotPins.decode(preferences[OWN_APPS]),
                lanShare = preferences[LAN_SHARE] ?: false,
                lanSharePort = preferences[LAN_SHARE_PORT] ?: 10808,
                lanShareUser = preferences[LAN_SHARE_USER] ?: "",
                lanSharePassword = preferences[LAN_SHARE_PASSWORD] ?: "",
                lanShareOpen = preferences[LAN_SHARE_OPEN] ?: false,
                allowDeviceControl = preferences[ALLOW_DEVICE_CONTROL] ?: true,
                deviceLinkAlways = preferences[DEVICE_LINK_ALWAYS] ?: false,
                tailscale = preferences[TAILSCALE] ?: false,
                tailscaleHomeDomain = preferences[TAILSCALE_HOME_DOMAIN].orEmpty(),
                tailscaleHomeDns = preferences[TAILSCALE_HOME_DNS].orEmpty(),
                tailscaleReset = preferences[TAILSCALE_RESET] ?: false,
                tailscaleLoggedIn = preferences[TAILSCALE_LOGGED_IN] ?: false,
                dnsOverride = DnsOverride(
                    enabled = preferences[DNS_OVERRIDE_ENABLED] ?: true,
                    hostname = preferences[DNS_OVERRIDE_HOSTNAME] ?: DnsOverride.DEFAULT_HOSTNAME,
                    ipv4Address = preferences[DNS_OVERRIDE_IPV4] ?: DnsOverride.DEFAULT_IPV4_ADDRESS,
                ),
                updateChannel = resolveUpdateChannel(
                    storedChannel = preferences[UPDATE_CHANNEL],
                    selectedForBuildId = preferences[UPDATE_CHANNEL_BUILD_ID],
                    currentBuildId = updateChannelBuildId,
                    buildDefault = buildDefaultUpdateChannel,
                ),
                vpnHiding = VpnHidingOptions(
                    blockLocalEndpoints = preferences[VPN_HIDING_BLOCK_LOCAL_ENDPOINTS] ?: true,
                    neutralSessionName = preferences[VPN_HIDING_NEUTRAL_SESSION_NAME] ?: false,
                    tunMtuMode = preferences[VPN_HIDING_TUN_MTU_MODE]
                        ?.let { stored -> TunMtuMode.entries.firstOrNull { it.name == stored } }
                        ?: TunMtuMode.Normalize1500,
                ),
                networkAutomation = NetworkAutomationSettings(
                    enabled = preferences[NETWORK_AUTOMATION_ENABLED] ?: false,
                    useVpnOnWifi = preferences[NETWORK_AUTOMATION_WIFI] ?: true,
                    useVpnOnCellular = preferences[NETWORK_AUTOMATION_CELLULAR] ?: true,
                    useVpnOnEthernet = preferences[NETWORK_AUTOMATION_ETHERNET] ?: true,
                    useVpnOnOther = preferences[NETWORK_AUTOMATION_OTHER] ?: true,
                    pauseOnTrustedWifi = preferences[NETWORK_AUTOMATION_TRUSTED_WIFI] ?: true,
                    trustedWifiSsids = preferences[NETWORK_AUTOMATION_TRUSTED_SSIDS]
                        .orEmpty()
                        .mapNotNull(TrustedWifiName::normalize)
                        .take(TrustedWifiName.MAX_NETWORKS)
                        .toSet(),
                ),
                slowServerSwitch = preferences[SLOW_SERVER_SWITCH] ?: true,
                connectOnLaunch = preferences[CONNECT_ON_LAUNCH] ?: false,
                externalControl = ExternalControlSettings(
                    enabled = preferences[EXTERNAL_CONTROL_ENABLED] ?: false,
                    token = preferences[EXTERNAL_CONTROL_TOKEN].orEmpty(),
                ),
                // Нет записи — набор по умолчанию, миграция не нужна.
                serviceChecks = ServiceSelection.parse(preferences[SERVICE_CHECKS]),
                favoriteServers = preferences[FAVORITE_SERVERS].orEmpty(),
                subscriptionAutoUpdateHours = SubscriptionAutoUpdate.normalize(preferences[SUBSCRIPTION_AUTO_UPDATE_HOURS]),
                serverSort = preferences[SERVER_SORT] ?: "Subscription",
                serverGrouping = preferences[SERVER_GROUPING] ?: "auto",
                compactServerRows = preferences[COMPACT_SERVER_ROWS] ?: false,
            )
        }

    suspend fun setThemeMode(mode: ThemeMode) {
        dataStore.edit { it[THEME_MODE] = mode.name }
    }

    suspend fun setDynamicColor(enabled: Boolean) {
        dataStore.edit { it[DYNAMIC_COLOR] = enabled }
    }

    suspend fun setActiveProfile(id: String?) {
        dataStore.edit { preferences ->
            if (id == null) preferences.remove(ACTIVE_PROFILE_ID)
            else preferences[ACTIVE_PROFILE_ID] = id
        }
    }

    /**
     * The way back home (owner 2026-12-17): the computer profile the app left by itself when the phone left the home network
     * («id|address»), and the last ordinary profile the person connected (where the app goes when the computer is out of reach).
     */
    suspend fun homeLanState(): Pair<String?, String?> =
        dataStore.data.first().let { it[HOME_LAN_PROFILE] to it[LAST_ORDINARY_PROFILE] }

    suspend fun setHomeLanProfile(value: String?) {
        dataStore.edit { preferences ->
            if (value == null) preferences.remove(HOME_LAN_PROFILE) else preferences[HOME_LAN_PROFILE] = value
        }
    }

    suspend fun setLastOrdinaryProfile(id: String) {
        dataStore.edit { it[LAST_ORDINARY_PROFILE] = id }
    }

    suspend fun setRawEditorLineWrap(enabled: Boolean) {
        dataStore.edit { it[RAW_EDITOR_LINE_WRAP] = enabled }
    }

    suspend fun setSubscriptionAutoUpdateHours(hours: Int) {
        dataStore.edit { it[SUBSCRIPTION_AUTO_UPDATE_HOURS] = SubscriptionAutoUpdate.normalize(hours) }
    }

    suspend fun setServerSort(name: String) {
        dataStore.edit { it[SERVER_SORT] = name }
    }

    suspend fun setServerGrouping(mode: String) {
        dataStore.edit { it[SERVER_GROUPING] = mode }
    }

    suspend fun setCompactServerRows(enabled: Boolean) {
        dataStore.edit { it[COMPACT_SERVER_ROWS] = enabled }
    }

    suspend fun setFavoriteServer(profileId: String, tag: String, favorite: Boolean) {
        dataStore.edit { preferences ->
            preferences[FAVORITE_SERVERS] =
                FavoriteServers.toggle(preferences[FAVORITE_SERVERS].orEmpty(), profileId, tag, favorite)
        }
    }

    /** The servers of a profile got new names (old tag → new tag): the stars and the servers fixed for services follow them in one write. */
    suspend fun renameServers(profileId: String, names: Map<String, String>) {
        dataStore.edit { preferences ->
            val stars = preferences[FAVORITE_SERVERS].orEmpty()
            val newStars = FavoriteServers.renamed(stars, profileId, names)
            if (newStars != stars) preferences[FAVORITE_SERVERS] = newStars
            val pins = SlotPins.decode(preferences[SLOT_PINS])
            val newPins = SlotPins.renamed(pins, profileId, names, active = preferences[ACTIVE_PROFILE_ID] == profileId)
            if (newPins != pins) preferences[SLOT_PINS] = SlotPins.encode(newPins)
        }
    }

    suspend fun retainFavoriteProfiles(profileIds: Set<String>) {
        dataStore.edit { preferences ->
            val current = preferences[FAVORITE_SERVERS] ?: return@edit
            val kept = FavoriteServers.retainProfiles(current, profileIds)
            if (kept.size != current.size) preferences[FAVORITE_SERVERS] = kept
        }
    }

    suspend fun setHideServerAddresses(enabled: Boolean) {
        dataStore.edit { it[HIDE_SERVER_ADDRESSES] = enabled }
    }

    suspend fun setDnsMode(mode: DnsMode) {
        dataStore.edit { it[DNS_MODE] = mode.name }
    }

    suspend fun setProxyIpv4Only(enabled: Boolean) {
        dataStore.edit { it[PROXY_IPV4_ONLY] = enabled }
    }

    suspend fun setAppsFamily(family: String) {
        if (family !in APPS_FAMILIES) return
        dataStore.edit { it[APPS_FAMILY] = family }
    }

    suspend fun setServerIpv6First(enabled: Boolean) {
        dataStore.edit { it[SERVER_IPV6_FIRST] = enabled }
    }

    suspend fun setWarpEntryHop(enabled: Boolean) {
        dataStore.edit { it[WARP_ENTRY_HOP] = enabled }
    }

    suspend fun setBlockQuic(enabled: Boolean) {
        dataStore.edit { it[BLOCK_QUIC] = enabled }
    }

    suspend fun setResetStalledFlows(enabled: Boolean) {
        dataStore.edit { it[RESET_STALLED_FLOWS] = enabled }
    }

    suspend fun setYoutubeSwitch(enabled: Boolean) {
        dataStore.edit { it[YOUTUBE_SWITCH] = enabled }
    }

    suspend fun setHoldTraffic(enabled: Boolean) {
        dataStore.edit { it[HOLD_TRAFFIC] = enabled }
    }

    suspend fun setReturnToPick(enabled: Boolean) {
        dataStore.edit { it[RETURN_TO_PICK] = enabled }
    }

    /** Закрепляет сервер за слотом ([tag] = null: слот снова выбирает сам). Чтение и запись одной транзакцией. */
    suspend fun setSlotPin(slotId: String, tag: String?) {
        dataStore.edit { preferences ->
            preferences[SLOT_PINS] = SlotPins.encode(SlotPins.with(SlotPins.decode(preferences[SLOT_PINS]), slotId, tag))
        }
    }

    /** One service's mode on the «Сервисы» tab (the first write carries the migrated modes of the old switch along). */
    suspend fun setServiceMode(serviceId: String, mode: io.github.zapretkvn.android.slots.ServiceMode) {
        dataStore.edit { preferences ->
            val now = io.github.zapretkvn.android.slots.ServiceModes.decode(preferences[SERVICE_MODES], preferences[SERVICE_SLOTS] ?: false).toMutableMap()
            if (mode == io.github.zapretkvn.android.slots.ServiceMode.Off) now.remove(serviceId) else now[serviceId] = mode
            preferences[SERVICE_MODES] = io.github.zapretkvn.android.slots.ServiceModes.encode(now)
            preferences[SLOT_PINS] = SlotPins.encode(io.github.zapretkvn.android.slots.ServiceModes.migratePins(SlotPins.decode(preferences[SLOT_PINS])))
        }
    }

    /** An app of the person becomes a service on a server of its own; its pin and country of an earlier time are found again. */
    suspend fun addOwnApp(packageName: String, title: String) {
        dataStore.edit { it[OWN_APPS] = SlotPins.encode(SlotPins.decode(it[OWN_APPS]) + (packageName to title.ifBlank { packageName })) }
        setServiceMode(io.github.zapretkvn.android.slots.OwnApps.idOf(packageName), io.github.zapretkvn.android.slots.ServiceMode.Own)
    }

    suspend fun removeOwnApp(packageName: String) {
        setServiceMode(io.github.zapretkvn.android.slots.OwnApps.idOf(packageName), io.github.zapretkvn.android.slots.ServiceMode.Off)
        dataStore.edit { it[OWN_APPS] = SlotPins.encode(SlotPins.decode(it[OWN_APPS]) - packageName) }
    }

    /** The country of a service's own server (a flag), or null for any country. */
    suspend fun setSlotCountry(serviceId: String, flag: String?) {
        dataStore.edit { preferences -> preferences[SLOT_COUNTRIES] = SlotPins.encode(SlotPins.with(SlotPins.decode(preferences[SLOT_COUNTRIES]), serviceId, flag)) }
    }

    /** Turning the LAN share on makes its login the first time (and [renewLanShareLogin] on request): a random user and password. */
    suspend fun setLanShare(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[LAN_SHARE] = enabled
            if (enabled && preferences[LAN_SHARE_PASSWORD].isNullOrEmpty()) { preferences[LAN_SHARE_USER] = randomWord(8); preferences[LAN_SHARE_PASSWORD] = randomWord(16) }
        }
    }

    suspend fun setAllowDeviceControl(enabled: Boolean) {
        dataStore.edit { it[ALLOW_DEVICE_CONTROL] = enabled }
    }

    suspend fun setDeviceLinkAlways(enabled: Boolean) {
        dataStore.edit { it[DEVICE_LINK_ALWAYS] = enabled }
    }

    suspend fun setTailscale(enabled: Boolean) {
        dataStore.edit { it[TAILSCALE] = enabled }
    }

    /** The name server of the home network behind the tailnet; two empty words remove it. */
    suspend fun setTailscaleHomeNames(domain: String, dns: String) {
        dataStore.edit { it[TAILSCALE_HOME_DOMAIN] = domain; it[TAILSCALE_HOME_DNS] = dns }
    }

    /** The next start deletes the files of the login; [keepOn]: Tailscale stays on and asks to log in again. */
    suspend fun resetTailscale(keepOn: Boolean) {
        dataStore.edit { it[TAILSCALE_RESET] = true; it[TAILSCALE] = keepOn; it[TAILSCALE_LOGGED_IN] = false }
    }

    suspend fun tailscaleResetDone() {
        dataStore.edit { it.remove(TAILSCALE_RESET) }
    }

    suspend fun setTailscaleLoggedIn(value: Boolean) {
        dataStore.edit { it[TAILSCALE_LOGGED_IN] = value }
    }

    suspend fun setLanShareOpen(enabled: Boolean) {
        dataStore.edit { it[LAN_SHARE_OPEN] = enabled }
    }

    suspend fun renewLanShareLogin() {
        dataStore.edit { preferences -> preferences[LAN_SHARE_USER] = randomWord(8); preferences[LAN_SHARE_PASSWORD] = randomWord(16) }
    }

    suspend fun setLanSharePort(port: Int) {
        if (port in 1024..65535) dataStore.edit { it[LAN_SHARE_PORT] = port }
    }

    private fun randomWord(length: Int): String {
        val alphabet = "abcdefghijkmnpqrstuvwxyz23456789"; val random = java.security.SecureRandom()
        return (1..length).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
    }

    suspend fun setServiceSlots(enabled: Boolean) {
        dataStore.edit { it[SERVICE_SLOTS] = enabled }
    }

    suspend fun setDnsOverrideEnabled(enabled: Boolean) {
        dataStore.edit { it[DNS_OVERRIDE_ENABLED] = enabled }
    }

    suspend fun setDnsOverride(hostname: String, ipv4Address: String) {
        val normalized = requireNotNull(DnsOverride.normalizedOrNull(hostname, ipv4Address)) {
            "Invalid DNS override"
        }
        dataStore.edit {
            it[DNS_OVERRIDE_HOSTNAME] = normalized.hostname
            it[DNS_OVERRIDE_IPV4] = normalized.ipv4Address
        }
    }

    suspend fun setUpdateChannel(channel: UpdateChannel) {
        dataStore.edit {
            it[UPDATE_CHANNEL] = channel.name
            it[UPDATE_CHANNEL_BUILD_ID] = updateChannelBuildId
        }
    }

    suspend fun setVpnHidingBlockLocalEndpoints(enabled: Boolean) {
        dataStore.edit { it[VPN_HIDING_BLOCK_LOCAL_ENDPOINTS] = enabled }
    }

    suspend fun setVpnHidingNeutralSessionName(enabled: Boolean) {
        dataStore.edit { it[VPN_HIDING_NEUTRAL_SESSION_NAME] = enabled }
    }

    suspend fun setVpnHidingTunMtuMode(mode: TunMtuMode) {
        dataStore.edit { it[VPN_HIDING_TUN_MTU_MODE] = mode.name }
    }

    suspend fun setNetworkAutomationEnabled(enabled: Boolean) {
        dataStore.edit { it[NETWORK_AUTOMATION_ENABLED] = enabled }
    }

    suspend fun setUseVpnOnNetwork(transport: NetworkTransportSetting, enabled: Boolean) {
        dataStore.edit {
            it[when (transport) {
                NetworkTransportSetting.Wifi -> NETWORK_AUTOMATION_WIFI
                NetworkTransportSetting.Cellular -> NETWORK_AUTOMATION_CELLULAR
                NetworkTransportSetting.Ethernet -> NETWORK_AUTOMATION_ETHERNET
                NetworkTransportSetting.Other -> NETWORK_AUTOMATION_OTHER
            }] = enabled
        }
    }

    suspend fun setConnectOnLaunch(enabled: Boolean) {
        dataStore.edit { it[CONNECT_ON_LAUNCH] = enabled }
    }

    /** Включить внешнее управление; секрет создаётся при первом включении и дальше хранится. */
    suspend fun setExternalControlEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[EXTERNAL_CONTROL_ENABLED] = enabled
            if (enabled && preferences[EXTERNAL_CONTROL_TOKEN].isNullOrEmpty()) {
                preferences[EXTERNAL_CONTROL_TOKEN] = ExternalControl.newToken()
            }
        }
    }

    /** Новый секрет: прежний сразу перестаёт приниматься. */
    suspend fun regenerateExternalControlToken() {
        dataStore.edit { it[EXTERNAL_CONTROL_TOKEN] = ExternalControl.newToken() }
    }

    suspend fun setSlowServerSwitch(enabled: Boolean) {
        dataStore.edit { it[SLOW_SERVER_SWITCH] = enabled }
    }

    /** Включить или выключить сервис в карточке «Доступность сервисов»; последний выключить нельзя. */
    suspend fun setServiceCheck(id: ServiceId, enabled: Boolean) {
        dataStore.edit { preferences ->
            val current = ServiceSelection.parse(preferences[SERVICE_CHECKS])
            preferences[SERVICE_CHECKS] = ServiceSelection.tokens(ServiceSelection.toggle(current, id, enabled))
        }
    }

    suspend fun setPauseOnTrustedWifi(enabled: Boolean) {
        dataStore.edit { it[NETWORK_AUTOMATION_TRUSTED_WIFI] = enabled }
    }

    suspend fun addTrustedWifi(rawSsid: String) {
        val ssid = requireNotNull(TrustedWifiName.normalize(rawSsid)) {
            "Имя Wi-Fi пустое или длиннее допустимого Android SSID."
        }
        dataStore.edit { preferences ->
            val current = preferences[NETWORK_AUTOMATION_TRUSTED_SSIDS].orEmpty()
                .mapNotNull(TrustedWifiName::normalize)
                .toSet()
            require(ssid in current || current.size < TrustedWifiName.MAX_NETWORKS) {
                "Можно сохранить не более ${TrustedWifiName.MAX_NETWORKS} доверенных Wi-Fi."
            }
            preferences[NETWORK_AUTOMATION_TRUSTED_SSIDS] = current + ssid
        }
    }

    suspend fun removeTrustedWifi(ssid: String) {
        val normalized = TrustedWifiName.normalize(ssid) ?: return
        dataStore.edit { preferences ->
            preferences[NETWORK_AUTOMATION_TRUSTED_SSIDS] =
                preferences[NETWORK_AUTOMATION_TRUSTED_SSIDS].orEmpty() - normalized
        }
    }

    /**
     * Постоянный идентификатор этой установки для панелей, считающих устройства
     * по `X-HWID`. Создаётся при первом обращении и дальше не меняется: ротация
     * выглядела бы для провайдера новым устройством при каждом обновлении.
     */
    suspend fun subscriptionDeviceId(): String {
        dataStore.data.first()[SUBSCRIPTION_DEVICE_ID]?.takeIf(String::isNotBlank)?.let { return it }
        val generated = UUID.randomUUID().toString().uppercase()
        var resolved = generated
        dataStore.edit { preferences ->
            val stored = preferences[SUBSCRIPTION_DEVICE_ID]
            if (stored.isNullOrBlank()) preferences[SUBSCRIPTION_DEVICE_ID] = generated
            else resolved = stored
        }
        return resolved
    }

    private companion object {
        val HOME_LAN_PROFILE = stringPreferencesKey("home_lan_profile")
        val LAST_ORDINARY_PROFILE = stringPreferencesKey("last_ordinary_profile")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val SERVER_SORT = stringPreferencesKey("server_sort")
        val SERVER_GROUPING = stringPreferencesKey("server_grouping")
        val COMPACT_SERVER_ROWS = booleanPreferencesKey("compact_server_rows")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val ACTIVE_PROFILE_ID = stringPreferencesKey("active_profile_id")
        val RAW_EDITOR_LINE_WRAP = booleanPreferencesKey("raw_editor_line_wrap")
        val HIDE_SERVER_ADDRESSES = booleanPreferencesKey("hide_server_addresses")
        val DNS_MODE = stringPreferencesKey("dns_mode")
        val PROXY_IPV4_ONLY = booleanPreferencesKey("proxy_ipv4_only")
        val APPS_FAMILY = stringPreferencesKey("apps_family")
        val APPS_FAMILIES = setOf("auto", "v4", "dual")
        val SERVER_IPV6_FIRST = booleanPreferencesKey("server_ipv6_first")
        val WARP_ENTRY_HOP = booleanPreferencesKey("warp_entry_hop")
        val BLOCK_QUIC = booleanPreferencesKey("block_quic")
        val RESET_STALLED_FLOWS = booleanPreferencesKey("reset_stalled_flows")
        val YOUTUBE_SWITCH = booleanPreferencesKey("youtube_switch")
        val RETURN_TO_PICK = booleanPreferencesKey("return_to_pick")
        val HOLD_TRAFFIC = booleanPreferencesKey("hold_traffic")
        val SERVICE_SLOTS = booleanPreferencesKey("service_slots")
        val SERVICE_MODES = stringPreferencesKey("service_modes")
        val SLOT_COUNTRIES = stringPreferencesKey("slot_countries")
        val OWN_APPS = stringPreferencesKey("own_apps")
        val LAN_SHARE = booleanPreferencesKey("lan_share")
        val LAN_SHARE_PORT = intPreferencesKey("lan_share_port")
        val LAN_SHARE_USER = stringPreferencesKey("lan_share_user")
        val LAN_SHARE_PASSWORD = stringPreferencesKey("lan_share_password")
        val LAN_SHARE_OPEN = booleanPreferencesKey("lan_share_open")
        val ALLOW_DEVICE_CONTROL = booleanPreferencesKey("allow_device_control")
        val DEVICE_LINK_ALWAYS = booleanPreferencesKey("device_link_always")
        val TAILSCALE = booleanPreferencesKey("tailscale")
        val TAILSCALE_HOME_DOMAIN = stringPreferencesKey("tailscale_home_domain")
        val TAILSCALE_HOME_DNS = stringPreferencesKey("tailscale_home_dns")
        val TAILSCALE_RESET = booleanPreferencesKey("tailscale_reset")
        val TAILSCALE_LOGGED_IN = booleanPreferencesKey("tailscale_logged_in")
        val SLOT_PINS = stringPreferencesKey("slot_pins")
        val DNS_OVERRIDE_ENABLED = booleanPreferencesKey("dns_override_enabled")
        val DNS_OVERRIDE_HOSTNAME = stringPreferencesKey("dns_override_hostname")
        val DNS_OVERRIDE_IPV4 = stringPreferencesKey("dns_override_ipv4")
        val UPDATE_CHANNEL = stringPreferencesKey("update_channel")
        val UPDATE_CHANNEL_BUILD_ID = stringPreferencesKey("update_channel_build_id")
        val VPN_HIDING_BLOCK_LOCAL_ENDPOINTS =
            booleanPreferencesKey("vpn_hiding_block_local_endpoints")
        val VPN_HIDING_NEUTRAL_SESSION_NAME =
            booleanPreferencesKey("vpn_hiding_neutral_session_name")
        val VPN_HIDING_TUN_MTU_MODE = stringPreferencesKey("vpn_hiding_tun_mtu_mode")
        val NETWORK_AUTOMATION_ENABLED = booleanPreferencesKey("network_automation_enabled")
        val NETWORK_AUTOMATION_WIFI = booleanPreferencesKey("network_automation_wifi")
        val NETWORK_AUTOMATION_CELLULAR = booleanPreferencesKey("network_automation_cellular")
        val NETWORK_AUTOMATION_ETHERNET = booleanPreferencesKey("network_automation_ethernet")
        val NETWORK_AUTOMATION_OTHER = booleanPreferencesKey("network_automation_other")
        val NETWORK_AUTOMATION_TRUSTED_WIFI =
            booleanPreferencesKey("network_automation_trusted_wifi")
        val NETWORK_AUTOMATION_TRUSTED_SSIDS =
            stringSetPreferencesKey("network_automation_trusted_ssids")
        val SUBSCRIPTION_DEVICE_ID = stringPreferencesKey("subscription_device_id")
        val SLOW_SERVER_SWITCH = booleanPreferencesKey("slow_server_switch")
        val CONNECT_ON_LAUNCH = booleanPreferencesKey("connect_on_launch")
        val EXTERNAL_CONTROL_ENABLED = booleanPreferencesKey("external_control_enabled")
        val EXTERNAL_CONTROL_TOKEN = stringPreferencesKey("external_control_token")
        val SERVICE_CHECKS = stringSetPreferencesKey("service_check_ids")
        val FAVORITE_SERVERS = stringSetPreferencesKey("favorite_servers")
        val SUBSCRIPTION_AUTO_UPDATE_HOURS = intPreferencesKey("subscription_auto_update_hours")
    }
}

internal fun resolveUpdateChannel(
    storedChannel: String?,
    selectedForBuildId: String?,
    currentBuildId: String,
    buildDefault: UpdateChannel,
): UpdateChannel {
    if (selectedForBuildId != currentBuildId) return buildDefault
    return storedChannel
        ?.let { stored -> UpdateChannel.entries.firstOrNull { it.name == stored } }
        ?: buildDefault
}
