package io.github.zapretkvn.networkbootstrap

import android.net.Network
import java.io.ByteArrayOutputStream
import java.net.IDN
import java.net.InetAddress
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

/**
 * DNS-сообщения для DoH: запрос и разбор ответа без сторонних библиотек.
 */
object DnsWire {
    const val TYPE_A = 1
    const val TYPE_AAAA = 28

    class Answer(val rcode: Int, val addresses: List<InetAddress>)

    fun buildQuery(hostname: String, type: Int): ByteArray {
        val out = ByteArrayOutputStream()
        // ID 0: RFC 8484 просит нулевой идентификатор, чтобы ответы кешировались.
        out.write(byteArrayOf(0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        val ascii = IDN.toASCII(hostname.trim().trimEnd('.'), IDN.ALLOW_UNASSIGNED)
        for (label in ascii.split('.')) {
            require(label.isNotEmpty() && label.length <= 63) { "Некорректное имя сервера." }
            out.write(label.length)
            out.write(label.toByteArray(Charsets.US_ASCII))
        }
        out.write(0)
        out.write(byteArrayOf(0, type.toByte(), 0, 1))
        return out.toByteArray()
    }

    fun parse(payload: ByteArray): Answer {
        require(payload.size >= 12) { "Короткий DNS-ответ." }
        val rcode = payload[3].toInt() and 0x0F
        val questions = u16(payload, 4)
        val answers = u16(payload, 6)
        var offset = 12
        repeat(questions) { offset = skipName(payload, offset) + 4 }
        val addresses = ArrayList<InetAddress>(answers)
        repeat(answers) {
            offset = skipName(payload, offset)
            require(offset + 10 <= payload.size) { "Оборванная DNS-запись." }
            val type = u16(payload, offset)
            val length = u16(payload, offset + 8)
            offset += 10
            require(offset + length <= payload.size) { "Оборванная DNS-запись." }
            if ((type == TYPE_A && length == 4) || (type == TYPE_AAAA && length == 16)) {
                addresses += InetAddress.getByAddress(payload.copyOfRange(offset, offset + length))
            }
            offset += length
        }
        return Answer(rcode, addresses)
    }

    /** Имя из первого вопроса DNS-сообщения в нижнем регистре, без точки в конце. */
    fun questionName(message: ByteArray): String? {
        if (message.size < 13 || u16(message, 4) < 1) return null
        val labels = ArrayList<String>()
        var offset = 12
        while (offset < message.size) {
            val length = message[offset].toInt() and 0xFF
            if (length == 0) return labels.joinToString(".").lowercase().ifEmpty { null }
            // В вопросе сжатия не бывает; длиннее 63 — не метка.
            if (length > 63 || offset + 1 + length > message.size) return null
            labels += String(message, offset + 1, length, Charsets.US_ASCII)
            offset += 1 + length
        }
        return null
    }

    /** Type of the first question (A = 1, AAAA = 28), or null. */
    fun questionType(message: ByteArray): Int? {
        if (message.size < 13 || u16(message, 4) < 1) return null
        var offset = 12
        while (offset < message.size) {
            val length = message[offset].toInt() and 0xFF
            if (length == 0) return if (offset + 3 <= message.size) u16(message, offset + 1) else null
            if (length > 63) return null
            offset += 1 + length
        }
        return null
    }

    fun rcode(message: ByteArray): Int? = if (message.size >= 12) message[3].toInt() and 0x0F else null

    fun answerCount(message: ByteArray): Int = if (message.size >= 12) u16(message, 6) else 0

    /** Records of the authority section: a real «name exists, no such record» answer carries the zone's SOA there. */
    fun authorityCount(message: ByteArray): Int = if (message.size >= 12) u16(message, 8) else 0

    private fun u16(data: ByteArray, at: Int): Int =
        ((data[at].toInt() and 0xFF) shl 8) or (data[at + 1].toInt() and 0xFF)

    private fun skipName(data: ByteArray, start: Int): Int {
        var offset = start
        while (true) {
            require(offset < data.size) { "Оборванное имя в DNS-ответе." }
            val length = data[offset].toInt() and 0xFF
            if (length and 0xC0 == 0xC0) return offset + 2
            if (length == 0) return offset + 1
            offset += 1 + length
        }
    }
}

/**
 * Имена VPN-серверов запущенного профиля.
 *
 * Ядро разрешает адреса серверов группы через локальный DNS-транспорт
 * приложения, то есть системным резолвером. По этому реестру транспорт
 * отличает имена серверов от обычных прямых доменов и спрашивает их сначала
 * доверенным путём; остальные имена идут как раньше.
 */
object ServerNameRegistry {
    @Volatile
    private var names: Set<String> = emptySet()

    @Volatile
    private var hostByTag: Map<String, String> = emptyMap()

    @Volatile
    private var selected: String? = null

    /** Servers the service slots use now (docs/SERVICE_SLOTS.md): like [selected], they may fall back to system DNS. */
    @Volatile
    private var slotHosts: Set<String> = emptySet()

    fun replace(hostnames: Collection<String>) {
        DnsAnswerCache.shared.clear()
        names = hostnames.mapNotNull(::normalize).toSet()
        hostByTag = emptyMap()
        selected = null
        slotHosts = emptySet()
    }

    /**
     * [hostnames] — все имена серверов (в том числе остальные peer WireGuard),
     * [hostsByTag] — имя для выбора по тегу, [selectedHost] — выбранный сейчас.
     */
    fun replace(hostnames: Collection<String>, hostsByTag: Map<String, String>, selectedHost: String?) {
        DnsAnswerCache.shared.clear()
        val byTag = hostsByTag.mapNotNull { (tag, host) -> normalize(host)?.let { tag to it } }.toMap()
        hostByTag = byTag
        names = (hostnames.mapNotNull(::normalize) + byTag.values).toSet()
        selected = normalize(selectedHost)?.takeIf(names::contains)
        slotHosts = emptySet()
    }

    /**
     * Servers the slots sit on now, replacing the previous set. Call before the command that moves a slot, so the
     * new server's name can already be resolved. A tag without a name (an IP address) adds nothing.
     */
    fun useForSlots(tags: Collection<String>) {
        slotHosts = tags.mapNotNull { hostByTag[it] }.toSet()
    }

    /**
     * Сервер [tag] становится выбранным — вызывать до команды ядру, чтобы его
     * имя уже можно было разрешить. Тег без имени (IP-адрес, группа) выбор не
     * меняет: прежний сервер остаётся единственным с запасным системным DNS.
     */
    fun selectTag(tag: String) {
        hostByTag[tag]?.let { selected = it }
    }

    fun contains(hostname: String?): Boolean = normalize(hostname) in names

    /** Имя выбранного сейчас сервера в нижнем регистре; null — выбор без имени (IP-адрес) или ещё не сделан. */
    fun selectedHost(): String? = selected

    /**
     * Можно ли спросить имя у системного DNS, когда доверенный недоступен:
     * любое чужое имя — да, из серверов — только выбранный. Его адрес провайдер
     * и так увидит при подключении, а имена остального пула открыто не уходят.
     */
    fun allowsSystemFallback(hostname: String?): Boolean {
        val name = normalize(hostname) ?: return true
        return name !in names || name == selected || name in slotHosts
    }

    fun snapshot(): Set<String> = names

    private fun normalize(value: String?): String? =
        value?.trim()?.trimEnd('.')?.lowercase()?.ifEmpty { null }
}

/** Итог опроса одного доверенного резолвера. */
sealed interface TrustedDnsOutcome {
    class Addresses(val value: List<InetAddress>) : TrustedDnsOutcome
    object NameMissing : TrustedDnsOutcome
    object Unavailable : TrustedDnsOutcome
}

/** Правило сведения сырых ответов нескольких резолверов. */
object RawAnswerPolicy {
    fun isPositive(answer: ByteArray): Boolean =
        DnsWire.rcode(answer) == DnsResponseClassifier.RCODE_SUCCESS && DnsWire.answerCount(answer) > 0

    /** «The name exists, it has no such record»: rcode 0, no answers, the zone's SOA in the authority section. */
    fun isNoData(answer: ByteArray): Boolean =
        DnsWire.rcode(answer) == DnsResponseClassifier.RCODE_SUCCESS && DnsWire.answerCount(answer) == 0 && DnsWire.authorityCount(answer) > 0

    /**
     * An answer that ends the round at the first resolver that gives it. A positive answer always does. A genuine «no such record» does
     * for AAAA, HTTPS and other types, where it is the normal answer for most servers (no IPv6 address): before 0.6.128 it was not
     * «positive», so every such question went to all five resolvers one after another and then failed (the 584-server check of
     * 2026-12-20: about 2000 questions, 29 s of Chromium network-thread CPU). For A it still does not, an empty A answer is suspect and the
     * next resolver is asked, as before.
     */
    fun isFinal(question: ByteArray, answer: ByteArray): Boolean =
        isPositive(answer) || (DnsWire.questionType(question) != DnsWire.TYPE_A && isNoData(answer))

    /** Первый ответ с адресами; «имени нет» — только при согласии всех; иначе `null`. */
    fun merge(answers: List<ByteArray?>): ByteArray? {
        answers.firstOrNull { it != null && isPositive(it) }?.let { return it }
        val missing = answers.filterNotNull().filter { DnsWire.rcode(it) == DnsResponseClassifier.RCODE_NAME_ERROR }
        return if (answers.isNotEmpty() && missing.size == answers.size) missing.first() else null
    }
}

object TrustedDnsPolicy {
    /**
     * Свести ответы нескольких резолверов. Имя считается несуществующим, только
     * когда так ответили все опрошенные: один сбойный сервер не должен
     * превращать недоступность в «сервер переехал».
     */
    fun merge(outcomes: List<TrustedDnsOutcome>): TrustedDnsOutcome {
        outcomes.firstOrNull { it is TrustedDnsOutcome.Addresses }?.let { return it }
        return if (outcomes.isNotEmpty() && outcomes.all { it is TrustedDnsOutcome.NameMissing }) {
            TrustedDnsOutcome.NameMissing
        } else {
            TrustedDnsOutcome.Unavailable
        }
    }

    fun usable(address: InetAddress): Boolean =
        !address.isAnyLocalAddress && !address.isLoopbackAddress && !address.isMulticastAddress
}

/**
 * Очередь доверенных резолверов: по одному, первым — ответивший в прошлый раз.
 * Пять одновременных соединений к публичным DoH на каждое имя — узнаваемый
 * рисунок; обычно хватает одного запроса к тому, кто уже отвечал.
 */
object DohRotation {
    class Round<T>(val winner: T?, val all: List<T>)

    /** Ответивший последним; общий на процесс — экземпляров резолвера много. */
    @Volatile
    private var lastAnswered: String? = null

    fun order(servers: List<String>): List<String> {
        val first = lastAnswered?.takeIf(servers::contains) ?: return servers
        return listOf(first) + servers.filter { it != first }
    }

    /** Спрашивает по порядку до первого [isWinner]; победитель запоминается. */
    inline fun <T> ask(servers: List<String>, isWinner: (T) -> Boolean, attempt: (String) -> T): Round<T> {
        val all = ArrayList<T>()
        for (server in order(servers)) {
            val answer = attempt(server)
            if (isWinner(answer)) {
                remember(server)
                return Round(answer, all + answer)
            }
            all += answer
        }
        return Round(null, all)
    }

    fun remember(server: String) {
        lastAnswered = server
    }

    fun reset() {
        lastAnswered = null
    }
}

/**
 * Адрес VPN-сервера по DoH у резолверов, заданных литеральным IP.
 *
 * Системный резолвер на российских сетях отвечает NXDOMAIN на заблокированные
 * имена, а имена DoH-серверов обрывают по SNI. У соединения с IP-адресом SNI
 * нет, а сертификат проверяется обычным образом по IP из SAN. Запрос идёт по
 * физической сети, мимо туннеля.
 */
class TrustedDohResolver(
    private val servers: List<String> = DEFAULT_SERVERS,
    private val timeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
) {
    // Запросы живут в собственной области: блокирующий сетевой ввод-вывод не
    // прерывается отменой, и ожидание самых медленных серверов не должно
    // задерживать ответ, который уже получен от быстрого.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Requests that really went to a DoH resolver for raw questions of the core (the runtime log prints it next to the cache counters). */
    private val networkRequests get() = Companion.networkRequests

    /**
     * Резолверы опрашиваются по одному, первым — ответивший в прошлый раз: пять
     * одновременных соединений к публичным DoH на каждое имя — узнаваемый рисунок.
     * Опрос идёт в собственной области: блокирующий ввод-вывод не прерывается
     * отменой, а отмена вызывающего не должна его ждать.
     */
    suspend fun resolve(network: Network, hostname: String): TrustedDnsOutcome =
        scope.async {
            val round = DohRotation.ask(servers, { it is TrustedDnsOutcome.Addresses }) { server ->
                try {
                    query(network, server, hostname)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    TrustedDnsOutcome.Unavailable
                }
            }
            round.winner ?: TrustedDnsPolicy.merge(round.all)
        }.await()

    /**
     * Передать готовое DNS-сообщение доверенным резолверам — по одному, как [resolve].
     *
     * Возвращает ответ с адресами либо ответ «имени нет», если так сказали все
     * резолверы; `null` — доверенный путь недоступен, решает вызывающий.
     * Блокирующий вызов для потоков ядра.
     */
    fun exchangeRaw(network: Network, message: ByteArray): ByteArray? {
        val round = DohRotation.ask(servers, { it != null && RawAnswerPolicy.isFinal(message, it) }) { server ->
            networkRequests.incrementAndGet()
            try {
                post(network, server, message)
            } catch (_: Throwable) {
                null
            }
        }
        return round.winner ?: RawAnswerPolicy.merge(round.all)
    }

    private fun query(network: Network, server: String, hostname: String): TrustedDnsOutcome {
        val found = LinkedHashMap<String, InetAddress>()
        for (type in intArrayOf(DnsWire.TYPE_A, DnsWire.TYPE_AAAA)) {
            val answer = exchange(network, server, DnsWire.buildQuery(hostname, type))
            if (answer.rcode == DnsResponseClassifier.RCODE_NAME_ERROR) {
                if (found.isEmpty()) return TrustedDnsOutcome.NameMissing
                break
            }
            if (answer.rcode != DnsResponseClassifier.RCODE_SUCCESS) return TrustedDnsOutcome.Unavailable
            answer.addresses.filter(TrustedDnsPolicy::usable).forEach { found.putIfAbsent(it.hostAddress.orEmpty(), it) }
        }
        return if (found.isEmpty()) TrustedDnsOutcome.Unavailable else TrustedDnsOutcome.Addresses(found.values.toList())
    }

    private fun exchange(network: Network, server: String, query: ByteArray): DnsWire.Answer =
        DnsWire.parse(post(network, server, query))

    private fun post(network: Network, server: String, query: ByteArray): ByteArray {
        DohTransports.preferred?.let { transport ->
            try {
                return transport.post(network, server, query, timeoutMillis)
            } catch (_: DohTransportUnavailable) {
                // В этой сборке транспорта нет: больше его не пробуем.
                DohTransports.preferred = null
            }
        }
        val connection = network.openConnection(URL("https://$server/dns-query")) as HttpsURLConnection
        try {
            connection.connectTimeout = timeoutMillis
            connection.readTimeout = timeoutMillis
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Content-Type", "application/dns-message")
            connection.setRequestProperty("Accept", "application/dns-message")
            connection.setFixedLengthStreamingMode(query.size)
            connection.outputStream.use { it.write(query) }
            check(connection.responseCode == 200) { "DoH HTTP ${connection.responseCode}" }
            val body = connection.inputStream.use { stream ->
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(4096)
                while (buffer.size() <= MAX_RESPONSE_BYTES) {
                    val read = stream.read(chunk)
                    if (read < 0) break
                    buffer.write(chunk, 0, read)
                }
                buffer.toByteArray()
            }
            check(body.size <= MAX_RESPONSE_BYTES) { "DoH response too large" }
            return body
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        // У всех сертификат содержит IP в SAN. Quad9 сюда не входит: он отвечает
        // только по HTTP/2, а HttpsURLConnection говорит HTTP/1.1.
        val DEFAULT_SERVERS = listOf("8.8.8.8", "1.1.1.1", "94.140.14.14", "8.8.4.4", "1.0.0.1")
        val networkRequests = java.util.concurrent.atomic.AtomicLong()
        const val DEFAULT_TIMEOUT_MILLIS = 2_500
        private const val MAX_RESPONSE_BYTES = 65_535
    }
}
