package io.github.zapretkvn.android.engines.failover

import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * «Сервер … временами теряет связь с частью сайтов. Перейти на другой?» (owner 2026-12-31, «Да»). Asked once for every time the service says the word
 * about the line the person is on: after an answer the line is kept in [file], and it leaves the file when the word is gone, so the next trouble is told
 * again. The app counts nothing itself. The same rules as Windows `DropsHint`.
 */
class DropsHint(private val file: File, private val drops: (String) -> Boolean) {
    private val mutableAnswers = MutableStateFlow(0)

    /** Grows with every answer: the screen looks again. */
    val answers: StateFlow<Int> = mutableAnswers

    private var answered: Set<String> = try {
        if (file.exists()) file.readLines().filter(String::isNotBlank).toSet() else emptySet()
    } catch (_: IOException) {
        emptySet()
    }

    @Synchronized
    fun shows(line: String?): Boolean {
        val over = answered.filterNot(drops).toSet()
        if (over.isNotEmpty()) keep(answered - over)
        return line != null && line !in answered && drops(line)
    }

    @Synchronized
    fun answered(line: String) {
        keep(answered + line)
        mutableAnswers.value++
    }

    private fun keep(lines: Set<String>) {
        answered = lines
        try {
            file.parentFile?.mkdirs()
            file.writeText(lines.joinToString("\n"))
        } catch (_: IOException) {
            // asked once more after a restart of the app
        }
    }

    companion object {
        const val LEAVE = "Перейти"
        const val STAY = "Остаться"

        fun text(server: String): String = "Сервер «$server» временами теряет связь с частью сайтов. Перейти на другой?"
    }
}
