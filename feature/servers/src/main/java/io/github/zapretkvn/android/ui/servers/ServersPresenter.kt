package io.github.zapretkvn.android.ui.servers

import androidx.compose.runtime.Immutable
import io.github.zapretkvn.android.network.probes.PersistedServerLatency
import io.github.zapretkvn.android.profiles.ProfileMetadata
import io.github.zapretkvn.android.profiles.ProfileServerSummary
import io.github.zapretkvn.android.vpn.LATENCY_FRESHNESS_MILLIS
import io.github.zapretkvn.android.vpn.LatencyFailure
import io.github.zapretkvn.android.vpn.LatencyProbeProgress
import io.github.zapretkvn.android.vpn.LatencyProbeState
import io.github.zapretkvn.android.vpn.LatencyUnsupportedReason
import io.github.zapretkvn.android.vpn.RuntimeSelectorGroup
import io.github.zapretkvn.android.vpn.isFresh
import io.github.zapretkvn.core.designsystem.Tone
import io.github.zapretkvn.core.uimodel.LATENCY_OLD_MILLIS
import io.github.zapretkvn.core.uimodel.LatencyBand
import io.github.zapretkvn.core.uimodel.CountryGuess
import io.github.zapretkvn.core.uimodel.ProviderName
import io.github.zapretkvn.core.uimodel.ScreenshotPrivacy
import io.github.zapretkvn.core.uimodel.ServerName
import io.github.zapretkvn.core.uimodel.inferCountries
import io.github.zapretkvn.core.uimodel.clearlyFastest
import io.github.zapretkvn.core.uimodel.countLabel
import io.github.zapretkvn.core.uimodel.formatAge
import io.github.zapretkvn.core.uimodel.formatPing
import io.github.zapretkvn.core.uimodel.plural
import io.github.zapretkvn.core.uimodel.protocolLabel
import io.github.zapretkvn.core.uimodel.protocolsLabel
import io.github.zapretkvn.core.uimodel.protocolMonogram

/*
 * Чистые преобразования «домен → то, что показываем» для вкладки «Серверы» и
 * быстрого выбора на Главной. Ничего Android-специфичного: всё проверяется
 * обычными JVM-тестами. Composable-код только рисует готовые модели.
 */

const val DASH = "—"

/** Порог, начиная с которого появляются поиск и фильтры. */
const val FILTER_THRESHOLD = 8

enum class LatencyIcon { None, Ok, Slow, Failed, Old }

/** Задержка в виде, готовом к показу: число, слово, тон и иконка (цвет — не единственный носитель смысла). */
@Immutable
data class LatencyDisplay(
    val value: String,
    val word: String,
    val tone: Tone,
    val icon: LatencyIcon,
    /** Известная задержка в мс (в том числе устаревшая): по ней сортируем. */
    val rankMillis: Int?,
    /** Только для свежего удачного замера: по нему считаются «быстрые» и «лучший». */
    val band: LatencyBand?,
    val running: Boolean = false,
    val failed: Boolean = false,
    /** Сервер отвечал раньше (его прежний замер показан на строке), а последняя проверка не удалась. */
    val answeredBefore: Boolean = false,
    /** Последняя проверка не удалась и это случилось недавно: «молчит сейчас», а не «давно не отвечал». */
    val silentNow: Boolean = false,
    /** [word] without the ages, for the one-line compact row: the whole phrase there left the name a few letters. */
    val brief: String = word,
) {
    val tested: Boolean get() = rankMillis != null || failed
}

private val UNTESTED = LatencyDisplay(DASH, "не проверен", Tone.Neutral, LatencyIcon.None, null, null)

fun latencyDisplay(state: LatencyProbeState?, nowEpochMillis: Long): LatencyDisplay = when (state) {
    null, LatencyProbeState.NotTested -> UNTESTED
    is LatencyProbeState.Running -> LatencyDisplay(
        value = state.previous?.let { formatPing(it.millis.toLong()) } ?: DASH,
        word = "проверяем…",
        tone = Tone.Neutral,
        icon = LatencyIcon.None,
        rankMillis = state.previous?.millis,
        band = null,
        running = true,
    )
    is LatencyProbeState.Success -> {
        val age = nowEpochMillis - state.sample.measuredAtEpochMillis
        if (age >= LATENCY_OLD_MILLIS) {
            oldLatency(state.sample.millis, "давно (${formatAge(age)})")
        } else {
            val band = LatencyBand.of(state.sample.millis)
            LatencyDisplay(
                value = formatPing(state.sample.millis.toLong()),
                // Замер не выдаёт себя за свежий: после пяти минут рядом со словом стоит его возраст.
                word = if (age >= LATENCY_FRESHNESS_MILLIS) "${band.word} · ${formatAge(age)}" else band.word,
                tone = band.tone(),
                icon = band.icon(),
                rankMillis = state.sample.millis,
                band = band,
            )
        }
    }
    is LatencyProbeState.Stale -> {
        val age = nowEpochMillis - state.sample.measuredAtEpochMillis
        // Свежий замер, но из другой сети Android: число ещё полезно, но не как «лучший».
        oldLatency(
            state.sample.millis,
            if (age < LATENCY_FRESHNESS_MILLIS) "другая сеть" else "давно (${formatAge(age)})",
        )
    }
    is LatencyProbeState.Failed -> failedDisplay(state, nowEpochMillis)
    is LatencyProbeState.Unsupported -> LatencyDisplay(
        value = DASH,
        word = when (state.reason) {
            LatencyUnsupportedReason.MissingEndpoint -> "адрес неизвестен"
            LatencyUnsupportedReason.NestedGroup -> "внутренняя группа"
        },
        tone = Tone.Neutral,
        icon = LatencyIcon.None,
        rankMillis = null,
        band = null,
    )
}

/**
 * Провал проверки не стирает число: прежний замер остаётся на строке с возрастом («не отвечает · ответил 12 мин
 * назад»), а старый провал говорится в прошедшем времени. Для порядка списка число не считается (rankMillis пуст):
 * сервер, который сейчас молчит, не поднимается наверх из-за давнего ответа.
 */
private fun failedDisplay(state: LatencyProbeState.Failed, nowEpochMillis: Long): LatencyDisplay {
    val fresh = state.isFresh(nowEpochMillis)
    val phrase = when (state.reason) {
        LatencyFailure.NoResponse -> if (fresh) "не отвечает" else "не отвечал"
        LatencyFailure.Dns -> "не нашёлся адрес"
        LatencyFailure.Failed -> "ошибка проверки"
    }
    val failedAge = state.failedAtEpochMillis?.takeIf { !fresh }?.let { nowEpochMillis - it }
    val previous = state.previous
    val word = buildString {
        append(phrase)
        if (failedAge != null) append(' ').append(formatAge(failedAge))
        if (previous != null) append(" · ответил ").append(formatAge(nowEpochMillis - previous.measuredAtEpochMillis))
    }
    return LatencyDisplay(
        value = previous?.let { formatPing(it.millis.toLong()) } ?: DASH,
        word = word,
        tone = if (fresh) Tone.Bad else Tone.Neutral,
        icon = LatencyIcon.Failed,
        rankMillis = null,
        band = null,
        failed = true,
        answeredBefore = previous != null,
        silentNow = fresh,
        brief = phrase,
    )
}

private fun oldLatency(millis: Int, word: String) = LatencyDisplay(
    value = formatPing(millis.toLong()),
    word = word,
    tone = Tone.Neutral,
    icon = LatencyIcon.Old,
    rankMillis = millis,
    band = null,
)

private fun LatencyBand.tone(): Tone = when (this) {
    LatencyBand.Fast -> Tone.Good
    LatencyBand.Normal -> Tone.Warning
    LatencyBand.Slow -> Tone.Bad
}

