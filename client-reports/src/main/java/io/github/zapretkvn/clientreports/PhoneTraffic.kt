package io.github.zapretkvn.clientreports

/**
 * What the phone itself sent and got past the VPN while a line was silent (owner 2026-12-31: «системы должны даже короткие обрывы находить», and a trouble
 * of the phone's own network must not be laid on the line). The core judges by connections that go past it, and on Android there are none: programs
 * outside the VPN never reach it. The counters of the network card less those of this app are the same thing, read with the samples that are taken
 * anyway; no request, no timer, no name of a program. Pure, not thread-safe by itself.
 */
class PhoneTraffic {
    private data class Window(val from: Long, val to: Long, val othersUp: Long, val othersDown: Long, val down: Long)

    private var card = ""
    private var at = 0L
    private var last = LongArray(4)
    private val windows = ArrayDeque<Window>()

    /** [card]: the network card in use; the bytes are its totals and those of this app, negative = the phone does not say. */
    @Synchronized
    fun note(now: Long, card: String, cardUp: Long, cardDown: Long, ownUp: Long, ownDown: Long) {
        val next = longArrayOf(cardUp, cardDown, ownUp, ownDown)
        val known = card.isNotEmpty() && next.all { it >= 0 }
        if (known && card == this.card && at > 0 && now - at in 1..MAX_STEP_MILLIS && next.indices.all { next[it] >= last[it] }) {
            val down = cardDown - last[1]
            windows.addLast(Window(at, now, (cardUp - last[0]) - (ownUp - last[2]), down - (ownDown - last[3]), down))
            while (windows.size > KEPT) windows.removeFirst()
        }
        this.card = if (known) card else ""
        at = now
        last = next
    }

    /** 1: other programs got data while the line was silent; -1: they asked and not a byte came to the phone; 0: it cannot be told. */
    @Synchronized
    fun during(from: Long, to: Long): Int {
        val inside = windows.filter { it.from >= from && it.to <= to }
        return when {
            inside.any { it.othersDown >= GOT_BYTES } -> 1
            inside.isNotEmpty() && inside.sumOf { it.down } == 0L && inside.sumOf { it.othersUp } >= ASKED_BYTES -> -1
            else -> 0
        }
    }

    companion object {
        /** More than the background noise of a network (ARP, multicast of a home Wi-Fi) brings in five seconds. */
        const val GOT_BYTES = 4_096L
        const val ASKED_BYTES = 1_024L
        const val MAX_STEP_MILLIS = 12_000L
        private const val KEPT = 40
    }
}

/** The breaks the core could not judge, judged by what the phone got meanwhile. */
fun LinePauses.judgedBy(phone: (from: Long, to: Long) -> Int): LinePauses {
    val judged = each.map { if (it.beside == 0) it.copy(beside = phone(it.fromMillis, it.fromMillis + it.longMillis)) else it }
    val now = judged.indices.filter { each[it].beside == 0 && judged[it].beside != 0 }
    return copy(
        each = judged,
        besideUnknown = (besideUnknown - now.size).coerceAtLeast(0),
        besideDead = besideDead + now.count { judged[it].beside < 0 },
    )
}
