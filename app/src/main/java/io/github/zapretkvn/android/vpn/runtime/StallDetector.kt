package io.github.zapretkvn.android.vpn.runtime

/** Почему детектор заподозрил «подключено, но данные не идут». */
internal enum class StallKind {
    /** Исходящий трафик растёт, входящий нет, соединения открыты: чёрная дыра. */
    Traffic,

    /** Серия таймаутов DNS в логе ядра при неросшем входящем трафике. */
    Dns,

    /** Соединения отправили первый запрос и ждут, вниз ни байта ни по одному адресу ([io.github.zapretkvn.outage.SilentLine]). */
    Waiting,

    /** Старая загрузка ещё идёт, а ни одно новое соединение не получает ответа (то же правило, второй признак). */
    NewUnanswered,

    /** The exit loses most new connections while something is still answered ([io.github.zapretkvn.outage.SickExit]). */
    SickExit,
}

internal sealed interface StallEvent {
    /** Накопились пассивные признаки: пора сделать одну проверку через текущий сервер. */
    data class Suspected(val kind: StallKind, val detail: String, val waiting: List<String> = emptyList(), val silentForMillis: Long = 0) : StallEvent

    /** Входящий трафик заметно пошёл: прежняя тревога о потере связи больше не нужна. */
    data object Recovered : StallEvent
}

/**
 * Пассивный детектор «связь пропала при статусе Подключено».
 *
 * Своих таймеров и запросов нет: вход — отсчёты счётчиков ядра
 * ([TrafficSample]) и строки core-лога об отказе DNS, выход — решение
 * «подозрение». Сам детектор ничего не проверяет: подозрение отдаётся в
 * [PathSupervisor], который делает не более одной проверки через текущий сервер.
 *
 * Сигнал трафика: отсчёты складываются в окна по [windowMillis]. Окно
 * подозрительное, если исходящий трафик вырос не меньше чем на
 * [UPLINK_MIN_BYTES], а входящий почти не вырос (меньше [DOWNLINK_FLAT_MAX_BYTES]).
 * Так же подозрительно окно без ответов, за которое открытых соединений стало больше на [WAITING_CONNECTIONS_MIN]
 * и больше: сервер принимает соединение и молчит до конца рукопожатия (SOCKS5 компьютера), байты программы ещё
 * не посчитаны, исходящий стоит на нуле. Пока эти соединения висят, окно без новых тоже подозрительно (замер 2026-12-22: 90 висящих соединений за две минуты, тревоги не было).
 * Открыты ли соединения в конце окна, не важно: программа, не дождавшись ответа, успевает
 * их закрыть. Подозрение возникает после [stalledWindows] таких окон. Тишина (исходящий не растёт) — не смерть: она серию
 * не продлевает, но и не обрывает сразу, потому что программы повторяют запросы волнами
 * и между волнами окно пустое (замер 2026-12-22: сервер молчал, а серия сбрасывалась
 * 137 с). Серию обрывают [quietWindows] пустых окон подряд, входящий трафик и любой разрыв между
 * отсчётами больше [maxGapMillis] (погашенный экран, doze), и откат счётчиков
 * (новая сессия).
 *
 * Сигнал DNS: [dnsFailures] различных имён с таймаутом за [dnsWindowMillis] при
 * том, что входящий трафик за это время не рос. Без свежих отсчётов трафика
 * за последние [dnsWindowMillis] (источник выключен, наблюдение только началось) DNS-сигнал молчит: по одним строкам лога нельзя отличить
 * мёртвый путь от одного плохого домена.
 *
 * Антифлап: не чаще одной тревоги за [alarmCooldownMillis]. Класс не
 * потокобезопасен: им владеет актор [VpnRuntime].
 */
