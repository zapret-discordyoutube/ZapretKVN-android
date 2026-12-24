package io.github.zapretkvn.android.link

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** The way a profile goes through a PC: its SOCKS5 server and the login the PC gave this phone. */
internal data class PcLogin(val server: String?, val port: String?, val user: String?, val password: String?) {
    /** A login made by Zapret KVN for Windows ("PhoneShare.NewLogin"), not a proxy of the person. */
    val ofPc: Boolean get() = user?.startsWith("phone-") == true

    override fun toString() = "PcLogin" // never the password in a log

    companion object {
        /** Null: the profile is not one SOCKS server and nothing else; servers the person has added beside it are never replaced. */
        fun of(profile: String): PcLogin? = runCatching {
            Json.parseToJsonElement(profile).jsonObject["outbounds"]!!.jsonArray.map { it.jsonObject }.singleOrNull { "server" in it }?.takeIf { it.word("type") == "socks" }
                ?.let { PcLogin(it.word("server"), it.word("server_port"), it.word("username"), it.word("password")) }
        }.getOrNull()

        private fun JsonObject.word(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    }
}
