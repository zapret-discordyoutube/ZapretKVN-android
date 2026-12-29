package io.github.zapretkvn.android.vpn.runtime

import io.github.zapretkvn.android.diagnostics.RuntimeFailure
import io.github.zapretkvn.android.diagnostics.ServerAddressRedactor
import io.github.zapretkvn.android.engines.failover.LatencyHint
import io.github.zapretkvn.android.engines.hysteria.HysteriaFailureCode
import io.github.zapretkvn.android.network.VpnNetworkLostException
import io.github.zapretkvn.android.network.probes.VpnDnsHealthException
import io.github.zapretkvn.android.network.probes.VpnHealthTimeoutException
import io.github.zapretkvn.networkbootstrap.CodedFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Решает, означает ли провал стартовой проверки, что выбранный сервер мёртв.
 *
 * Стартовая проверка DNS/HTTPS идёт через уже работающее ядро и выбранный
 * сервер — это та же проба, которой [PathSupervisor] подтверждает отказ в
 * работающей сессии. Поэтому её провал обрабатывается тем же способом: командой
 * селектора на кандидата, без перезапуска ядра и без угадывания по тексту.
 *
 * - Трафик не прошёл (VPN-200 или дедлайн проверки): сервер считается мёртвым.
 * - DNS через VPN не ответил: это может быть и режим DNS, поэтому сервер
 *   виноват, только если ядро само назвало его отказ; иначе решает
 *   [AutomaticDnsFallbackPolicy].
 * - Hysteria с отказом TLS/авторизации/pin не заменяется: как и в работающей
 *   сессии, это терминальная ошибка ключа, а не недоступность сервера.
 * - Потеря VPN-сети Android и остальные коды — не про сервер.
 */
internal object StartupFallbackPolicy {
    private const val TRAFFIC_PROBE_CODE = "VPN-200"

    /** @return код отказа выбранного сервера или null, если отказ не про сервер. */
    fun deadServerCode(error: Throwable, evidence: RuntimeFailure?, plan: FailoverPlan?): HysteriaFailureCode? {
        if (plan == null) return null
        val chain = error.causes().toList()
        if (chain.any { it is VpnNetworkLostException }) return null
        // Свидетельство хранит цель замаскированной: тег с адресом сервера
        // иначе не совпал бы, и отказ ключа сошёл бы за недоступность.
        val targets = listOf(plan.currentId, plan.groupTag).flatMap { listOf(it, ServerAddressRedactor.redact(it)) }
        val coreCode = evidence
            ?.takeIf { it.targetId in targets }
            ?.let { named -> HysteriaFailureCode.entries.firstOrNull { it.name == named.code } }
        if (plan.currentType == PathSupervisor.HYSTERIA_TYPE && coreCode in PathSupervisor.SECURITY_FAILURES) {
            return null
        }
        val switchable = coreCode?.takeIf { it in PathSupervisor.SWITCHABLE_FAILURES }
        return when {
            chain.any { it is VpnDnsHealthException } -> switchable
            chain.any { it is VpnHealthTimeoutException || (it as? CodedFailure)?.failureCode == TRAFFIC_PROBE_CODE } ->
                switchable ?: HysteriaFailureCode.TARGET_NETWORK_TIMEOUT
            else -> null
        }
    }

    /**
     * Ускорение запуска (c), владелец 2026-11-28: выбранный сервер, на недавнюю пробу которого не пришёл ответ
     * ([FAILOVER_FAILURE_TTL_MILLIS]), не тратит 16-18 с полной проверки, а запуск сразу пробует резервные. False
     * возвращает прежний порядок целиком.
     */
    const val SKIP_KNOWN_DEAD_AT_START = true

    /** Сервер недавно не ответил на пробу. [LatencyHint.failed] уже учитывает срок годности пробы. */
    fun isKnownDead(hint: LatencyHint?): Boolean = hint?.failed == true

    /** Кандидат проверяется, только если на полную проверку хватает бюджета перебора. */
    fun fitsBudget(remainingMillis: Long, verifyMillis: Long): Boolean =
        remainingMillis >= verifyMillis + SWITCH_OVERHEAD_MILLIS

