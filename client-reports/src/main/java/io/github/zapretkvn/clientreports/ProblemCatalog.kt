package io.github.zapretkvn.clientreports

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/** How bad it is for the person: warning = the app got round it or is slow, error = what was asked for did not work, critical = the app or its core stopped. */
enum class ProblemSeverity(val code: String) { Warning("warning"), Error("error"), Critical("critical") }

/** What went wrong: [code] goes to the intake, [title] is what the person reads. */
data class ProblemKind(val code: String, val title: String, val severity: ProblemSeverity)

/**
 * The type and the severity of every WARN/ERROR line (owner 2026-12-26, the same in all our programs). Types, names and rules are in
 * `problem-types.json`, byte for byte the file of the Windows app (`ProblemCatalog.cs`, docs/design/problem-types.md there): a change goes
 * into both. The first rule that matches the source and the words wins; what no rule knows is «other», never a guess.
 */
object ProblemCatalog {
    private class Rule(val kind: ProblemKind, val byLevel: Boolean, val text: Regex?, val sources: List<String>, val errorFromMillis: Long)

    private val milliseconds = Regex("""(\d+) мс""")
    private val document: JsonObject by lazy {
        val stream = checkNotNull(ProblemCatalog::class.java.getResourceAsStream("/problem-types.json")) { "problem-types.json is not packaged" }
        Json.parseToJsonElement(stream.use { it.readBytes().toString(Charsets.UTF_8) }).jsonObject
    }
    private val rules: List<Rule> by lazy {
        (document["rules"] as JsonArray).map { element ->
            val o = element.jsonObject
            Rule(
                kind = kind(o),
                byLevel = o["severity"] == null,
                text = o.string("text")?.let { Regex(it, RegexOption.IGNORE_CASE) },
                sources = (o["sources"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                errorFromMillis = (o["error_from_ms"] as? JsonPrimitive)?.longOrNull ?: 0,
            )
        }
    }
    val crash: ProblemKind by lazy { kind(fixed("crash")) }
    private val other: ProblemKind by lazy { kind(fixed("other")) }

    fun classify(level: String, source: String, text: String): ProblemKind {
        val byLevel = if (level == "ERROR") ProblemSeverity.Error else ProblemSeverity.Warning
        for (rule in rules) {
            if (rule.sources.isNotEmpty() && rule.sources.none { source.equals(it, true) || source.startsWith("$it-", true) }) continue
            if (rule.text != null && !rule.text.containsMatchIn(text)) continue
            val lasted = if (rule.errorFromMillis > 0) milliseconds.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0 else 0
            if (rule.errorFromMillis in 1..lasted) return rule.kind.copy(severity = ProblemSeverity.Error)
            return if (rule.byLevel) rule.kind.copy(severity = byLevel) else rule.kind
        }
        return other.copy(severity = byLevel)
    }

    fun severityTitle(severity: ProblemSeverity): String = document["severities"]?.jsonObject?.string(severity.code).orEmpty()

    fun severityOf(code: String?): ProblemSeverity = ProblemSeverity.entries.firstOrNull { it.code == code } ?: ProblemSeverity.Warning

    private fun fixed(name: String): JsonObject = checkNotNull(document["fixed"]).jsonObject.getValue(name).jsonObject
    private fun kind(o: JsonObject) = ProblemKind(checkNotNull(o.string("code")), checkNotNull(o.string("title")), severityOf(o.string("severity")))
    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
