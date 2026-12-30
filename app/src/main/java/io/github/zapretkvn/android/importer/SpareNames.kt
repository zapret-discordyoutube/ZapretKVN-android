package io.github.zapretkvn.android.importer

import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The other names a subscription answers under (owner 2026-12-29: the addresses of subscriptions change when they are blocked, the person presses nothing).
 * The header comes with an answer of the subscription itself, so only a name the person already trusts can bring it. The whole list replaces the one before;
 * without the header the stored one stays. The link of the person is asked first, a spare name when that one is silent for [HEAD_START_MILLIS] or fails.
 */
object SpareNames {
    const val HEADER = "fallback-domains"
    const val MAX = 8
    const val HEAD_START_MILLIS = 3_000L
    private val NAME = Regex("""(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]""")

    /** Bare names, the living ones first; null: no header, or nothing in it is a name. An address, a port or a path is no name. */
    fun parse(value: String?): List<String>? = value?.split(',')?.map { it.trim().lowercase() }
        ?.filter { it.length <= 253 && NAME.matches(it) }?.distinct()?.take(MAX)?.takeIf { it.isNotEmpty() }

    /** The same link under every name but its own. A link without encryption has no spare ones. */
    fun links(url: String, names: List<String>): List<String> {
        val uri = runCatching { URI(url) }.getOrNull()?.takeIf { it.scheme.equals("https", ignoreCase = true) && !it.host.isNullOrBlank() } ?: return emptyList()
        // Built as text: the constructors of URI would quote the `%` of an already encoded path a second time.
        return names.filterNot { it.equals(uri.host, ignoreCase = true) }.map { name ->
            buildString {
                append("https://")
                uri.rawUserInfo?.let { append(it).append('@') }
                append(name).append(uri.rawPath.orEmpty())
                uri.rawQuery?.let { append('?').append(it) }
            }
        }
    }

    /** [failed]: the names asked before that did not answer. One that was only slower is not among them ([race], `late`). */
    class Won<T>(val link: String, val value: T, val failed: Map<String, Throwable> = emptyMap())

    /**
     * Asks [links] in order: the next one starts when all before it have failed or [headStart] ms went by without an answer, and the first answer wins.
     * [isAnswer]: this failure is the word of the service itself (the subscription has ended), no other name says anything else. When every name failed,
     * the failure of the first one is thrown: it is the link the person knows.
     *
     * [late]: how a name ended that was still silent when another one won. It is asked to its own end, not cut: three seconds of silence are our haste and
     * not a blocked name. Until 0.7.44 such a name was reported with a timeout it never had (95 devices in a day, 2026-12-30).
     */
    fun <T> race(
        links: List<String>,
        headStart: Long = HEAD_START_MILLIS,
        isAnswer: (Throwable) -> Boolean = { false },
        late: (winner: String, link: String, error: Throwable?) -> Unit = { _, _, _ -> },
        ask: (String) -> T,
    ): Won<T> {
        if (links.size == 1) return Won(links[0], ask(links[0]))
        val pool = Executors.newCachedThreadPool { job -> Thread(job, "subscription-name").apply { isDaemon = true } }
        val done = LinkedBlockingQueue<Pair<String, Result<T>>>()
        var unfinished = 0
        try {
            val failed = LinkedHashMap<String, Throwable>()
            var started = 0
            fun startNext() {
                val link = links.getOrNull(started) ?: return
                started++
                // `offer`, not `put`: the slower name is interrupted when the race is over, and `put` answers an interrupt with an exception that nobody
                // catches here. It ended the whole app in 0.7.41-0.7.44 whenever a spare name was quicker. The queue has no limit, so `offer` never refuses.
                pool.execute { done.offer(link to runCatching { ask(link) }) }
            }
            startNext()
            while (true) {
                val next = if (started < links.size) done.poll(headStart, TimeUnit.MILLISECONDS) else done.take()
                if (next == null) {
                    startNext()
                    continue
                }
                val (link, result) = next
                val error = result.exceptionOrNull()
                if (error == null) {
                    unfinished = started - failed.size - 1
                    val rest = unfinished
                    if (rest > 0) pool.execute { repeat(rest) { done.take().let { (name, end) -> runCatching { late(link, name, end.exceptionOrNull()) } } } }
                    return Won(link, result.getOrThrow(), failed)
                }
                if (isAnswer(error)) throw error
                failed[link] = error
                if (failed.size == links.size) throw failed.getValue(links[0])
                if (failed.size == started) startNext()
            }
        } finally {
            if (unfinished > 0) pool.shutdown() else pool.shutdownNow()
        }
    }
}
