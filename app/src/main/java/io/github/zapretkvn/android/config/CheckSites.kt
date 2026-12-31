package io.github.zapretkvn.android.config

import java.io.File
import java.io.IOException
import java.net.URI

/**
 * The sites that are asked whether a line works (owner 2026-12-31: «Оно проверяет связь через адрес Cloudflare. а надо через несколько запасные»). Four
 * owners that have nothing to do with each other and with us, over https: any status is the site's own word. The service may send another list as data
 * (`zapret-check-sites` of the subscription), so a spoilt site is replaced without a new version. The same rules as Windows `CheckSites`.
 */
internal object CheckSites {
    const val HEADER = "zapret-check-sites"
    private const val MOST = 6
    private const val LEAST = 3
    private const val MAX_LENGTH = 600

    /** All four answered through 8 of our exits on 2026-12-31. */
    val builtIn = listOf(
        ManagedHealthEndpoint("cloudflare", "cp.cloudflare.com", "https://cp.cloudflare.com/generate_204"),
        ManagedHealthEndpoint("google", "www.gstatic.com", "https://www.gstatic.com/generate_204"),
        ManagedHealthEndpoint("apple", "captive.apple.com", "https://captive.apple.com/hotspot-detect.html"),
        ManagedHealthEndpoint("ubuntu", "connectivity-check.ubuntu.com", "https://connectivity-check.ubuntu.com/"),
    )

    /** The list of the header; the built-in one when it is absent, spoilt or too short to be independent. */
    fun parse(value: String?): List<ManagedHealthEndpoint> {
        if (value.isNullOrBlank() || value.length > MAX_LENGTH) return builtIn
        val found = value.split(',').mapNotNull { part ->
            val uri = runCatching { URI(part.trim()) }.getOrNull() ?: return@mapNotNull null
            val host = uri.host?.lowercase()?.takeIf { '.' in it && it.any(Char::isLetter) && ':' !in it } ?: return@mapNotNull null
            if (uri.scheme != "https" || uri.userInfo != null || uri.port != -1) return@mapNotNull null
            ManagedHealthEndpoint(builtIn.firstOrNull { it.host == host }?.code ?: host, host, uri.toString())
        }.distinctBy { it.host }
        return if (found.size < LEAST) builtIn else found.take(MOST)
    }

    /** How many of the asked sites must say nothing before an exit counts as sick: all but one, such an exit always answers for some addresses. */
    fun silentOf(sites: Int): Int = maxOf(2, sites - 1)
}

/** The header of the last reply of our own service; read at every start of a session, because the routes of these sites are fixed there. */
internal class CheckSitesStore(private val file: File) {
    @Synchronized
    fun update(serviceReply: Boolean, value: String?) {
        if (!serviceReply || value.orEmpty() == read().orEmpty()) return
        if (value.isNullOrBlank() || value.length > 600) { file.delete(); return }
        file.parentFile?.mkdirs()
        val temp = File(file.path + ".tmp")
        temp.writeText(value)
        if (!temp.renameTo(file)) { file.delete(); temp.renameTo(file) }
    }

    @Synchronized
    fun read(): String? = try { file.takeIf(File::exists)?.readText() } catch (_: IOException) { null }
}
