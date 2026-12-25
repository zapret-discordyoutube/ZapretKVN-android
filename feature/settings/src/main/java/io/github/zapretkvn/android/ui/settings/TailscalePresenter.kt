package io.github.zapretkvn.android.ui.settings

import androidx.compose.runtime.Immutable
import io.github.zapretkvn.android.tailnet.TailnetPhase
import io.github.zapretkvn.android.tailnet.TailnetState

/** Everything the page «Tailscale» shows. */
@Immutable
data class TailscaleUi(
    val enabled: Boolean,
    /** The VPN is up: the node lives in it. */
    val connected: Boolean,
    val state: TailnetState,
    val homeDomain: String = "",
    val homeDns: String = "",
    /** «Частный DNS-сервер» with a name in the Android settings: Android asks it past the VPN, so names of the tailnet are not found. */
    val strictPrivateDns: Boolean = false,
    /** Apps that run past the VPN and may need the home ([io.github.zapretkvn.android.apps.HomeApps.toAsk]). */
    val askApps: List<HomeAppUi> = emptyList(),
    /** How many apps are in the VPN for the home devices only. */
    val homeApps: Int = 0,
    /** The person has logged in before: the way to the first login is not shown again. */
    val loggedIn: Boolean = false,
    /** The login link as a code for another phone; null: there is no link now. */
    val loginCode: QrMatrix? = null,
)

@Immutable
data class HomeAppUi(val packageName: String, val label: String)

/** «Только домашние устройства» in the list of the settings. */
fun homeAppsSummary(count: Int): String =
    if (count == 0) "Приложения, которые идут мимо VPN, но должны открывать домашние устройства"
    else "Приложений: $count. К домашним устройствам они ходят через Tailscale, обычный интернет у них как без VPN"

/** The state in a few words: the row of «Устройства». */
fun tailscaleSummary(enabled: Boolean, connected: Boolean, state: TailnetState): String = when {
    !enabled -> "Выключено. Свой компьютер или сервер открываются с телефона откуда угодно, приложение Tailscale не нужно"
    !connected -> "Включено, заработает вместе с VPN"
    else -> when (state.phase) {
        TailnetPhase.Running -> "Подключено, других устройств в сети: ${state.devices.size}"
        TailnetPhase.NeedsLogin -> "Нужно войти в Tailscale"
        TailnetPhase.NeedsApproval -> "Ждёт подтверждения в вашей сети Tailscale"
        TailnetPhase.Failed -> "Не запустилось, VPN работает без него"
        TailnetPhase.Starting, TailnetPhase.Off -> "Подключается…"
    }
}

/** The way to the first opened page of the home computer, one action a step. */
fun tailscaleSteps(ui: TailscaleUi): List<String> = buildList {
    if (ui.enabled && (ui.loggedIn || ui.state.phase == TailnetPhase.Failed || ui.state.phase == TailnetPhase.NeedsApproval)) return@buildList
    add("Поставьте Tailscale на домашний компьютер или сервер с сайта tailscale.com и войдите в свой аккаунт.")
    if (!ui.enabled) add("Включите переключатель вверху этого экрана.")
    if (!ui.connected) add("Подключите VPN на главном экране.")
    add("Нажмите здесь «Войти в Tailscale» и войдите в тот же аккаунт. Это нужно один раз. Не хотите вводить аккаунт на этом телефоне? Нажмите «Войти с другого устройства».")
}

/** One line about the current state with the way out, for every state except the working one. */
fun tailscaleNote(ui: TailscaleUi): String? = when {
    !ui.enabled -> null
    !ui.connected -> "VPN выключен. Подключитесь на главном экране: Tailscale работает вместе с ним."
    else -> when (ui.state.phase) {
        TailnetPhase.Running -> null
        TailnetPhase.NeedsLogin ->
            if (ui.state.loginUrl == null) "Готовлю ссылку для входа…"
            else if (ui.loggedIn) "Вход в Tailscale закончился. Войдите снова, и домашние устройства откроются. На VPN это не влияет."
            else "Откроется сайт Tailscale. После входа этот телефон появится в вашей сети как новое устройство."
        TailnetPhase.NeedsApproval -> "Вход выполнен. Владелец сети Tailscale должен подтвердить этот телефон в списке устройств."
        TailnetPhase.Failed -> "Tailscale не запустился. На VPN это не влияет. Нажмите «Войти заново»: старые данные входа удалятся."
        TailnetPhase.Starting, TailnetPhase.Off -> "Подключаюсь к Tailscale…"
    }
}