private fun LatencyBand.icon(): LatencyIcon = when (this) {
    LatencyBand.Fast -> LatencyIcon.Ok
    LatencyBand.Normal -> LatencyIcon.None
    LatencyBand.Slow -> LatencyIcon.Slow
}

// ---------------------------------------------------------------------------
// Строка сервера
// ---------------------------------------------------------------------------

@Immutable
data class ServerRowUi(
    val key: String,
    val groupTag: String,
    /** Исходный тег сервера: именно он уходит в выбор. */
    val tag: String,
    val title: String,
    val flag: String?,
    val countryCode: String?,
    val countryName: String?,
    val protocol: String,
    val monogram: String,
    /** Уже с учётом скрытия адресов. */
    val endpoint: String?,
    val latency: LatencyDisplay,
    val selected: Boolean,
    /** «★ Лучший», «★ Сейчас выбран» и т. п. */
    val badge: String?,
    val searchText: String,
    val a11y: String,
    /** В избранном: звёздочка в строке, чип «★ Избранные», секция наверху длинной группы. */
    val favorite: Boolean = false,
    /** Сервер по имени провайдера («4stok», «Hosfinano»): папка уровня «Сервер»; при скрытых адресах — маска. */
    val server: String = "",
    /** The last speed check (bytes per second); null = never checked or no number. */
    val speedBps: Long? = null,
    /** «5,2 МБ/с» or «скорость: н/д» after a check that gave no number; null = never checked. */
    val speedText: String? = null,
    /** A line of our service: the row has «⋮» with «Сообщить о проблеме». */
    val ours: Boolean = false,
    /** What the service itself says about the line; null = nothing (a foreign server, or no fresh answer). */
    val service: ServiceNoteUi? = null,
    /** Where the line leads, in the words of the service: grey under the name, it is no trouble. */
    val note: String? = null,
    /** The same in full, for the page of the line. */
    val noteFull: String? = null,
    /** NaiveProxy only: whether UDP goes through the line (the word of the service about its exit); null = another protocol, nothing to say. */
    val packets: Boolean? = null,
    /** «VLESS gRPC TLS»: the protocol with its transport (owner 2026-12-25: it has a place of its own and is not written into the name). [protocol] stays the short word the folders are made by. */
    val kind: String = protocol,
)

/** One trouble of a line as the service names it: the mark of the row, the same inside «Мы уже знаем: …», and its colour. */
@Immutable
data class ServiceMarkUi(val word: String, val known: String, val tone: Tone)

/** The marks of a line, the worst first; no marks = «Хорошо». [checked]: «3 мин назад», «в 18:40» for old ones; then [from] is «18:40». */
@Immutable
data class ServiceNoteUi(
    val marks: List<ServiceMarkUi>,
    val checked: String,
    val from: String? = null,
    /** False: the service named only that the server goes away, so nothing is said about how it works. */
    val known: Boolean = true,
    /** The server will be switched off; stands beside the marks, never instead of them. */
    val leaving: ServiceLeavingUi? = null,
)

/** [word]: «Скоро уйдёт»; [day]: «29.12», null while nobody named it. */
@Immutable
data class ServiceLeavingUi(val word: String, val day: String?) {
    val text: String get() = if (day != null) "$word, $day" else word
    val advice: String get() = if (day != null) "Сервер работает до $day. Выберите другой заранее." else "Сервер скоро уберут. Выберите другой заранее."
}

/** Rows with what the service says about them. A tag in [notes] is a line of ours; its value is null while nothing is known. */
fun List<ServerGroupUi>.withService(notes: Map<String, ServiceNoteUi?>): List<ServerGroupUi> {
    if (notes.isEmpty()) return this
    return map { group ->
        if (group.rows.none { it.tag in notes }) return@map group
        group.copy(
            rows = group.rows.map { row ->
                if (row.tag !in notes) return@map row
                val note = notes[row.tag]
                val said = (note?.marks.orEmpty().map { it.word } + listOfNotNull(note?.leaving?.text)).joinToString { it.lowercase() }
                row.copy(ours = true, service = note, a11y = if (said.isEmpty()) row.a11y else "${row.a11y}, сервис сообщает: $said")
            },
        )
    }
}

/** Rows with the words of the service about where the line leads ([notes]: tag → short and full words). */
fun List<ServerGroupUi>.withNotes(notes: Map<String, Pair<String, String>>): List<ServerGroupUi> = if (notes.isEmpty()) this else map { group ->
    group.copy(rows = group.rows.map { row -> notes[row.tag]?.let { (short, full) -> row.copy(note = short.ifEmpty { null }, noteFull = full, a11y = "${row.a11y}, $short") } ?: row })
}

/** NaiveProxy rows with the word about UDP ([packets]: tag → goes through); it stands on the page of the line. */
fun List<ServerGroupUi>.withPackets(packets: Map<String, Boolean>): List<ServerGroupUi> = if (packets.isEmpty()) this else map { group ->
    group.copy(rows = group.rows.map { row -> packets[row.tag]?.let { row.copy(packets = it) } ?: row })
}

/** Rows with the full kind of their line ([kinds]: tag → «VLESS gRPC TLS»), found by the search too. */
fun List<ServerGroupUi>.withKinds(kinds: Map<String, String>): List<ServerGroupUi> = if (kinds.isEmpty()) this else map { group ->
    group.copy(
        rows = group.rows.map { row ->
            val kind = kinds[row.tag]
            if (kind.isNullOrEmpty() || kind == row.protocol) row else row.copy(kind = kind, searchText = "${row.searchText} ${kind.lowercase()}")
        },
    )
}

/** Rows with the last speed check of each server (tag -> bytes per second, null = checked, no number). */
fun List<ServerGroupUi>.withSpeeds(speeds: Map<String, Long?>): List<ServerGroupUi> {
    if (speeds.isEmpty()) return this
    return map { group ->
        if (group.rows.none { it.tag in speeds }) return@map group
        group.copy(
            rows = group.rows.map { row ->
                if (row.tag !in speeds) return@map row
                val bps = speeds[row.tag]
                row.copy(speedBps = bps, speedText = bps?.let(::speedLabel) ?: "скорость: н/д")
            },
        )
    }
}

/** «5,2 МБ/с», «38 МБ/с», «640 КБ/с». */
fun speedLabel(bytesPerSecond: Long): String {
    val mb = bytesPerSecond / (1024.0 * 1024.0)
    return when {
        mb >= 10 -> "%.0f МБ/с".format(java.util.Locale.ROOT, mb)
        mb >= 1 -> "%.1f МБ/с".format(java.util.Locale.ROOT, mb).replace('.', ',')
        else -> "${(bytesPerSecond / 1024).coerceAtLeast(1)} КБ/с"
    }
}

/** Строки с отметкой избранного; озвучка тоже говорит «в избранном». */
fun List<ServerGroupUi>.withFavorites(favorites: Set<String>): List<ServerGroupUi> {
    if (favorites.isEmpty()) return this
    return map { group ->
        if (group.rows.none { it.tag in favorites }) return@map group
        group.copy(
            rows = group.rows.map { row ->
                if (row.tag in favorites) row.copy(favorite = true, a11y = "${row.a11y}, в избранном") else row
            },
        )
    }
}

