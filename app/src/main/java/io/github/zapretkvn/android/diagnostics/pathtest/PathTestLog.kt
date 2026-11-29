package io.github.zapretkvn.android.diagnostics.pathtest

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The one full log the owner hands over. Plain text for people and AIs, plus a JSONL twin with the same facts.
 *
 * Never contains credentials, keys, subscription URLs or addresses. Hosts appear as the stable masked ref (`ep-…`);
 * real names only when [includeHostNames] is true for that run (an explicit tick of the owner).
 */
internal object PathTestLog {
    fun renderText(
        env: PathTestEnvironment,
        results: List<PathTargetResult>,
        verdicts: List<PathHostVerdict>,
        includeHostNames: Boolean,
    ): String = buildString {
        appendLine("# Path test (Check connection)")
        appendLine(
            "app=${env.appName} ${env.appVersion} started=${iso(env.startedAtEpochMillis)} tz=${env.timeZoneId} " +
                "network=${env.networkType} vpn=${if (env.vpnActive) "on" else "off"} private_dns=${env.privateDnsMode} " +
                "client=${env.clientBinary}",
        )
        appendLine(
            "rule: the real_client step runs the stock naive client (Chromium network stack) with the real flags and DUMMY " +
                "credentials; this test builds no hello of its own. platform_tls is only a control (a different real stack).",
        )
        env.notes.forEach { appendLine("note: $it") }
        appendLine()
        results.forEach { result ->
            val label = label(result.target, includeHostNames)
            appendLine("== $label${if (result.target.control) " (control)" else ""}")
            result.attempts.forEach { a ->
                appendLine(
                    "t=+${"%.2f".format(Locale.ROOT, (a.atEpochMillis - env.startedAtEpochMillis).coerceAtLeast(0) / 1000.0)}s " +
                        "step=${a.step.id} result=${a.outcome.id} ms=${a.millis}" +
                        if (a.detail.isNotBlank()) " detail=${a.detail}" else "",
                )
            }
            appendLine()
        }
        appendLine("-- summary")
        verdicts.forEach { v ->
            appendLine(
                "${label(v.target, includeHostNames)} real_client=${ratio(v.realAnswered, v.realTotal)} " +
                    "platform_tls=${ratio(v.platformAnswered, v.platformTotal)} verdict=${v.verdict.id}",
            )
            appendLine("  ${v.verdict.plain}")
        }
    }

    fun renderJsonLines(
        env: PathTestEnvironment,
        results: List<PathTargetResult>,
        verdicts: List<PathHostVerdict>,
        includeHostNames: Boolean,
    ): List<String> {
        val lines = mutableListOf<JsonObject>()
        lines += buildJsonObject {
            put("type", "environment")
            put("app", env.appName)
            put("version", env.appVersion)
            put("started", iso(env.startedAtEpochMillis))
            put("tz", env.timeZoneId)
            put("network", env.networkType)
            put("vpn", env.vpnActive)
            put("private_dns", env.privateDnsMode)
            put("client", env.clientBinary)
        }
        results.forEach { result ->
            val label = label(result.target, includeHostNames)
            result.attempts.forEach { a ->
                lines += buildJsonObject {
                    put("type", "attempt")
                    put("host", label)
                    put("control", result.target.control)
                    put("step", a.step.id)
                    put("result", a.outcome.id)
                    put("ms", a.millis)
                    put("at_ms", (a.atEpochMillis - env.startedAtEpochMillis).coerceAtLeast(0))
                    if (a.detail.isNotBlank()) put("detail", a.detail)
                }
            }
        }
        verdicts.forEach { v ->
            lines += buildJsonObject {
                put("type", "verdict")
                put("host", label(v.target, includeHostNames))
                put("verdict", v.verdict.id)
                put("real_answered", v.realAnswered)
                put("real_total", v.realTotal)
                put("platform_answered", v.platformAnswered)
                put("platform_total", v.platformTotal)
            }
        }
        return lines.map { it.toString() }
    }

    private fun label(target: PathTarget, includeHostNames: Boolean): String =
        if (includeHostNames) "${target.ref} ${target.host}:${target.port}" else target.ref

    private fun ratio(answered: Int, total: Int): String = if (answered < 0 || total == 0) "n/a" else "$answered/$total"

    private fun iso(epochMillis: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(Date(epochMillis))
}