    /** Бюджет перебора: столько полных проверок кандидатов помещается в один запуск. */
    fun budgetMillis(verifyMillis: Long): Long = MAX_FULL_CHECKS * (verifyMillis + SWITCH_OVERHEAD_MILLIS)

    /** Проверка конфигурации, команда селектора, откат и сохранение профиля вокруг одной проверки. */
    const val SWITCH_OVERHEAD_MILLIS = 3_000L

    /**
     * Кандидатов за один запуск: быстрые отказы иначе укладывали бы в бюджет
     * времени перебор всего пула — череда подключений к серверам подряд.
     */
    const val MAX_CANDIDATES_PER_START = 3

    /** Lines asked beside a silent selected one ([StartRace]): enough for an answer, not a round over the pool. */
    const val SPARES_ASKED = 2

    private const val MAX_FULL_CHECKS = 2
}

/**
 * Общий счёт проверок резервных серверов на все перезапуски сервиса: смена сети
 * и восстановление снова запускают перебор, и без общего потолка частые
 * перезапуски перебирали бы пул раз за разом.
 */
internal class StartupFallbackAllowance(
    private val now: () -> Long,
    private val limit: Int = MAX_CHECKS_PER_WINDOW,
    private val windowMillis: Long = WINDOW_MILLIS,
) {
    private val taken = ArrayDeque<Long>()

    /** @return true, если проверку ещё одного кандидата можно сделать, и она засчитана. */
    @Synchronized
    fun tryTake(): Boolean {
        val at = now()
        while (taken.isNotEmpty() && at - taken.first() >= windowMillis) taken.removeFirst()
        if (taken.size >= limit) return false
        taken.addLast(at)
        return true
    }

    companion object {
        const val MAX_CHECKS_PER_WINDOW = 6
        const val WINDOW_MILLIS = 10L * 60 * 1_000
    }
}

/**
 * Продлеваемый бюджет запуска.
 *
 * Основной бюджет ограничивает зависание шагов запуска. Перебор резервных
 * серверов идёт [apart]: под собственным потолком и без списания с основного
 * бюджета — иначе мёртвый сервер съедал бы время и у кандидата, и у следующего
 * DNS-режима, а причиной ошибки становился бы общий тайм-аут.
 */
internal class StartupBudget(private val now: () -> Long, baseMillis: Long) {
    @Volatile
    private var deadline = now() + baseMillis

    fun remainingMillis(): Long = deadline - now()

    /**
     * Срок считается заново от сейчас. Запуск со входом через WARP получает короткий срок (35-50 с: вход должен подняться
     * быстро, иначе запуск повторяется без него), а когда вход не пригодился (регистрация аккаунта заблокирована, диагностика
     * 0.6.68: 19 с ушло на регистрацию и подключение без входа получило 16 с вместо 45), для обычного подключения срок
     * восстанавливается целиком.
     */
    fun restart(baseMillis: Long) {
        deadline = now() + baseMillis
    }

    suspend fun <T> apart(capMillis: Long, block: suspend () -> T): T {
        val left = remainingMillis()
        deadline = now() + capMillis
        try {
            return block()
        } finally {
            deadline = now() + left
        }
    }

    /** @return null, если бюджет исчерпан: [block] отменён и завершил очистку. */
    suspend fun <T> run(block: suspend () -> T): T? = coroutineScope {
        val job = async { runCatching { block() } }
        while (true) {
            val remaining = remainingMillis()
            if (remaining <= 0) {
                job.cancel(StartupBudgetExhausted())
                return@coroutineScope null
            }
            // Срок двигается в обе стороны, поэтому ожидание идёт короткими отрезками.
            if (withTimeoutOrNull(remaining.coerceAtMost(WATCH_SLICE_MILLIS)) { job.join() } != null) break
        }
        job.await().getOrThrow()
    }

    private companion object {
        const val WATCH_SLICE_MILLIS = 1_000L
    }
}

/** Отмена по сроку запуска: проверка сервера, попавшая под неё, — отказ сервера, а не отмена. */
internal class StartupBudgetExhausted : CancellationException("Бюджет запуска исчерпан.")
