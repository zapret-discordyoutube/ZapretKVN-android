package io.github.zapretkvn.android.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Tells the core which outbounds reach a server of the person over TCP: their connections pass the server gate (core patch 0059).
 *
 * Owner 2026-12-25: «исправим запрет квн чтобы он не ддосил сервера». A program may open thousands of connections at once, and a phone without
 * a network repeats every request at once. The gate lets the first hundreds go as before and queues the rest; a silent server is asked by one
 * connection at a time. The numbers and the reasons stand in the core, common/servergate.
 */
internal object ServerGate {
    /** One TCP connection of a program is one connection to the server. Hysteria, TUIC and WireGuard keep a single UDP session; Naive has a gate of its own (patches 0042, 0046). */
    private val TYPES = setOf("vless", "vmess", "trojan", "shadowsocks", "socks", "http", "anytls", "shadowtls")

    fun mark(outbounds: JsonArray): JsonArray = JsonArray(
        outbounds.map { element ->
            val outbound = element as? JsonObject ?: return@map element
            val type = (outbound["type"] as? JsonPrimitive)?.content
            if (type !in TYPES) element else JsonObject(outbound + (FIELD to JsonPrimitive(true)))
        },
    )

    const val FIELD = "server_gate"
}
