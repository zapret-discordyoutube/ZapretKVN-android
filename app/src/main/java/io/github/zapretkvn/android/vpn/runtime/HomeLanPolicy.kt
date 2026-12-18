package io.github.zapretkvn.android.vpn.runtime

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * A phone that uses a computer of the home as its server (Zapret KVN for Windows shares its VPN, owner 2026-12-17) and leaves
 * the home: owner «если я вышел из локальной сети пусть впн приложение само это видит и переподключается нормально … к нормальной
 * подписке». Pure; the runtime asks at every network change that restarts the session.
 *
 * - A HOME profile is one whose servers are all SOCKS5 to a private IPv4 address (the computer's QR code makes exactly that).
 * - On a network where that address is outside every IPv4 network of the interface (mobile data, another Wi-Fi), the computer
 *   cannot be reached: switch to the last ordinary profile the person used, and remember the home profile.
 * - Back on a network that contains the computer's address, return to the remembered home profile.
 * - Nothing else changes: no remembered ordinary profile means stay (the person sees the usual «server does not answer»).
 */
object HomeLanPolicy {
    data class HomeServer(val profileId: String, val address: String, val port: Int = 0)

    sealed interface Choice {
        data object Keep : Choice
        /** Leave the home profile for [profileId]; [home] is to be remembered for the way back. */
        data class Leave(val profileId: String, val home: HomeServer) : Choice
        /** Back home: run [profileId] again; the remembered home is used up. */
        data class Return(val profileId: String) : Choice
    }

    fun choose(
        currentProfileId: String,
        currentHome: HomeServer?,
        networkPrefixes: List<String>,
        rememberedHome: HomeServer?,
        lastOrdinaryProfileId: String?,
    ): Choice {
        if (currentHome != null) {
            if (reachable(currentHome.address, networkPrefixes)) return Choice.Keep
            val target = lastOrdinaryProfileId?.takeIf { it.isNotEmpty() && it != currentProfileId } ?: return Choice.Keep
            return Choice.Leave(target, currentHome)
        }
        val home = rememberedHome ?: return Choice.Keep
        if (home.profileId == currentProfileId || !reachable(home.address, networkPrefixes)) return Choice.Keep
        return Choice.Return(home.profileId)
    }

    /** True when [address] lies inside one of [prefixes] («192.168.1.2/24» or «192.168.1.0/24»). */
    fun reachable(address: String, prefixes: List<String>): Boolean {
        val ip = ipv4(address) ?: return false
        return prefixes.any { prefix ->
            val net = ipv4(prefix.substringBefore('/')) ?: return@any false
            val bits = prefix.substringAfter('/', "32").toIntOrNull()?.takeIf { it in 0..32 } ?: return@any false
            val mask = if (bits == 0) 0L else (0xFFFFFFFFL shl (32 - bits)) and 0xFFFFFFFFL
            (ip and mask) == (net and mask)
        }
    }

    /** The computer's address when every server of the profile is SOCKS5 to a private IPv4 address; null otherwise. */
    fun homeServerOf(profileId: String, profileJson: String): HomeServer? {
        val root = runCatching { Json.parseToJsonElement(profileJson) as? JsonObject }.getOrNull() ?: return null
        val servers = (root["outbounds"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            .filter { it["server"] != null }
        if (servers.isEmpty()) return null
        val addresses = servers.map { outbound ->
            val type = outbound["type"]?.jsonPrimitive?.contentOrNull
            val server = outbound["server"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (type != "socks" || !isPrivateIpv4(server)) return null
            server to (outbound["server_port"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0)
        }
        return HomeServer(profileId, addresses.first().first, addresses.first().second)
    }

    /** The phone's login on the computer (the first SOCKS5 server of the profile): what [HomeComputerProbe] logs in with. */
    fun socksLoginOf(profileJson: String): Pair<String, String>? {
        val root = runCatching { Json.parseToJsonElement(profileJson) as? JsonObject }.getOrNull() ?: return null
        val socks = (root["outbounds"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            .firstOrNull { it["type"]?.jsonPrimitive?.contentOrNull == "socks" } ?: return null
        val user = socks["username"]?.jsonPrimitive?.contentOrNull.orEmpty()
        return if (user.isEmpty()) null else user to socks["password"]?.jsonPrimitive?.contentOrNull.orEmpty()
    }

    /**
     * How long to wait before the next return check after a return that did not hold (the phone went back and the computer
     * failed again within [HELD_MILLIS]): 1, 2, 4 … 30 minutes. A return that held, or a change of network, starts over.
     */
    fun nextReturnInterval(current: Long, returnedAt: Long, failedAt: Long): Long =
        if (returnedAt > 0 && failedAt - returnedAt in 0 until HELD_MILLIS) (current * 2).coerceAtMost(MAX_RETURN_INTERVAL_MILLIS)
        else MIN_RETURN_INTERVAL_MILLIS

    const val MIN_RETURN_INTERVAL_MILLIS = 60_000L
    const val MAX_RETURN_INTERVAL_MILLIS = 30 * 60_000L
    const val HELD_MILLIS = 5 * 60_000L

    fun isPrivateIpv4(address: String): Boolean {
        val ip = ipv4(address) ?: return false
        val a = (ip shr 24).toInt()
        val b = ((ip shr 16) and 0xFF).toInt()
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
    }

    private fun ipv4(text: String): Long? {
        val parts = text.trim().split('.')
        if (parts.size != 4) return null
        var value = 0L
        for (part in parts) {
            val n = part.toIntOrNull()?.takeIf { it in 0..255 && part.isNotEmpty() && part.length <= 3 } ?: return null
            value = (value shl 8) or n.toLong()
        }
        return value
    }
}