fun serverRowUi(
    groupTag: String,
    tag: String,
    type: String,
    endpoint: String?,
    hideAddresses: Boolean,
    latency: LatencyDisplay,
    selected: Boolean,
    countryHint: String? = null,
): ServerRowUi {
    // Страна и протокол берутся из настоящего тега, даже когда его текст скрыт маской:
    // маскируется только то, что видно на экране, а не то, что мы о сервере знаем.
    val masked = ScreenshotPrivacy.serverLabel(tag, hideAddresses)
    val labelHidden = masked != tag
    val parsed = ServerName.parse(tag)
    val title = if (labelHidden) masked else parsed.title
    val protocolType = type.ifBlank { parsed.protocolPrefix.orEmpty() }
    val protocol = protocolLabel(protocolType).ifBlank { "Сервер" }
    // Адрес скрыт — строки с ним нет совсем (ни «********», ни в озвучке); показываем только по настройке.
    val shownEndpoint = if (hideAddresses) null else endpoint
    // Нет флага в имени — страна по адресу сервера (GeoIP), по соседу на том же
    // адресе или по словам имени/хоста, см. inferCountries.
    val hintCode = countryHint?.takeIf { parsed.countryCode == null }
    val countryCode = parsed.countryCode ?: hintCode
    val flag = parsed.flag ?: hintCode?.let(CountryGuess::flagOf)
    val countryName = parsed.countryName ?: hintCode?.let(::russianCountryName)
    val search = buildString {
        append(title)
        if (!labelHidden) append(' ').append(parsed.original)
        append(' ').append(protocol)
        countryName?.let { append(' ').append(it) }
        countryCode?.let { append(' ').append(it) }
        if (!hideAddresses && !endpoint.isNullOrBlank()) append(' ').append(endpoint)
    }.lowercase()
    val a11y = buildString {
        append(title)
        countryName?.let { append(", ").append(it) }
        append(", ").append(protocol)
        if (latency.rankMillis != null && latency.value != DASH) {
            append(", задержка ").append(latency.rankMillis).append(' ')
            append(plural(latency.rankMillis, "миллисекунда", "миллисекунды", "миллисекунд"))
        }
        append(", ").append(latency.word)
        if (selected) append(", выбран")
    }
    return ServerRowUi(
        key = "$groupTag/$tag",
        groupTag = groupTag,
        tag = tag,
        title = title,
        flag = flag,
        countryCode = countryCode,
        countryName = countryName,
        protocol = protocol,
        monogram = protocolMonogram(protocolType),
        endpoint = shownEndpoint?.takeIf(String::isNotBlank),
        latency = latency,
        selected = selected,
        badge = null,
        searchText = search,
        a11y = a11y,
        server = if (labelHidden) masked else ProviderName.parse(tag).server,
    )
}

// ---------------------------------------------------------------------------
// Группы
// ---------------------------------------------------------------------------

enum class GroupKind(val title: String, val explanation: String?) {
    Selector("Ручной выбор", "Вы сами выбираете сервер. Приложение его не меняет."),
    UrlTest(
        "Авто · самый быстрый",
        "Приложение само выбирает самый быстрый сервер по тесту. Выбирать вручную не нужно.",
    ),
    Fallback(
        "Резервные",
        "Используется первый рабочий сервер по порядку. Если он упал, переключится на следующий.",
    ),
    Balancer("Распределение", "Нагрузка делится между серверами."),
    Other("Группа серверов", null),
    ;

    companion object {
        fun of(type: String): GroupKind = when (type.lowercase()) {
            "selector", "" -> Selector
            "urltest", "url-test", "url_test" -> UrlTest
            "fallback" -> Fallback
            "balancer", "loadbalance", "load-balance", "leastping", "leastload" -> Balancer
            else -> Other
        }
    }
}

@Immutable
data class BetterHint(val serverTag: String, val text: String)

@Immutable
data class ServerGroupUi(
    val tag: String,
    val kind: GroupKind,
    val title: String,
    val explanation: String?,
    val selectable: Boolean,
    val primary: Boolean,
    val rows: List<ServerRowUi>,
    /** Данные идут из запущенного ядра: проверка и мгновенное переключение доступны. */
    val live: Boolean,
    val measuring: Boolean,
    val progressFraction: Float?,
    val probeLine: String?,
    val better: BetterHint?,
    /** «Сейчас: 🇳🇱 Amsterdam-2 · 84 мс быстро» — для свёрнутой карточки. */
    val currentLine: String?,
)

private val GENERIC_GROUP_TAGS = Regex("(?i)^(proxy|select|selector|zapret-proxy|auto|urltest|fallback|main|primary|default)$")

/** Тег группы без «шума» (`proxy`, `select`): если ничего осмысленного не осталось — null. */
fun groupTagLabel(tag: String): String? =
    tag.trim().takeIf { it.isNotEmpty() && !GENERIC_GROUP_TAGS.matches(it) }

data class MemberInput(
    val tag: String,
    val type: String,
    val endpoint: String?,
    val latency: LatencyProbeState?,
    /** The red mark: the line does not connect from this device (PersistedServerLatency.markedAtEpochMillis). */
    val markedAtEpochMillis: Long? = null,
)

internal const val NOT_CONNECTING = "не подключается"

/**
 * The red mark over the number (owner 2026-12-22): it does not fade with the age of the last check as «не отвечал» does, it goes with
 * the first success. The last good measurement stays on the row.
 */
private fun LatencyDisplay.marked(member: MemberInput): LatencyDisplay {
    val at = member.markedAtEpochMillis ?: return this
    val answeredSince = (member.latency as? LatencyProbeState.Success)?.sample?.measuredAtEpochMillis?.let { it > at } == true
    if (running || answeredSince) return this
    return copy(word = NOT_CONNECTING, tone = Tone.Bad, icon = LatencyIcon.None, band = null, failed = true)
}

fun buildGroup(
    tag: String,
    type: String,
    selectable: Boolean,
    primary: Boolean,
    selected: String?,
    members: List<MemberInput>,
    progress: LatencyProbeProgress?,
    live: Boolean,
    hideAddresses: Boolean,
    nowEpochMillis: Long,
    countryHints: Map<String, String> = emptyMap(),
): ServerGroupUi {
    val kind = GroupKind.of(type)
    val rows = members.distinctBy { it.tag }.map { member ->
        serverRowUi(
            groupTag = tag,
            tag = member.tag,
            type = member.type,
            endpoint = member.endpoint,
            hideAddresses = hideAddresses,
            latency = latencyDisplay(member.latency, nowEpochMillis).marked(member),
            selected = member.tag == selected,
            countryHint = countryHints[member.tag],
        )
    }
    return decorateGroup(
        tag = tag, kind = kind, selectable = selectable, primary = primary, rows = rows,
        progress = progress, live = live,
    )
}

fun decorateGroup(
    tag: String,
    kind: GroupKind,
    selectable: Boolean,
    primary: Boolean,
    rows: List<ServerRowUi>,
    progress: LatencyProbeProgress?,
    live: Boolean,
): ServerGroupUi {
    val candidates = rows.filter { it.latency.band != null }
    val best = if (selectable && kind != GroupKind.UrlTest) {
        clearlyFastest(candidates.map { it.key to checkNotNull(it.latency.rankMillis) })
    } else {
        null
    }
    val labelled = rows.map { row ->
        val badge = when {
            !selectable && row.selected -> "★ Сейчас выбран"
            best == row.key && row.selected -> "★ Выбран и самый быстрый"
            best == row.key -> "★ Лучший"
            else -> null
        }
        if (badge == null) row else row.copy(badge = badge)
    }
    val current = labelled.firstOrNull { it.selected }
    val bestRow = labelled.firstOrNull { it.key == best }
    val better = if (
        selectable && current != null && bestRow != null && bestRow.key != current.key &&
        current.latency.band != null
    ) {
        val diff = checkNotNull(current.latency.rankMillis) - checkNotNull(bestRow.latency.rankMillis)
        if (diff >= BETTER_HINT_MIN_DIFF_MILLIS) {
            BetterHint(bestRow.tag, "${bestRow.title} быстрее текущего на $diff мс")
        } else {
            null
        }
    } else {
        null
    }
    val measuring = progress?.running == true
    val tagLabel = groupTagLabel(tag)
    return ServerGroupUi(
        tag = tag,
        kind = kind,
        title = tagLabel?.let { "$it · ${kind.title}" } ?: kind.title,
        explanation = kind.explanation,
        selectable = selectable,
        primary = primary,
        rows = labelled,
        live = live,
        measuring = measuring,
        progressFraction = progress?.takeIf { it.running && it.relayTotal > 0 }
            ?.let { (it.relayCompleted.toFloat() / it.relayTotal).coerceIn(0f, 1f) },
        probeLine = if (labelled.size > 1) probeLine(labelled, progress, live) else null,
        better = better,
        currentLine = current?.let(::currentLine),
    )
}

