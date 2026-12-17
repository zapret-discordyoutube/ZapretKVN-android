package io.github.zapretkvn.android.vpn.runtime

import io.github.zapretkvn.android.network.UnderlyingNetworkState
import io.github.zapretkvn.android.profiles.ProfileStore
import io.github.zapretkvn.android.ui.UiSettingsStore

/**
 * Glue of [HomeLanPolicy]: reads the profiles and keeps the two remembered ids. The decision itself is the pure policy.
 * [chooseFor] answers the profile a restart after a network change must run, and records the leave or the return; the app's
 * active profile follows, so the screen shows what runs.
 */
internal class HomeLanTracker(
    private val profiles: ProfileStore,
    private val settings: UiSettingsStore,
    private val log: (String) -> Unit,
) {
    private suspend fun homeOf(profileId: String): HomeLanPolicy.HomeServer? =
        runCatching { HomeLanPolicy.homeServerOf(profileId, profiles.read(profileId).json) }
            .onFailure { log("Домашний компьютер: профиль не прочитан (${it.javaClass.simpleName})") }
            .getOrNull()

    /** The person started a profile, or a session came up: an ordinary profile becomes the one to go to when the home computer is out of reach. */
    suspend fun onConnected(profileId: String) {
        if (profileId.isEmpty() || homeOf(profileId) != null) return
        settings.setLastOrdinaryProfile(profileId)
    }

    suspend fun chooseFor(currentProfileId: String, network: UnderlyingNetworkState): String {
        val (homeRaw, lastOrdinary) = settings.homeLanState()
        val remembered = homeRaw?.split('|')?.takeIf { it.size == 2 }?.let { HomeLanPolicy.HomeServer(it[0], it[1]) }
            ?.takeIf { home -> profiles.profiles.value.any { it.id == home.profileId } }
        val ordinary = lastOrdinary?.takeIf { id -> profiles.profiles.value.any { it.id == id } }
        val currentHome = homeOf(currentProfileId)
        val choice = HomeLanPolicy.choose(currentProfileId, currentHome, network.ipv4Prefixes, remembered, ordinary)
        if (currentHome != null || remembered != null) {
            val home = currentHome ?: remembered
            log("Домашний компьютер: сетей у интерфейса ${network.ipv4Prefixes.size}, компьютер в этой сети: " +
                "${if (home != null && HomeLanPolicy.reachable(home.address, network.ipv4Prefixes)) "да" else "нет"}, " +
                "обычная подписка запомнена: ${if (ordinary != null) "да" else "нет"}, решение: ${choice.javaClass.simpleName}")
        }
        return when (choice) {
            HomeLanPolicy.Choice.Keep -> currentProfileId
            is HomeLanPolicy.Choice.Leave -> {
                settings.setHomeLanProfile("${choice.home.profileId}|${choice.home.address}")
                settings.setActiveProfile(choice.profileId)
                log("Вне домашней сети: компьютер недоступен, подключение через обычную подписку")
                choice.profileId
            }
            is HomeLanPolicy.Choice.Return -> {
                settings.setHomeLanProfile(null)
                settings.setActiveProfile(choice.profileId)
                log("Снова дома: подключение через компьютер")
                choice.profileId
            }
        }
    }
}