internal class StallDetector(
    private val windowMillis: Long = WINDOW_MILLIS,
    private val stalledWindows: Int = STALLED_WINDOWS,
    private val quietWindows: Int = QUIET_WINDOWS,
    private val maxGapMillis: Long = MAX_GAP_MILLIS,
    private val dnsFailures: Int = DNS_FAILURES,
    private val dnsWindowMillis: Long = DNS_WINDOW_MILLIS,
    private val alarmCooldownMillis: Long = ALARM_COOLDOWN_MILLIS,
) {
    private var windowStartAt = Long.MIN_VALUE
    private var windowStartUplink = 0L
    private var windowStartDownlink = 0L
    private var windowStartConnections = 0

    /** Столько открытых соединений значат, что неотвеченные всё ещё висят; [NOBODY_WAITS] — таких нет. */
    private var waitingLevel = NOBODY_WAITS
    private var stalledStreak = 0
    private var quietStreak = 0

    private var lastSampleAt = Long.MIN_VALUE
    private var lastSampleDownlink = 0L
    private var lastDownlinkGrowthAt = Long.MIN_VALUE

    /** С какого момента отсчёты идут без разрывов: раньше судить о «не росло» нельзя. */
    private var observedSince = Long.MIN_VALUE

    private val dnsFailureAt = LinkedHashMap<String, Long>()
    private var lastAlarmAt = Long.MIN_VALUE

    /** Серия подряд идущих подозрительных окон (для тестов и журнала). */
    val streak: Int get() = stalledStreak

    /**
     * Новое окно наблюдения: смена сети, ручной выбор сервера, новая сессия,
     * погасший экран. [keepCooldown] — оставить антифлап тревог (смена сети
     * и экран); новая сессия и ручной выбор начинают с чистого листа.
     */
    fun reset(keepCooldown: Boolean = true) {
        windowStartAt = Long.MIN_VALUE
        stalledStreak = 0
        quietStreak = 0
        waitingLevel = NOBODY_WAITS
        lastSampleAt = Long.MIN_VALUE
        lastDownlinkGrowthAt = Long.MIN_VALUE
        observedSince = Long.MIN_VALUE
        dnsFailureAt.clear()
        if (!keepCooldown) lastAlarmAt = Long.MIN_VALUE
    }

    fun onSample(raw: TrafficSample): StallEvent? {
        val sample = raw.proxyView()
        val now = sample.elapsedRealtimeMillis
        val previousAt = lastSampleAt
        val previousDownlink = lastSampleDownlink
        lastSampleAt = now
        lastSampleDownlink = sample.downlinkTotal

        if (previousAt == Long.MIN_VALUE) {
            observedSince = now
            startWindow(sample)
            return null
        }
        val gap = now - previousAt
        if (gap <= 0 || gap > maxGapMillis ||
            sample.downlinkTotal < previousDownlink || sample.uplinkTotal < windowStartUplink
        ) {
            // Пауза в отсчётах или откат счётчиков: прежние выводы устарели.
            stalledStreak = 0
            waitingLevel = NOBODY_WAITS
            dnsFailureAt.clear()
            lastDownlinkGrowthAt = Long.MIN_VALUE
            observedSince = now
            startWindow(sample)
            return null
        }
        if (sample.downlinkTotal - previousDownlink >= DOWNLINK_FLAT_MAX_BYTES) lastDownlinkGrowthAt = now

        // Отсчёт «раз в 5 с» приходит и через 4999 мс: без допуска окно из-за миллисекунды удваивалось.
        if (now - windowStartAt < windowMillis - WINDOW_SLACK_MILLIS) return null

        val uplink = sample.uplinkTotal - windowStartUplink
        val downlink = sample.downlinkTotal - windowStartDownlink
        val waiting = sample.connections - windowStartConnections
        val elapsed = now - windowStartAt
        startWindow(sample)

        if (downlink >= DOWNLINK_FLAT_MAX_BYTES) waitingLevel = NOBODY_WAITS
        if (downlink >= RECOVERY_DOWNLINK_BYTES) {
            stalledStreak = 0
            return StallEvent.Recovered
        }
        if (downlink >= DOWNLINK_FLAT_MAX_BYTES) {
            stalledStreak = 0
            return null
        }
        if (waiting >= WAITING_CONNECTIONS_MIN && waitingLevel == NOBODY_WAITS) waitingLevel = sample.connections
        if (uplink < UPLINK_MIN_BYTES && sample.connections < waitingLevel) {
            quietStreak += 1
            if (quietStreak >= quietWindows) {
                stalledStreak = 0
                waitingLevel = NOBODY_WAITS
            }
            return null
        }
        quietStreak = 0
        stalledStreak += 1
        if (stalledStreak < stalledWindows) return null
        stalledStreak = 0
        return suspect(
            now,
            StallKind.Traffic,
            "программы ждут ответа, входящего трафика нет ${stalledWindows} окон " +
                "(последнее: +${uplink} Б вверх, +${downlink} Б вниз за ${elapsed / 1_000} с, соединений: ${sample.connections}, новых: $waiting)",
        )
    }

    /**
     * Строка core-лога об отказе DNS по таймауту. [key] — имя запроса (только в
     * памяти, наружу не выходит); повторы одного имени считаются один раз.
     */
    fun onDnsFailure(nowMillis: Long, key: String): StallEvent? {
        dnsFailureAt.remove(key)
        dnsFailureAt[key] = nowMillis
        val iterator = dnsFailureAt.entries.iterator()
        while (iterator.hasNext()) {
            if (nowMillis - iterator.next().value > dnsWindowMillis) iterator.remove()
        }
        if (dnsFailureAt.size < dnsFailures) return null
        // Нужны свежие отсчёты трафика и ни одного заметного роста входящего за окно.
        if (lastSampleAt == Long.MIN_VALUE || nowMillis - lastSampleAt > maxGapMillis) return null
        if (observedSince == Long.MIN_VALUE || nowMillis - observedSince < dnsWindowMillis) return null
        if (lastDownlinkGrowthAt != Long.MIN_VALUE && nowMillis - lastDownlinkGrowthAt <= dnsWindowMillis) return null
        val count = dnsFailureAt.size
        dnsFailureAt.clear()
        return suspect(
            nowMillis,
            StallKind.Dns,
            "$count DNS-отказов по таймауту за ${dnsWindowMillis / 1_000} с, входящий трафик не растёт",
        )
    }

    private fun suspect(now: Long, kind: StallKind, detail: String): StallEvent.Suspected? {
        if (lastAlarmAt != Long.MIN_VALUE && now - lastAlarmAt < alarmCooldownMillis) return null
        lastAlarmAt = now
        stalledStreak = 0
        waitingLevel = NOBODY_WAITS
        dnsFailureAt.clear()
        return StallEvent.Suspected(kind, detail)
    }

    private fun startWindow(sample: TrafficSample) {
        windowStartAt = sample.elapsedRealtimeMillis
        windowStartUplink = sample.uplinkTotal
        windowStartDownlink = sample.downlinkTotal
        windowStartConnections = sample.connections
    }

    companion object {
        /** Длина окна подсчёта; отсчёты ядра идут чаще, окно закрывается первым отсчётом после неё. */
        const val WINDOW_MILLIS = 5_000L

        const val WINDOW_SLACK_MILLIS = 250L

        /** Три окна (~15 с): короткая пауза или медленная страница не считаются. */
        const val STALLED_WINDOWS = 3

        /** Столько пустых окон подряд значат, что программы ничего не ждут: серия начинается заново. */
        const val QUIET_WINDOWS = 3

        /** Разрыв между отсчётами больше этого (экран погас, doze) обнуляет наблюдение. */
        const val MAX_GAP_MILLIS = 12_000L

        /** Меньший рост исходящего — тишина: приложения ничего не отправляют. */
        const val UPLINK_MIN_BYTES = 200L

        /** На столько больше открытых соединений за окно без ответов: программы просят, а сервер не отвечает даже на рукопожатие. */
        const val WAITING_CONNECTIONS_MIN = 3
        private const val NOBODY_WAITS = Int.MAX_VALUE

        /** Рост входящего меньше этого — фоновый шум, а не ответы серверов. */
        const val DOWNLINK_FLAT_MAX_BYTES = 512L

        /** Окно с таким входящим трафиком снимает «нет связи». */
        const val RECOVERY_DOWNLINK_BYTES = 8 * 1024L

        const val DNS_FAILURES = 3
        const val DNS_WINDOW_MILLIS = 20_000L

        /** Не чаще одной пассивной тревоги за это время. */
        const val ALARM_COOLDOWN_MILLIS = 60_000L
    }
}