private const val BETTER_HINT_MIN_DIFF_MILLIS = 30

private fun probeLine(rows: List<ServerRowUi>, progress: LatencyProbeProgress?, live: Boolean): String {
    if (!live) return "Проверка доступна после подключения"
    if (progress?.running == true) {
        val total = progress.relayTotal.takeIf { it > 0 } ?: rows.size
        val done = progress.relayCompleted.coerceAtMost(total)
        return "Проверено $done из $total · ${remainingProbeTime(total - done)}"
    }
    val tested = rows.filter { it.latency.tested }
    silenceHint(rows)?.let { return it }
    if (tested.isNotEmpty() && tested.all { it.latency.failed }) {
        return "Ни один сервер не ответил. Возможно, проблема в сети, а не в серверах"
    }
    val fastest = rows.filter { it.latency.band != null }.minByOrNull { checkNotNull(it.latency.rankMillis) }
    return when {
        fastest != null -> "Лучший: ${fastest.title}, ${fastest.latency.value}"
        tested.isEmpty() -> "Нажмите «Проверить все», чтобы увидеть, какой сервер быстрее"
        else -> "Проверено ${tested.size} из ${rows.size}"
    }
}

/**
 * Серверы, которые отвечали на проверку, а теперь молчат вместе: это не «много плохих серверов», а ограничение сервера
 * или провайдера (запросов с одного адреса стало слишком много) либо сбой сети. Строка говорит об этом прямо, вместо
 * голой пустоты в списке (полевой отчёт 2026-12-02). Нужны хотя бы три таких сервера, и их не меньше, чем отвечающих.
 */
internal fun silenceHint(rows: List<ServerRowUi>): String? {
    val wentSilent = rows.count { it.latency.silentNow && it.latency.answeredBefore }
    val answering = rows.count { it.latency.band != null }
    if (wentSilent < WENT_SILENT_MIN || wentSilent < answering) return null
    return "Серверы, отвечавшие раньше, молчат сейчас ($wentSilent). Так бывает при белых списках, без сети " +
        "или когда сервер или провайдер ограничил запросы с вашего адреса"
}

private const val WENT_SILENT_MIN = 3

/**
 * Since 0.6.120 the check runs several servers at once (ParallelProbePlan in the app: 8 in flight, staggered starts, random
 * order). Without an estimate a long check looks stuck.
 */
internal fun remainingProbeTime(remaining: Int): String {
    val minutes = (remaining * AVERAGE_PROBE_STEP_MILLIS + 59_999) / 60_000
    return when {
        remaining <= 1 -> "несколько серверов сразу"
        minutes <= 1 -> "несколько серверов сразу, ещё меньше минуты"
        else -> "несколько серверов сразу, ещё около $minutes мин"
    }
}

/**
 * Milliseconds per server with 8 in flight: a check lasts 3.5-4.5 s on the Pixel (silent servers hold a slot until the core's
 * timeout), so about 0.5 s per server; 4 in flight measured 1.1 s per server (159 NaiveProxy servers in 2 min 20 s).
 */
private const val AVERAGE_PROBE_STEP_MILLIS = 600L

private fun currentLine(row: ServerRowUi): String = buildString {
    append("Сейчас: ")
    row.flag?.let { append(it).append(' ') }
    append(row.title)
    if (row.latency.value != DASH) append(" · ").append(row.latency.value).append(' ').append(row.latency.word)
}

/** Группы запущенного ядра: задержки живые (Relay HTTPS через ядро). */
fun liveServerGroups(
    groups: List<RuntimeSelectorGroup>,
    hideAddresses: Boolean,
    nowEpochMillis: Long,
    hostCountries: Map<String, String> = emptyMap(),
    savedLatency: Map<String, PersistedServerLatency> = emptyMap(),
): List<ServerGroupUi> {
    val primaryTag = (groups.firstOrNull { it.primary } ?: groups.firstOrNull())?.tag
    val hints = inferCountries(
        groups.flatMap { g -> g.items.map { it.tag to it.endpoint } }.distinctBy { it.first },
        hostCountries,
    )
    return groups.filter { it.items.isNotEmpty() }.map { group ->
        buildGroup(
            tag = group.tag,
            type = group.type,
            selectable = group.selectable,
            primary = group.tag == primaryTag,
            selected = group.selected,
            members = group.items.map { MemberInput(it.tag, it.type, it.endpoint, it.relay, savedLatency[it.tag]?.markedAtEpochMillis) },
            progress = group.probeProgress,
            live = true,
            hideAddresses = hideAddresses,
            nowEpochMillis = nowEpochMillis,
            countryHints = hints,
        )
    }
}

/** Группы из сохранённого профиля: задержки — последние сохранённые, проверка недоступна. */
fun offlineServerGroups(
    summary: ProfileServerSummary,
    savedLatency: Map<String, PersistedServerLatency>,
    hideAddresses: Boolean,
    nowEpochMillis: Long,
    hostCountries: Map<String, String> = emptyMap(),
): List<ServerGroupUi> {
    val primaryTag = summary.primaryGroup?.tag
    val hints = summaryCountryHints(summary, hostCountries)
    return summary.groups.filter { it.options.isNotEmpty() }.map { group ->
        buildGroup(
            tag = group.tag,
            type = "selector",
            selectable = true,
            primary = group.tag == primaryTag,
            selected = group.selected,
            members = group.options.map {
                MemberInput(it.tag, it.type, it.endpoint, savedLatency[it.tag]?.displayState(), savedLatency[it.tag]?.markedAtEpochMillis)
            },
            progress = null,
            live = false,
            hideAddresses = hideAddresses,
            nowEpochMillis = nowEpochMillis,
            countryHints = hints,
        )
    }
}

// ---------------------------------------------------------------------------
// Шапка профиля и статистика
// ---------------------------------------------------------------------------

data class ServerStats(val servers: Int, val countries: Int, val flags: List<String>) {
    /** «48 серверов · 6 стран»; без флагов в именах — просто «48 серверов». */
    fun countsLabel(): String? {
        if (servers == 0) return null
        val base = countLabel(servers, "сервер", "сервера", "серверов")
        return if (countries > 0) "$base · ${countLabel(countries, "страна", "страны", "стран")}" else base
    }

    fun flagStrip(limit: Int = FLAG_LIMIT): String? =
        flags.take(limit).joinToString(" ").takeIf(String::isNotEmpty)

    fun extraFlags(limit: Int = FLAG_LIMIT): Int = (flags.size - limit).coerceAtLeast(0)
}

const val FLAG_LIMIT = 5

fun serverStats(tags: Collection<String>, countryHints: Map<String, String> = emptyMap()): ServerStats {
    val codes = tags.distinct().map { tag -> ServerName.parse(tag).countryCode ?: countryHints[tag] }
    return ServerStats(
        servers = codes.size,
        countries = codes.filterNotNull().distinct().size,
        flags = codes.filterNotNull().distinct().map(CountryGuess::flagOf),
    )
}

/** Подсказки стран для серверов профиля без флага в имени. */
fun summaryCountryHints(
    summary: ProfileServerSummary,
    hostCountries: Map<String, String> = emptyMap(),
): Map<String, String> =
    inferCountries(
        summary.groups.flatMap { g -> g.options.map { it.tag to it.endpoint } }.distinctBy { it.first },
        hostCountries,
    )

