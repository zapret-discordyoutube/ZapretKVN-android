package io.github.zapretkvn.devicelink

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

enum class PairingStatus { Waiting, Compare, Paired, Failed }

/**
 * One pairing as a pure machine: it gets the frames of the other side and the person's word and says what to send. Two ways: six digits
 * the person compares on both devices, or the one-time secret of the QR code on the PC. Not thread-safe: the owner locks.
 */
class LinkPairing(
    private val caller: Boolean,
    private val myId: String,
    private val peerId: String,
    /** The listener's check of a QR proof; it uses the secret up when the proof is right. */
    private val takeQrSecret: ((String) -> Boolean)? = null,
    private val nonce: String = LinkCode.newNonce(),
) {
    private var commit: String? = null
    private var peerNonce: String? = null
    private var saidYes = false
    private var peerSaidYes = false

    var status = PairingStatus.Waiting
        private set

    /** What the person compares; empty until both numbers are known. */
    var digits = ""
        private set
    var why = ""
        private set

    /** The caller's first frame. */
    fun start(qrSecret: String? = null): JsonObject {
        check(caller) { "the caller starts" }
        if (qrSecret == null) return say("pair.start", "commit", LinkCode.commit(nonce))
        saidYes = true
        return say("pair.qr", "proof", LinkCode.qrProof(qrSecret, myId, peerId))
    }

    /** A frame of the other side; the answer to send, or null. */
    fun handle(frame: JsonObject): JsonObject? {
        if (status == PairingStatus.Paired || status == PairingStatus.Failed) return null
        val number = frame.text("nonce")?.takeIf(LinkCode::isNonce)
        when (frame.text("t")) {
            "pair.start" -> if (!caller && commit == null) frame.text("commit")?.takeIf { it.length == 64 }?.let {
                commit = it
                return say("pair.nonce", "nonce", nonce)
            }
            "pair.nonce" -> if (caller && !saidYes && peerNonce == null && number != null) {
                peerNonce = number
                show()
                return say("pair.reveal", "nonce", nonce)
            }
            "pair.reveal" -> if (!caller && commit != null && peerNonce == null && number != null) {
                if (!LinkCode.same(LinkCode.commit(number), commit!!)) return fail("устройство прислало другое число: возможно, в сети кто-то посередине")
                peerNonce = number
                show()
                return null
            }
            "pair.qr" -> if (!caller && commit == null) {
                val proof = frame.text("proof")
                if (proof == null || takeQrSecret?.invoke(proof) != true) return fail("код устарел или уже использован")
                status = PairingStatus.Paired
                return say("pair.yes")
            }
            // a yes before the digits are on the screen means nothing was compared
            "pair.yes" -> if (status == PairingStatus.Compare || (caller && saidYes)) {
                peerSaidYes = true
                settle()
                return null
            }
            "pair.no" -> {
                // called by a QR code: nobody was asked there, the code was too old or already used
                fail(if (saidYes && digits.isEmpty()) "код устарел или уже использован. Покажите на компьютере новый" else "на другом устройстве отказались")
                return null
            }
        }
        return fail("непонятный ответ другого устройства")
    }

    /** The person: «Совпадает». */
    fun confirm(): JsonObject? {
        if (status != PairingStatus.Compare || saidYes) return null
        saidYes = true
        settle()
        return say("pair.yes")
    }

    /** The person: «Не совпадает», or the time is over. */
    fun reject(reason: String = "сопряжение отменено"): JsonObject? = fail(reason)

    private fun show() {
        digits = if (caller) LinkCode.digits(myId, peerId, nonce, peerNonce!!) else LinkCode.digits(peerId, myId, peerNonce!!, nonce)
        status = PairingStatus.Compare
    }

    private fun settle() {
        if (saidYes && peerSaidYes) status = PairingStatus.Paired
    }

    private fun fail(reason: String): JsonObject? {
        if (status == PairingStatus.Paired || status == PairingStatus.Failed) return null
        status = PairingStatus.Failed
        why = reason
        return say("pair.no")
    }

    private fun say(type: String, key: String? = null, value: String = ""): JsonObject =
        if (key == null) message(type) else message(type, key to JsonPrimitive(value))
}

/** What the QR code of the PC holds: `kvnlink://pair?id=…&s=…&p=…&a=192.168.1.2,192.168.137.1&n=…`. */
data class LinkInvite(val id: String, val secret: String, val port: Int, val addresses: List<String>, val name: String) {
    companion object {
        private const val HEAD = "kvnlink://pair?"

        /** Null: not a code of this kind, or a broken one. */
        fun parse(text: String): LinkInvite? {
            if (!text.startsWith(HEAD) || text.length > 1000) return null
            val fields = text.removePrefix(HEAD).split('&').associate { it.substringBefore('=') to it.substringAfter('=', "") }
            val id = fields["id"]?.takeIf(LinkIdentity::isId) ?: return null
            val secret = fields["s"]?.takeIf(LinkCode::isNonce) ?: return null
            val port = fields["p"]?.toIntOrNull()?.takeIf { it in 1024..65535 } ?: return null
            val addresses = fields["a"].orEmpty().split(',').filter(LinkDiscovery::isHomeAddress).take(4).ifEmpty { return null }
            val name = runCatching { java.net.URLDecoder.decode(fields["n"].orEmpty().replace("+", "%2B"), "UTF-8") }.getOrDefault("")
            return LinkInvite(id, secret, port, addresses, LinkProtocol.cleanName(name))
        }
    }
}
