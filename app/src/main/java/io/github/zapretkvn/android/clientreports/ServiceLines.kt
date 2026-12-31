package io.github.zapretkvn.android.clientreports

import io.github.zapretkvn.clientreports.ComplaintBreak
import io.github.zapretkvn.clientreports.ComplaintProblem
import io.github.zapretkvn.clientreports.ComplaintResource
import io.github.zapretkvn.clientreports.ComplaintState
import io.github.zapretkvn.clientreports.LineState
import kotlinx.coroutines.flow.StateFlow

/** What the person had on one line; [connected]: through it right now. */
data class BreaksOfLine(val tag: String, val outboundType: String?, val breaks: List<ComplaintBreak>, val shortPauses: Int?, val connected: Boolean)

/** What the service says about its own lines and the person's complaints about them, for the server list ([ClientReporter]). */
interface ServiceLines {
    /** Moves when the marks may have changed. */
    val lineMarks: StateFlow<Int>
    val complaintState: StateFlow<Map<String, ComplaintState>>

    /** The line is one of our service and the intake takes complaints: it gets the «⋮». */
    fun isOurs(tag: String, outboundType: String?): Boolean
    fun lineState(tag: String, outboundType: String?): LineState?
    fun askLineMarks()
    fun complain(
        tag: String, outboundType: String?, problem: ComplaintProblem, resource: ComplaintResource?, words: String,
        connected: Boolean, pingMillis: Int?, speedKbit: Int?,
    ): String?

    /** «Отправить в поддержку» of the history of breaks: one complaint for each line of ours. Ids for [complaintState]. */
    fun sendBreaks(lines: List<BreaksOfLine>): List<String>
}