fun russianCountryName(code: String): String? =
    java.util.Locale("", code).getDisplayCountry(java.util.Locale("ru")).takeIf(String::isNotBlank)

/** Серверы профиля без самих групп: вложенный selector не считается сервером. */
fun memberTags(summary: ProfileServerSummary): List<String> {
    val groupTags = summary.groups.map { it.tag }.toSet()
    return summary.groups.flatMap { group -> group.options.map { it.tag } }
        .distinct()
        .filter { it !in groupTags }
}

@Immutable
data class ProfileHeaderUi(
    val name: String,
    val counts: String?,
    val flags: String?,
    val extraFlags: Int,
    val updated: String,
    /** «VLESS · Hysteria2» — the protocols of the subscription's servers (owner 2026-12-13: the header said only the name). */
    val protocols: String? = null,
    /** What the provider said: traffic, paid-until, notice, support page, a move; null = nothing. */
    val provider: ProviderLineUi? = null,
    /** A subscription with a link: the ⟳ refreshes it in one tap. */
    val refreshable: Boolean = false,
    /** «18:40»: the service was not reached since then, the marks of the servers are from that time (owner 2026-12-25, shown under the title of the tab); null = fresh or none. */
    val marksFrom: String? = null,
)

/** The provider's own facts about the subscription, as plain values (the app maps its store record to this). */
data class ProviderFacts(
    val hasUsage: Boolean = false,
    /** The line had a traffic counter; false when the provider sends only the date (our vpnbot). */
    val hasTraffic: Boolean = hasUsage,
    val usedBytes: Long = 0,
    /** 0 = unlimited. */
    val totalBytes: Long = 0,
    /** Unix seconds; 0 = never. */
    val expireEpochSeconds: Long = 0,
    val announce: String = "",
    val supportUrl: String = "",
    val webPageUrl: String = "",
    /** The host the subscription moved to by itself (shown for a few days). */
    val movedTo: String = "",
    /** The service said that the access ended (not a date that passed: its own word). */
    val ended: Boolean = false,
    val renewUrl: String = "",
    val renewWebUrl: String = "",
)

@Immutable
data class ProviderLineUi(
    /** «12,3 ГБ из 140 ГБ» or «12,3 ГБ · без лимита»; null = the provider sent no traffic. */
    val traffic: String?,
    /** Used share 0..1 when there is a limit; null = no bar. */
    val trafficShare: Float?,
    /** «до 13.01.2027», «до 13.01.2027 · 3 дня», «истекла 13.01.2027»; null = no date. */
    val expires: String?,
    /** Less than a week left, or already over: drawn in the warning colour. */
    val expiresWarn: Boolean,
    val announce: String?,
    val supportUrl: String?,
    val webPageUrl: String?,
    /** «Подписка переехала на new.host: ссылка обновлена сама». */
    val moved: String?,
    val renew: RenewUi? = null,
)

/** «Подписка закончилась»: where the person pays, the bot and the cabinet for a phone without Telegram. */
@Immutable
data class RenewUi(val url: String, val webUrl: String)

/** The provider line of the header; null when the provider said nothing. Pure, tested on real header values. */
fun providerLine(facts: ProviderFacts?, nowEpochMillis: Long): ProviderLineUi? {
    if (facts == null) return null
    val traffic = if (facts.hasTraffic) {
        if (facts.totalBytes > 0) "${trafficBytes(facts.usedBytes)} из ${trafficBytes(facts.totalBytes)}" else "${trafficBytes(facts.usedBytes)} · без лимита"
    } else {
        null
    }
    val share = if (facts.hasTraffic && facts.totalBytes > 0) (facts.usedBytes.toDouble() / facts.totalBytes).coerceIn(0.0, 1.0).toFloat() else null
    var warn = false
    val expires = facts.expireEpochSeconds.takeIf { facts.hasUsage && it > 0 }?.let { seconds ->
        val date = java.text.SimpleDateFormat("dd.MM.yyyy", java.util.Locale.ROOT).format(java.util.Date(seconds * 1000))
        val daysLeft = Math.floorDiv(seconds * 1000 - nowEpochMillis, DAY_MILLIS)
        when {
            seconds * 1000 <= nowEpochMillis -> { warn = true; "истекла $date" }
            daysLeft < 7 -> { warn = true; "до $date · ${countLabel(daysLeft.toInt().coerceAtLeast(0), "день", "дня", "дней").let { if (daysLeft < 1) "меньше дня" else it }}" }
            else -> "до $date"
        }
    }
    val line = ProviderLineUi(
        traffic = traffic,
        trafficShare = share,
        expires = expires,
        expiresWarn = warn,
        announce = facts.announce.takeIf(String::isNotBlank),
        supportUrl = facts.supportUrl.takeIf(String::isNotBlank),
        webPageUrl = facts.webPageUrl.takeIf(String::isNotBlank),
        moved = facts.movedTo.takeIf(String::isNotBlank)?.let { "Подписка переехала на $it: ссылка обновлена сама" },
        renew = if (facts.ended) RenewUi(facts.renewUrl, facts.renewWebUrl) else null,
    )
    return line.takeUnless { it.traffic == null && it.expires == null && it.announce == null && it.supportUrl == null && it.webPageUrl == null && it.moved == null && it.renew == null }
}

private const val DAY_MILLIS = 24L * 60 * 60 * 1000

/** «12,3 ГБ», «820 МБ», «4 КБ» (binary units, like the provider panels count). */
fun trafficBytes(bytes: Long): String {
    val b = bytes.coerceAtLeast(0).toDouble()
    val (value, unit) = when {
        b >= 1024.0 * 1024 * 1024 * 1024 -> b / (1024.0 * 1024 * 1024 * 1024) to "ТБ"
        b >= 1024.0 * 1024 * 1024 -> b / (1024.0 * 1024 * 1024) to "ГБ"
        b >= 1024.0 * 1024 -> b / (1024.0 * 1024) to "МБ"
        b >= 1024.0 -> b / 1024.0 to "КБ"
        else -> return "${b.toLong()} Б"
    }
    val text = if (value >= 100 || value == Math.floor(value)) "%.0f".format(java.util.Locale.ROOT, value) else "%.1f".format(java.util.Locale.ROOT, value)
    return text.replace('.', ',') + " " + unit
}

fun profileHeader(
    profile: ProfileMetadata,
    stats: ServerStats,
    nowEpochMillis: Long,
    /** «автообновление раз в сутки» — только у подписок; у файла и ссылки на сервер null. */
    autoUpdate: String? = null,
    protocols: String? = null,
    provider: ProviderLineUi? = null,
    refreshable: Boolean = false,
): ProfileHeaderUi = ProfileHeaderUi(
    protocols = protocols,
    provider = provider,
    refreshable = refreshable,
    name = profile.name,
    counts = stats.countsLabel(),
    flags = stats.flagStrip(),
    extraFlags = stats.extraFlags(),
    updated = "Обновлено ${formatAge(nowEpochMillis - profile.updatedAtEpochMillis)}" +
        autoUpdate.orEmpty().let { if (it.isEmpty()) it else " · $it" },
)

// ---------------------------------------------------------------------------
// Фильтры и сортировка
// ---------------------------------------------------------------------------

sealed interface ServerChip {
    data object All : ServerChip
    data object Favorites : ServerChip
    data object Fast : ServerChip
    data class Country(val code: String) : ServerChip
}

@Immutable
data class ServerFilter(
    val query: String = "",
    val chip: ServerChip = ServerChip.All,
) {
    val active: Boolean get() = query.isNotBlank() || chip != ServerChip.All
}

