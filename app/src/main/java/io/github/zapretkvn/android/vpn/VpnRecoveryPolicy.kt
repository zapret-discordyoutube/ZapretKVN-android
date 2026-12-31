package io.github.zapretkvn.android.vpn

/** Что делать с провалившейся попыткой подключения. */
internal sealed interface VpnRecoveryDecision {
    /**
     * Физической сети нет. Таймер бесполезен: ждём событие `ConnectivityManager`
     * о появлении пригодной сети.
     */
    data object AwaitNetwork : VpnRecoveryDecision

    /** Сеть жива, отказ транзиентный: повтор через [delayMillis]. */
    data class RetryAfter(val delayMillis: Long) : VpnRecoveryDecision

    /** Нужны действия пользователя или профиль/политика Android неисправимы. */
    data object Terminal : VpnRecoveryDecision
}

/**
 * Решает, переживает ли сервис отказ подключения.
 *
 * До этой политики любой отказ был терминальным: сервис публиковал ошибку и
 * умирал вместе с наблюдателем сети, поэтому смена cellular → Wi-Fi оставляла
 * пользователя с `NET-101` и требовала ручного «Подключить».
 *
 * A VPN that has worked is never switched off by the app itself (2026-12-31: a network that came for two seconds and went again, as in a lift or the metro,
 * ended in a final error, and the VPN and the Tailscale node stayed off until the person noticed). Without a network it waits for one, with a network that
 * does not carry it tries again after a growing pause, and at once when the network changes. Only a start of the person that never worked ends with an
 * error, after [MAX_ATTEMPTS] tries on a working network: then the person is there to read it.
 */
internal object VpnRecoveryPolicy {
    /** Подряд идущие отказы на одной и той же физической сети. */
    const val MAX_ATTEMPTS = 3

    /**
     * Потолок на всю серию восстановления. Счётчик [MAX_ATTEMPTS] обнуляется
     * при появлении другой сети, поэтому ping-pong Wi-Fi ↔ cellular без этого
     * потолка крутил бы перезапуски бесконечно.
     */
    const val MAX_TOTAL_ATTEMPTS = 8
    const val BASE_DELAY_MILLIS = 1_000L
    const val MAX_DELAY_MILLIS = 15_000L

    /** The longest pause between the tries of a VPN that has worked; a change of the network ends any pause. */
    const val MAX_LONG_DELAY_MILLIS = 300_000L

    /** The first pause of that ladder: 4 s, then twice as long each time. */
    private const val LONG_LADDER_FROM = 2

    /**
     * Исчезает само, как только Android отдаст рабочую физическую сеть.
     * Captive portal (`NET-110`) сюда не входит намеренно: без авторизации в
     * браузере сеть не станет пригодной, а держать foreground-сервис в ожидании
     * действия пользователя дороже честной ошибки.
     */
    private val AWAIT_NETWORK_CODES = setOf(
        "NET-101", // Android не предоставил доступную физическую сеть
    )

    /** Nothing but the person changes these: a damaged profile or its settings, the VPN permission. */
    private fun permanent(code: String) = code.startsWith("CFG-") || code == "VPN-101"

    /** Отказы, которые снимает только человек: ожидание сети их не лечит. */
    private val USER_ACTION_CODES = setOf(
        "NET-110", // captive portal: вход через браузер
    )

    /** Транзиентный отказ на уже живой сети. */
    private val RETRY_CODES = setOf(
        "NET-102", // сеть менялась во время bootstrap
        "DNS-101", // системный DNS не ответил вовремя
        "DNS-105", // системная ошибка Android resolver
        // DNS-проба через VPN не прошла: туннель только поднялся, первый ответ мог
        // задержаться (прогрев QUIC/handshake). Повтор ограничен MAX_ATTEMPTS и
        // MAX_TOTAL_ATTEMPTS с экспоненциальным backoff, постоянный сбой всё равно
        // станет терминальным. VPN-120 (общий тайм-аут проверки/запуска) намеренно
        // не повторяется: каждая попытка сжигает до 20+ с и лишние обращения к
        // серверу, а при блокировке только повторяет заметный ТСПУ трафик.
        "DNS-200",
    )

    /**
     * [networkChangedDuringAttempt] — страховка для отказов без стабильного кода:
     * если физическая сеть сменилась под работающей попыткой, её результат ничего
     * не говорит о профиле и не должен становиться финальной ошибкой.
     *
     * [noNetwork]: there is no physical network at all, whatever the failure is called: only a network helps.
     *
     * [networkWithoutInternet]: there is a network, but Android has not confirmed the internet in it (no VALIDATED, no captive portal). The failure says
     * something about the network, not about the server (owner 2026-12-19: after a failed connect without internet connect by yourself once it is back).
     * Some networks are never confirmed, so it is a pause and not a wait without end.
     *
     * [workedBefore]: the VPN worked before this series of failures.
     */
    fun decide(
        failureCode: String,
        attempt: Int,
        totalAttempts: Int = attempt,
        networkChangedDuringAttempt: Boolean = false,
        networkWithoutInternet: Boolean = false,
        noNetwork: Boolean = false,
        workedBefore: Boolean = false,
    ): VpnRecoveryDecision = when {
        permanent(failureCode) -> VpnRecoveryDecision.Terminal
        noNetwork || failureCode in AWAIT_NETWORK_CODES -> VpnRecoveryDecision.AwaitNetwork
        failureCode in RETRY_CODES && attempt < MAX_ATTEMPTS && totalAttempts < MAX_TOTAL_ATTEMPTS ->
            VpnRecoveryDecision.RetryAfter(backoffMillis(attempt))
        workedBefore || (networkWithoutInternet && failureCode !in USER_ACTION_CODES) ->
            VpnRecoveryDecision.RetryAfter(longBackoffMillis(totalAttempts))
        attempt >= MAX_ATTEMPTS || totalAttempts >= MAX_TOTAL_ATTEMPTS -> VpnRecoveryDecision.Terminal
        failureCode.isBlank() && networkChangedDuringAttempt ->
            VpnRecoveryDecision.RetryAfter(backoffMillis(attempt))
        else -> VpnRecoveryDecision.Terminal
    }

    fun longBackoffMillis(totalAttempts: Int): Long =
        (BASE_DELAY_MILLIS shl (totalAttempts.coerceIn(0, 16) + LONG_LADDER_FROM)).coerceAtMost(MAX_LONG_DELAY_MILLIS)

    fun backoffMillis(attempt: Int): Long {
        val safeAttempt = attempt.coerceIn(0, 16)
        val scaled = BASE_DELAY_MILLIS shl safeAttempt
        return scaled.coerceAtMost(MAX_DELAY_MILLIS)
    }
}
