package io.github.zapretkvn.clientreports

import java.io.File

/**
 * Which version of the app was installed when. A crash is told by the next start, and that is often the first start after an update: until 0.7.50 it
 * went under the number of the new version, so a repaired error seemed to live on (31.12.2026: a crash of 0.7.44 was counted for 0.7.47, 0.7.49 and
 * 0.7.50). One short file, written only when the version changes.
 */
class VersionLog(private val file: File) {
    /** The app runs as [version], installed at [installedAtMillis]. */
    @Synchronized
    fun started(version: String, installedAtMillis: Long) {
        val known = read()
        if (version.isEmpty() || known.lastOrNull()?.second == version) return
        val all = (known.filter { it.first < installedAtMillis } + (installedAtMillis to version)).takeLast(MAX_KEPT)
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(all.joinToString("\n") { "${it.first} ${it.second}" })
        }
    }

    /** The version that was installed at [millis]; null: before the first one this file knows. */
    @Synchronized
    fun at(millis: Long): String? = read().lastOrNull { it.first <= millis }?.second

    private fun read(): List<Pair<Long, String>> = runCatching {
        if (!file.exists()) return emptyList()
        file.readLines().mapNotNull { line ->
            val since = line.substringBefore(' ').toLongOrNull() ?: return@mapNotNull null
            line.substringAfter(' ', "").trim().takeIf(String::isNotEmpty)?.let { since to it }
        }.sortedBy { it.first }
    }.getOrDefault(emptyList())

    private companion object {
        const val MAX_KEPT = 8
    }
}