fun ServerRowUi.matches(filter: ServerFilter): Boolean {
    val words = filter.query.trim().lowercase().split(' ').filter(String::isNotBlank)
    if (words.any { !searchText.contains(it) }) return false
    return when (val chip = filter.chip) {
        ServerChip.All -> true
        ServerChip.Favorites -> favorite
        ServerChip.Fast -> latency.band == LatencyBand.Fast || latency.band == LatencyBand.Normal
        is ServerChip.Country -> countryCode == chip.code
    }
}

@Immutable
data class ChipUi(val chip: ServerChip, val label: String, val count: Int)

@Immutable
data class ServerChips(val primary: List<ChipUi>, val more: List<ChipUi>)

private const val COUNTRY_CHIPS = 6

fun serverChips(groups: List<ServerGroupUi>): ServerChips {
    val rows = groups.flatMap { it.rows }.distinctBy { it.tag }
    val fast = rows.count { it.latency.band == LatencyBand.Fast || it.latency.band == LatencyBand.Normal }
    val favorites = rows.count { it.favorite }
    val countries = rows.filter { it.countryCode != null }
        .groupBy { it.countryCode!! }
        .entries
        .sortedByDescending { it.value.size } // сортировка устойчива: при равенстве порядок подписки
        .map { (code, list) ->
            ChipUi(ServerChip.Country(code), "${list.first().flag.orEmpty()} ${list.size}".trim(), list.size)
        }
    val primary = buildList {
        add(ChipUi(ServerChip.All, "Все ${rows.size}", rows.size))
        if (favorites > 0) add(ChipUi(ServerChip.Favorites, "★ $favorites", favorites))
        if (fast > 0) add(ChipUi(ServerChip.Fast, "⚡ Быстрые $fast", fast))
        addAll(countries.take(COUNTRY_CHIPS))
    }
    return ServerChips(primary, countries.drop(COUNTRY_CHIPS))
}

enum class ServerSort(val label: String) {
    Subscription("Как в подписке"),
    Fastest("Сначала быстрые"),
    /** By the last speed check, the fastest first; servers never checked keep their order after them. */
    Speed("Сначала по скорости"),
    Name("По названию"),
}

/**
 * Порядок тегов, зафиксированный в момент выбора сортировки: дальнейшие замеры
 * строки не переставляют. Пустой список — «как в подписке».
 */
fun frozenOrder(groups: List<ServerGroupUi>, sort: ServerSort): List<String> {
    val rows = groups.flatMap { it.rows }.distinctBy { it.tag }
    return when (sort) {
        ServerSort.Subscription -> emptyList()
        ServerSort.Fastest -> rows.withIndex()
            .sortedWith(
                compareBy<IndexedValue<ServerRowUi>> { it.value.latency.rankMillis == null }
                    .thenBy { it.value.latency.rankMillis ?: 0 }
                    .thenBy { it.index },
            )
            .map { it.value.tag }
        ServerSort.Speed -> rows.withIndex()
            .sortedWith(
                compareBy<IndexedValue<ServerRowUi>> { (it.value.speedBps ?: 0L) <= 0L }
                    .thenByDescending { it.value.speedBps ?: 0L }
                    .thenBy { it.index },
            )
            .map { it.value.tag }
        ServerSort.Name -> rows.sortedBy { it.title.lowercase() }.map { it.tag }
    }
}

// ---------------------------------------------------------------------------
// Плоский список для LazyColumn
// ---------------------------------------------------------------------------

enum class RowPosition { Only, First, Middle, Last }

@Immutable
sealed interface ServerListItem {
    val key: String
    val contentType: String

    data class Profile(val header: ProfileHeaderUi) : ServerListItem {
        override val key get() = "profile"
        override val contentType get() = "profile"
    }

    data object Tools : ServerListItem {
        override val key get() = "tools"
        override val contentType get() = "tools"
    }

    data class Group(
        val group: ServerGroupUi,
        val expanded: Boolean,
        val collapsible: Boolean,
        val shown: Int,
        val showControls: Boolean,
        /** Идёт поиск или фильтр: «Проверить найденные» проверяет только эти серверы. */
        val found: List<String>? = null,
    ) : ServerListItem {
        override val key get() = "group-${group.tag}"
        override val contentType get() = "group"
    }

    /** Свёрнутая/развёрнутая секция «страна» внутри группы с большим числом серверов. */
    data class Section(
        val section: CountrySection,
        val expanded: Boolean,
        val hasSelected: Boolean,
        /** Группа подключена и её можно проверить: у секции кнопка «проверить только её». */
        val measurable: Boolean = false,
        /** Идёт проверка этой группы: кнопка секции недоступна. */
        val measuring: Boolean = false,
        val groupTag: String = "",
        /** Вложенность папки при группировке по уровням: 0 — верхняя. */
        val depth: Int = 0,
    ) : ServerListItem {
        override val key get() = section.key
        override val contentType get() = "section"
        val meta: String
            get() = buildString {
                append(countLabel(section.rows.size, "сервер", "сервера", "серверов"))
                section.bestLabel?.let { append(" · лучший ").append(it) }
                if (hasSelected && !expanded) append(" · выбран")
            }
    }

    data class Server(
        val row: ServerRowUi,
        val position: RowPosition,
        val readOnly: Boolean,
        /** Строка появляется плавно: только в небольших секциях (≤ [ANIMATE_SECTION_MAX]). */
        val animate: Boolean = false,
        /** Копия строки в секции «Избранные»: ключ отличается от основной строки. */
        val inFavorites: Boolean = false,
        /** Вложенность строки: число папок над ней (сдвиг вправо). */
        val depth: Int = 0,
    ) : ServerListItem {
        override val key get() = if (inFavorites) "fav:${row.key}" else row.key
        override val contentType get() = "server"
    }

    data class Note(override val key: String, val text: String) : ServerListItem {
        override val contentType get() = "note"
    }

    /**
     * Поиск или фильтр в группе без карточки (одна группа): сколько найдено и кнопка
     * «Проверить найденные» — как в v2rayNG, проверяются только результаты.
     */
    data class FoundProbe(
        val group: ServerGroupUi,
        val found: List<String>,
    ) : ServerListItem {
        override val key get() = "found-${group.tag}"
        override val contentType get() = "found"
    }

    data object EmptyFilter : ServerListItem {
        override val key get() = "empty-filter"
        override val contentType get() = "empty-filter"
    }
}

@Immutable
data class ServerListModel(
    val items: List<ServerListItem>,
    /** Индекс выбранной строки в [items] или -1. */
    val selectedIndex: Int,
    val showTools: Boolean,
    val uniqueServers: Int,
)

/** Группа с большим числом серверов делится на секции по странам. */
const val SECTION_THRESHOLD = 12

/** Анимация раскрытия — только для секций не длиннее этого, иначе раскрываем мгновенно. */
const val ANIMATE_SECTION_MAX = 15

const val OTHER_SECTION_TITLE = "Другие"

/** Секция «страна» внутри группы: заголовок со счётчиком и лучшей задержкой. */
@Immutable
data class CountrySection(
    val key: String,
    val code: String?,
    val flag: String?,
    val title: String,
    val rows: List<ServerRowUi>,
    /** Лучшая свежая задержка в мс (только удачные свежие замеры) или null. */
    val bestMillis: Int?,
    /** «★ Избранные» над странами: строки — копии строк из своих стран. */
    val favorites: Boolean = false,
) {
    val bestLabel: String? get() = bestMillis?.let { formatPing(it.toLong()) }
}

/**
 * Состояние раскрытия секций, заданное пользователем. Без записи секция раскрыта,
 * если в ней выбранный сервер; запись «открыто»/«закрыто» это переопределяет.
 */
