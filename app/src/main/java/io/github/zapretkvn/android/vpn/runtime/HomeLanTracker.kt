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
    private val clock: () -> Long = System::currentTimeMillis,
    private val probe: (java.net.Socket, String, Int, String, String) -> String? = HomeComputerProbe::failure,
    private val socketOutsideVpn: () -> java.net.Socket = HomeComputerProbe::outsideVpnSocket,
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
                returnInterval = HomeLanPolicy.MIN_RETURN_INTERVAL_MILLIS; lastReturnAt = 0L   // another network: the way back starts over
                log("Вне домашней сети: компьютер недоступен, подключение через обычную подписку")
                choice.profileId
            }
            is HomeLanPolicy.Choice.Return -> {
                settings.setHomeLanProfile(null)
                settings.setActiveProfile(choice.profileId)
                lastReturnAt = clock()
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
        val now = clock()
        returnInterval = HomeLanPolicy.nextReturnInterval(returnInterval, lastReturnAt, now)
        lastReturnAt = 0L
        lastReturnCheck = now
        log("Компьютер не отвечает: подключение через обычную подписку, следующая проверка компьютера через ${returnInterval / 60_000} мин")
        return ordinary
    }

    @Volatile private var lastReturnCheck = 0L
    @Volatile private var lastReturnAt = 0L
    @Volatile private var returnInterval = HomeLanPolicy.MIN_RETURN_INTERVAL_MILLIS

    /**
     * While the ordinary subscription stands in for the remembered computer and the phone is inside its network: at most once
     * per [returnInterval] (a minute, longer after returns that did not hold), called from the sampling loop that runs only
     * while the screen is on, no timer of its own. The computer must carry a real request ([HomeComputerProbe], over a
     * socket protected from the phone's own VPN, never through it): then run it (the remembered home is used up).
     */
    suspend fun returnIfHomeAnswers(currentProfileId: String, network: UnderlyingNetworkState, nowMillis: Long): String? {
        if (nowMillis - lastReturnCheck < returnInterval) return null
        // the address of today: the login, the port and the address of a paired computer are renewed in its profile (DeviceLinkController)
        val home = remembered(settings.homeLanState().first)?.let { homeOf(it.profileId) ?: it } ?: return null
        if (home.profileId == currentProfileId || home.port <= 0 || !HomeLanPolicy.reachable(home.address, network.ipv4Prefixes)) return null
        lastReturnCheck = nowMillis
        val login = runCatching { HomeLanPolicy.socksLoginOf(profiles.read(home.profileId).json) }.getOrNull() ?: return null
        val failure = runCatching { probe(socketOutsideVpn(), home.address, home.port, login.first, login.second) }.getOrElse { it.javaClass.simpleName }
        if (failure != null) {
            log("Компьютер пока не пропускает запросы ($failure), следующая проверка через ${returnInterval / 60_000} мин")
            return null
        }
        settings.setHomeLanProfile(null)
        settings.setActiveProfile(home.profileId)
        lastReturnAt = nowMillis
        log("Компьютер снова пропускает запросы: подключение через компьютер")
        return home.profileId
    }

}
