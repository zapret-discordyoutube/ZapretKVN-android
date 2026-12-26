package io.github.zapretkvn.android.vpn.runtime

import io.github.zapretkvn.android.config.BootstrapConfig
import io.github.zapretkvn.android.config.ParsedConfig
import io.github.zapretkvn.android.config.string
import java.net.InetAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * What the core said about the handshakes of the WireGuard/AmneziaWG endpoints of one session: how often a server was asked and whether it
 * answered. The core writes both by itself, so nothing is added to it. Pure.
 */
internal class WireGuardAnswers {
    private val asked = HashMap<String, Int>()
    private val answers = HashMap<String, CompletableDeferred<Unit>>()

    fun note(message: String) {
        if ("handshake" !in message) return
        val match = LINE.find(message) ?: return
        val tag = match.groupValues[1]
        if (match.groupValues[2] == "sending handshake initiation") synchronized(this) { asked[tag] = (asked[tag] ?: 0) + 1 } else answerOf(tag).complete(Unit)
    }

    @Synchronized
    private fun answerOf(tag: String) = answers.getOrPut(tag) { CompletableDeferred() }

    /** Returns when the server has answered: the line of the core wakes it, nothing is polled. */
    suspend fun awaitAnswer(tag: String) = answerOf(tag).await()

    @Synchronized
    fun asked(tag: String): Int = asked[tag] ?: 0

    fun answered(tag: String): Boolean = answerOf(tag).isCompleted

    private companion object {
        val LINE = Regex("""endpoint/wireguard\[(.*)]: peer\([^)]*\) - (sending handshake initiation|received handshake response|received handshake initiation)""")
    }
}

/**
 * A WireGuard/AmneziaWG config whose AllowedIPs name only some networks. The sites of the check at the start are not among them, so they
 * open past the VPN and the check passed with a silent server: «Подключено» on a TV box where nothing worked (found live on 2026-12-26).
 * A site through such a server proves nothing either, it may lead to a home network only. The one honest sign is the answer to the handshake.
 *
 * The server is called silent only on evidence: the core asked it [MIN_ASKED] times or more and got no answer in [WAIT_MILLIS]. When the
 * core never asked, the check does not blame the server.
 */
internal object ListedServerCheck {
    const val WAIT_MILLIS = 15_000L
    const val MIN_ASKED = 2

    /** The core starts a handshake only for a packet of its own: this address of the list gets one byte. */
    data class Target(val tag: String, val address: String)

    enum class Verdict { Answered, Silent, Unknown }

    /** [server]: tag and type of the server of this start. Null = every address goes through it, the usual check is enough. */
    fun target(config: ParsedConfig, server: Pair<String, String>?): Target? {
        val (tag, type) = server ?: return null
        if (type != "wireguard" || BootstrapConfig.selectedProxyTag(config) != null) return null
        val endpoint = (config.root?.get("endpoints") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.firstOrNull { it.string("tag") == tag } ?: return null
        val listed = (endpoint["peers"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            .flatMap { peer -> (peer["allowed_ips"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull } }
        val address = (listed.filter { ':' !in it } + listed.filter { ':' in it }).firstNotNullOfOrNull(::hostOf) ?: return null
        return Target(tag, address)
    }

    /** The answer, or what its absence for [waitMillis] means. */
    suspend fun await(answers: WireGuardAnswers, tag: String, waitMillis: Long): Verdict = when {
        withTimeoutOrNull(waitMillis.coerceAtLeast(1)) { answers.awaitAnswer(tag) } != null || answers.answered(tag) -> Verdict.Answered
        answers.asked(tag) >= MIN_ASKED -> Verdict.Silent
        else -> Verdict.Unknown
    }

    /** `10.8.0.0/24` -> `10.8.0.1`, `10.8.0.7/32` -> itself; null for anything that is not a network. */
    internal fun hostOf(prefix: String): String? {
        val address = prefix.substringBefore('/')
        if (address.isEmpty() || !address.all { it.isDigit() || it in "abcdefABCDEF.:" }) return null
        val bytes = runCatching { InetAddress.getByName(address).address }.getOrNull() ?: return null
        if (bytes.size == 4 && (bytes[0].toInt() and 0xFF).let { it == 0 || it == 127 || it >= 224 }) return null   // 0.0.0.0/1 and the like: no packet can go there
        val length = prefix.substringAfter('/', "").ifEmpty { "${bytes.size * 8}" }.toIntOrNull()?.takeIf { it in 0..bytes.size * 8 } ?: return null
        if (length < bytes.size * 8 - 1) bytes[bytes.size - 1] = (bytes.last().toInt() or 1).toByte()
        return InetAddress.getByAddress(bytes).hostAddress
    }
}
