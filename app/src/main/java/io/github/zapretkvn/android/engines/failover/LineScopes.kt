package io.github.zapretkvn.android.engines.failover

/**
 * Lines only the person may choose (`egress_scope` = "ru_only" in `zapret-server-ids`, vpnbot 2026-12-27): a Russian exit without any bypass,
 * where YouTube or ChatGPT do not open. For a person in Russia it is the fastest one by the ping, so the app must never take it by itself:
 * not after a failure, not for speed, not for a service, even when nothing else answers. Once the person chose it, the app does not leave it
 * for speed. The same rules as Windows `LineNote`.
 */
internal object LineScopes {
    /** Set once by the app container: is this server tag such a line? */
    @Volatile
    var source: (String) -> Boolean = { false }

    /** The words of the service about where the line leads: the short ones for the row, the full ones for the page of the line; null = none. */
    @Volatile
    var words: (String) -> Pair<String, String>? = { null }

    /** The word of the service that the exit of this NaiveProxy line takes UDP apart; without it every packet is refused there. */
    @Volatile
    var packets: (String) -> Boolean = { false }

    /** The line of the service behind a tag, one that has just left the list too: exit and entry; null = not ours or unknown. */
    @Volatile
    var line: (String) -> Pair<String, String>? = { null }

    /** The service sees that the line loses the connection to a part of the sites from time to time (`state` = "drops"). */
    @Volatile
    var drops: (String) -> Boolean = { false }

    fun dropsConnections(tag: String): Boolean = runCatching { drops(tag) }.getOrDefault(false)

    /** The service says that the server has no room now, and where there is some (`state` = "full"); null = there is room. */
    @Volatile
    var full: (String) -> FullLine? = { null }

    fun fullOf(tag: String): FullLine? = runCatching { full(tag) }.getOrNull()

    fun lineOf(tag: String): Pair<String, String>? = runCatching { line(tag) }.getOrNull()

    fun takesPackets(tag: String): Boolean = runCatching { packets(tag) }.getOrDefault(false)

    fun onlyByHand(tag: String): Boolean = runCatching { source(tag) }.getOrDefault(false)
}