@Immutable
data class SectionState(
    val opened: Set<String> = emptySet(),
    val closed: Set<String> = emptySet(),
) {
    fun expanded(key: String, byDefault: Boolean): Boolean =
        key in opened || (byDefault && key !in closed)

    fun with(key: String, expand: Boolean): SectionState =
        if (expand) copy(opened = opened + key, closed = closed - key)
        else copy(opened = opened - key, closed = closed + key)

    fun save(): ArrayList<String> = ArrayList<String>().apply {
        opened.forEach { add("o:$it") }
        closed.forEach { add("c:$it") }
    }

    companion object {
        fun restore(list: List<String>) = SectionState(
            opened = list.filter { it.startsWith("o:") }.map { it.drop(2) }.toSet(),
            closed = list.filter { it.startsWith("c:") }.map { it.drop(2) }.toSet(),
        )
    }
}

private fun sectionKey(groupTag: String, code: String?) = "sec:$groupTag:${code ?: "other"}"

const val FAVORITES_SECTION_TITLE = "Избранные"

private fun favoritesSection(groupTag: String, rows: List<ServerRowUi>): CountrySection? {
    val favorites = rows.filter { it.favorite }
    if (favorites.isEmpty()) return null
    return CountrySection(
        key = "sec:$groupTag:favorites",
        code = null,
        flag = null,
        title = FAVORITES_SECTION_TITLE,
        rows = favorites,
        bestMillis = favorites.filter { it.latency.band != null }.mapNotNull { it.latency.rankMillis }.minOrNull(),
        favorites = true,
    )
}

/**
 * Делит строки группы на секции по странам. Порядок: как строки (подписка) или по
 * сортировке [sort]; «Другие» (без страны) всегда в конце. Если делить нечего
 * (меньше двух секций или ни у кого нет страны) — null: показываем плоский список.
 */
fun countrySections(
    groupTag: String,
    rows: List<ServerRowUi>,
    sort: ServerSort = ServerSort.Subscription,
): List<CountrySection>? {
    if (rows.none { it.countryCode != null }) return null
    val byCode = LinkedHashMap<String?, MutableList<ServerRowUi>>()
    rows.forEach { byCode.getOrPut(it.countryCode) { mutableListOf() } += it }
    if (byCode.size < 2) return null
    val sections = byCode.map { (code, list) ->
        val first = list.first()
        CountrySection(
            key = sectionKey(groupTag, code),
            code = code,
            flag = first.flag.takeIf { code != null },
            title = if (code == null) OTHER_SECTION_TITLE else first.countryName ?: code,
            rows = list,
            bestMillis = list.filter { it.latency.band != null }.mapNotNull { it.latency.rankMillis }.minOrNull(),
        )
    }
    val (named, other) = sections.partition { it.code != null }
    val ordered = when (sort) {
        ServerSort.Subscription -> named
        ServerSort.Fastest -> named.sortedWith(compareBy<CountrySection> { it.bestMillis == null }.thenBy { it.bestMillis ?: 0 })
        ServerSort.Speed -> named.sortedWith(compareByDescending<CountrySection> { c -> c.rows.maxOfOrNull { it.speedBps ?: 0L } ?: 0L })
        ServerSort.Name -> named.sortedBy { it.title.lowercase() }
    }
    return ordered + other
}

/** Папка как секция списка: те же заголовок, счётчик и «проверить только её», что у секции страны. */
private fun ServerFolder.asSection() = CountrySection(
    key = key, code = code, flag = flag, title = title, rows = rows, bestMillis = bestMillis,
)

/**
 * Разворачивает дерево папок в плоский список для LazyColumn: заголовок папки, под ним (если раскрыта) вложенные папки
 * и строки. По умолчанию раскрыта папка с выбранным сервером или с серверами, где был выбор при открытии экрана.
 * Возвращает true, если в список попала хотя бы одна строка.
 */
private fun addFolders(
    items: MutableList<ServerListItem>,
    folders: List<ServerFolder>,
    group: ServerGroupUi,
    sections: SectionState,
    pinnedTags: Set<String>,
    measurable: Boolean,
): Boolean {
    var any = false
    for (folder in folders) {
        val hasSelected = folder.rows.any { it.selected }
        val byDefault = hasSelected || folder.rows.any { it.tag in pinnedTags }
        val open = sections.expanded(folder.key, byDefault = byDefault)
        items += ServerListItem.Section(
            folder.asSection(),
            expanded = open,
            hasSelected = hasSelected,
            measurable = measurable,
            measuring = group.measuring,
            groupTag = group.tag,
            depth = folder.depth,
        )
        if (!open) continue
        if (addFolders(items, folder.children, group, sections, pinnedTags, measurable)) any = true
        val animate = folder.rows.size <= ANIMATE_SECTION_MAX
        folder.leaves.forEachIndexed { index, row ->
            val pos = if (index == folder.leaves.lastIndex) RowPosition.Last else RowPosition.Middle
            items += ServerListItem.Server(
                row, pos, readOnly = !group.selectable, animate = animate, depth = folder.depth + 1,
            )
            any = true
        }
    }
    return any
}

