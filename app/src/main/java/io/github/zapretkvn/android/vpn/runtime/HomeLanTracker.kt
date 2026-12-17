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
        val remembered = remembered(homeRaw)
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
                settings.setHomeLanProfile(encode(choice.home))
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

    private fun encode(home: HomeLanPolicy.HomeServer) = "${home.profileId}|${home.address}|${home.port}"

    private fun remembered(raw: String?): HomeLanPolicy.HomeServer? =
        raw?.split('|')?.takeIf { it.size >= 2 }?.let { HomeLanPolicy.HomeServer(it[0], it[1], it.getOrNull(2)?.toIntOrNull() ?: 0) }
            ?.takeIf { home -> profiles.profiles.value.any { it.id == home.profileId } }

    /**
     * The home computer did not answer (owner 2026-12-18 «Исправим»: its VPN was off after its own network broke, the phone
     * timed out on it): the ordinary subscription takes over and the computer is remembered for the way back. Null = stay
     * (not a home profile, or no ordinary profile to go to).
     */
    suspend fun fallbackFromSilentHome(profileId: String): String? {
        val home = homeOf(profileId) ?: return null
        val ordinary = settings.homeLanState().second?.takeIf { id -> id != profileId && profiles.profiles.value.any { it.id == id } } ?: return null
        settings.setHomeLanProfile(encode(home))
        settings.setActiveProfile(ordinary)
        log("Компьютер не отвечает: подключение через обычную подписку, возврат, когда он ответит")
        return ordinary
    }

    @Volatile private var lastReturnCheck = 0L

    /**
     * While the ordinary subscription stands in for the remembered computer and the phone is inside its network: one TCP
     * connect to the computer's port at most once a minute (called from the sampling loop that runs only while the screen
     * is on, no timer of its own). The port answers = the computer shares again: run it (the remembered home is used up).
     */
    suspend fun returnIfHomeAnswers(currentProfileId: String, network: UnderlyingNetworkState, nowMillis: Long): String? {
        if (nowMillis - lastReturnCheck < RETURN_CHECK_MILLIS) return null
        val home = remembered(settings.homeLanState().first) ?: return null
        if (home.profileId == currentProfileId || home.port <= 0 || !HomeLanPolicy.reachable(home.address, network.ipv4Prefixes)) return null
        lastReturnCheck = nowMillis
        val answers = runCatching {
            java.net.Socket().use { it.connect(java.net.InetSocketAddress(home.address, home.port), 1_500); true }
        }.getOrDefault(false)
        if (!answers) return null
        settings.setHomeLanProfile(null)
        settings.setActiveProfile(home.profileId)
        log("Компьютер снова отвечает: подключение через компьютер")
        return home.profileId
    }

    private companion object {
        const val RETURN_CHECK_MILLIS = 60_000L
    }
}
