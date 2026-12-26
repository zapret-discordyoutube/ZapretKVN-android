package io.github.zapretkvn.clientreports

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A connection to a server of the person's own that WORKED (owner 2026-12-26: «только без адреса и имени сервера»). Until then such a
 * server was reported only when it failed, so nobody could see whether a fix helped a person who does not write back. The record has no
 * place for an address, a name, a key or a network: it cannot carry them even by mistake. Contract `foreign_connected` schema 1, the same
 * as Windows `ForeignConnectedRecord`.
 */
data class ForeignConnectedRecord(
    val reportId: String,
    val protocol: String,
    override val observedAtMillis: Long,
    val appVersion: String,
) : LineFactRecord {
    override val kind: String get() = KIND

    val valid: Boolean get() = reportId.length == 32 && PROTOCOL.matches(protocol)

    override fun json(installId: String, appName: String, platform: String, sentVia: String, clockOffsetMillis: Long): JsonObject = buildJsonObject {
        put("kind", KIND)
        put("schema", SCHEMA)
        put("install_id", installId)
        put("report_id", reportId)
        put("app", buildJsonObject { put("name", appName); put("version", appVersion); put("platform", platform) })
        put("sent_via", sentVia)
        put("observed_at", ClientReportJson.isoUtc(observedAtMillis + clockOffsetMillis))
        put("protocol", protocol)
    }

    companion object {
        const val KIND = "foreign_connected"
        const val SCHEMA = 1
        private val PROTOCOL = Regex("[a-z0-9]{1,16}")
    }
}

/** How often it is said: once an hour per protocol, and at once after a failure of that protocol (that success is the answer to «did it help?»). */
class ForeignConnectedGate {
    private val told = HashMap<String, Long>()

    @Synchronized
    fun take(protocol: String, nowMillis: Long): Boolean {
        val at = told[protocol]
        if (at != null && nowMillis - at in 0 until REPEAT_MILLIS) return false
        told[protocol] = nowMillis
        return true
    }

    @Synchronized
    fun failed(protocol: String) {
        told.remove(protocol)
    }

    companion object {
        const val REPEAT_MILLIS = 3_600_000L
    }
}