fun buildServerList(
    groups: List<ServerGroupUi>,
    header: ProfileHeaderUi?,
    filter: ServerFilter,
    order: List<String> = emptyList(),
    toggledGroups: Set<String> = emptySet(),
    compact: Boolean = false,
    groupCards: Boolean = true,
    sections: SectionState = SectionState(),
    sort: ServerSort = ServerSort.Subscription,
    /** Серверы, чьи секции раскрыты по умолчанию кроме выбранного (где был выбор при открытии экрана). */
    pinnedTags: Set<String> = emptySet(),
    /** Уровни папок, выбранные пользователем; null — «авто» (страны в длинной группе), пустой список — без групп. */
    grouping: List<GroupLevel>? = null,
): ServerListModel {
    val uniqueServers = groups.flatMap { it.rows }.distinctBy { it.tag }.size
    val single = uniqueServers == 1
    val showTools = uniqueServers > FILTER_THRESHOLD
    val activeFilter = if (showTools) filter else ServerFilter()
    val position = order.withIndex().associate { (index, tag) -> tag to index }
    val defaultExpanded = (groups.firstOrNull { it.primary } ?: groups.firstOrNull())?.tag
    val collapsible = groups.size > 1 && !single

    val items = mutableListOf<ServerListItem>()
    // Идёт поиск или фильтр: карточка профиля не нужна, результаты должны быть сразу под рукой.
    if (header != null && !activeFilter.active) items += ServerListItem.Profile(header)
    if (showTools) items += ServerListItem.Tools
    if (single) {
        groups.firstOrNull()?.rows?.firstOrNull()?.let { row ->
            if (!compact) items += ServerListItem.Note("single", "Единственный сервер в профиле")
            items += ServerListItem.Server(row, RowPosition.Only, readOnly = groups.first().let { !it.selectable })
        }
        return ServerListModel(items, items.indexOfFirst { it is ServerListItem.Server && it.row.selected }, false, uniqueServers)
    }

    var anyRows = false
    for (group in groups) {
        var rows = group.rows
        if (activeFilter.active) rows = rows.filter { it.matches(activeFilter) }
        if (position.isNotEmpty()) rows = rows.sortedBy { position[it.tag] ?: Int.MAX_VALUE }
        if (activeFilter.active && rows.isEmpty()) continue
        val expanded = activeFilter.active || !collapsible ||
            ((group.tag == defaultExpanded) != (group.tag in toggledGroups))
        val found = rows.map { it.tag }.takeIf { activeFilter.active }
        if (groupCards && !(activeFilter.active && groups.size == 1)) {
            items += ServerListItem.Group(
                group = group,
                expanded = expanded,
                collapsible = collapsible && !activeFilter.active,
                shown = rows.size,
                showControls = true,
                found = found,
            )
        } else if (found != null && groupCards && rows.size > 1) {
            items += ServerListItem.FoundProbe(group, found)
        }
        if (!group.selectable && !compact && groupCards && !(activeFilter.active && groups.size == 1)) {
            items += ServerListItem.Note("auto-${group.tag}", "Сервер выбирается автоматически. Менять не нужно")
        }
        if (!expanded) continue
        // Свой порядок папок: поиск и фильтр показывают результаты плоско, как и раньше.
        val folders = grouping?.takeIf { it.isNotEmpty() && !activeFilter.active && rows.isNotEmpty() }
            ?.let { buildFolders(group.tag, rows, it, sort) }
        val countrySections = if (grouping == null && !activeFilter.active && group.rows.size > SECTION_THRESHOLD) {
            countrySections(group.tag, rows, sort)
        } else {
            null
        }
        if (folders != null) {
            val measurable = group.live && groupCards
            favoritesSection(group.tag, rows)?.let { section ->
                items += ServerListItem.Section(
                    section,
                    expanded = sections.expanded(section.key, byDefault = true),
                    hasSelected = section.rows.any { it.selected },
                    measurable = measurable,
                    measuring = group.measuring,
                    groupTag = group.tag,
                )
                if (sections.expanded(section.key, byDefault = true)) {
                    section.rows.forEachIndexed { index, row ->
                        val pos = if (index == section.rows.lastIndex) RowPosition.Last else RowPosition.Middle
                        items += ServerListItem.Server(
                            row, pos, readOnly = !group.selectable, animate = section.rows.size <= ANIMATE_SECTION_MAX,
                            inFavorites = true, depth = 1,
                        )
                        anyRows = true
                    }
                }
            }
            if (addFolders(items, folders, group, sections, pinnedTags, measurable)) anyRows = true
        } else if (countrySections == null) {
            rows.forEachIndexed { index, row ->
                val pos = when {
                    rows.size == 1 -> RowPosition.Only
                    index == 0 -> RowPosition.First
                    index == rows.lastIndex -> RowPosition.Last
                    else -> RowPosition.Middle
                }
                items += ServerListItem.Server(row, pos, readOnly = !group.selectable)
                anyRows = true
            }
        } else {
            val measurable = group.live && groupCards
            // Избранные — первой секцией, раскрытой по умолчанию: свои серверы под рукой в длинном списке.
            for (section in listOfNotNull(favoritesSection(group.tag, rows)) + countrySections) {
                val hasSelected = section.rows.any { it.selected }
                val byDefault = section.favorites || hasSelected || section.rows.any { it.tag in pinnedTags }
                val open = sections.expanded(section.key, byDefault = byDefault)
                items += ServerListItem.Section(
                    section,
                    expanded = open,
                    hasSelected = hasSelected,
                    measurable = measurable,
                    measuring = group.measuring,
                    groupTag = group.tag,
                )
                if (!open) continue
                val animate = section.rows.size <= ANIMATE_SECTION_MAX
                section.rows.forEachIndexed { index, row ->
                    val pos = if (index == section.rows.lastIndex) RowPosition.Last else RowPosition.Middle
                    items += ServerListItem.Server(
                        row, pos, readOnly = !group.selectable, animate = animate, inFavorites = section.favorites,
                    )
                    anyRows = true
                }
            }
        }
    }
    if (activeFilter.active && !anyRows) items += ServerListItem.EmptyFilter
    return ServerListModel(
        items = items,
        selectedIndex = items.indexOfFirst { it is ServerListItem.Server && it.row.selected && !it.inFavorites },
        showTools = showTools,
        uniqueServers = uniqueServers,
    )
}

// ---------------------------------------------------------------------------
// Что показывает вкладка «Серверы»
// ---------------------------------------------------------------------------

@Immutable
sealed interface ServersUi {
    /** Профилей нет вообще. */
    data object Empty : ServersUi

    /** Профили есть, но активный не выбран. */
    data object NoActive : ServersUi

    /** Профиль без группы серверов (свой JSON): выбирать нечего. */
    data class NoServers(val profileId: String, val header: ProfileHeaderUi) : ServersUi

    data class Content(
        val profileId: String,
        val header: ProfileHeaderUi,
        val groups: List<ServerGroupUi>,
    ) : ServersUi
}

/**
 * Модель вкладки «Серверы». При подключённом VPN профиль берёт группы из
 * запущенного ядра ([runtimeGroups], живые замеры); иначе — из сохранённого
 * профиля ([summaries]) с последними сохранёнными задержками.
 */
fun buildServersUi(
    profiles: List<ProfileMetadata>,
    activeProfileId: String?,
    summaries: Map<String, ProfileServerSummary>,
    savedLatency: Map<String, Map<String, PersistedServerLatency>>,
    runtimeGroups: List<RuntimeSelectorGroup>,
    live: Boolean,
    hideAddresses: Boolean,
    nowEpochMillis: Long,
    hostCountries: Map<String, String> = emptyMap(),
    /** Теги избранных серверов активного профиля. */
    favorites: Set<String> = emptySet(),
    /** Подпись автообновления для профилей-подписок ([subscriptionIds]). */
    autoUpdate: String? = null,
    subscriptionIds: Set<String> = emptySet(),
    /** The last speed checks of the active profile: tag -> bytes per second (null = no number). */
    speeds: Map<String, Long?> = emptyMap(),
    /** What the active profile's provider said about the subscription (traffic, expiry, notice, support page, a move). */
    provider: ProviderFacts? = null,
    /** Lines of our service → what it says about them ([withService]). */
    serviceNotes: Map<String, ServiceNoteUi?> = emptyMap(),
    /** Where a line leads, in the words of the service ([withNotes]). */
    lineNotes: Map<String, Pair<String, String>> = emptyMap(),
    /** NaiveProxy lines → whether UDP goes through ([withPackets]). */
    packets: Map<String, Boolean> = emptyMap(),
): ServersUi {
    if (profiles.isEmpty()) return ServersUi.Empty
    val profile = profiles.firstOrNull { it.id == activeProfileId } ?: return ServersUi.NoActive
    val summary = summaries[profile.id]
    val groups = when {
        live && runtimeGroups.any { it.items.isNotEmpty() } ->
            liveServerGroups(runtimeGroups, hideAddresses, nowEpochMillis, hostCountries, savedLatency[profile.id].orEmpty())
        summary != null ->
            offlineServerGroups(
                summary, savedLatency[profile.id].orEmpty(), hideAddresses, nowEpochMillis, hostCountries,
            )
        else -> emptyList()
    }.withFavorites(favorites).withSpeeds(speeds).withService(serviceNotes).withNotes(lineNotes).withPackets(packets)
        .withKinds(summary?.groups.orEmpty().flatMap { it.options }.associate { it.tag to it.kind })
    val autoUpdateLabel = autoUpdate?.takeIf { profile.id in subscriptionIds }
    if (groups.isEmpty()) {
        return ServersUi.NoServers(
            profile.id,
            profileHeader(
                profile, ServerStats(0, 0, emptyList()), nowEpochMillis, autoUpdateLabel,
                provider = providerLine(provider, nowEpochMillis), refreshable = profile.id in subscriptionIds,
            ),
        )
    }
    val groupTags = groups.map { it.tag }.toSet()
    val rows = groups.flatMap { it.rows }.filter { it.tag !in groupTags }.distinctBy { it.tag }
    val stats = ServerStats(
        servers = rows.size,
        countries = rows.mapNotNull { it.countryCode }.distinct().size,
        flags = rows.mapNotNull { it.countryCode }.distinct().map(CountryGuess::flagOf),
    )
    val header = profileHeader(
        profile, stats, nowEpochMillis, autoUpdateLabel,
        protocols = protocolsLabel(rows.map { it.protocol }),
        provider = providerLine(provider, nowEpochMillis),
        refreshable = profile.id in subscriptionIds,
    ).copy(marksFrom = serviceNotes.values.firstNotNullOfOrNull { it?.from })
    return ServersUi.Content(profile.id, header, groups)
}
