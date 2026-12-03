package io.github.zapretkvn.clientreports

/**
 * `zapret-row-caps: <server_id>=v4,v6; <server_id>=v4` (vpnbot, live since 2026-12-03 18:29Z; owner order «IPv6 equal to IPv4»):
 * the address families each row of the service's subscription carries, IPv4 first. The family set is closed (`v4`/`v6`, also
 * spelled `ipv4`/`ipv6`); an unknown word is ignored, a malformed entry skipped. Absent when no row carries IPv6 (= IPv4 only).
 * The same parser as Windows `ReportContract.ParseRowCaps`.
 */
object RowCapsHeader {
    const val NAME = "zapret-row-caps"

    /** The catalogue server ids whose row carries IPv6. */
    fun parse(value: String?): Set<String> {
        val raw = value.orEmpty()
        if (raw.isEmpty() || raw.length > ServerIdHeader.MAX_VALUE_CHARS) return emptySet()
        val v6 = linkedSetOf<String>()
        raw.split(';').forEach { entry ->
            val eq = entry.indexOf('=')
            if (eq <= 0) return@forEach
            val id = entry.substring(0, eq).trim()
            if (id.isEmpty()) return@forEach
            val families = entry.substring(eq + 1).split(',').map { it.trim().lowercase() }
            if (families.any { it == "v6" || it == "ipv6" }) v6 += id
        }
        return v6
    }
}
