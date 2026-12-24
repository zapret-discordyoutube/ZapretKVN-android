package io.github.zapretkvn.devicelink

/** The ordinary Wi-Fi QR code (`WIFI:T:WPA;S:name;P:password;;`), which the PC shows for its hotspot: the scanner of the app takes it too. */
data class WifiCode(val name: String, val password: String) {
    companion object {
        private const val HEAD = "WIFI:"

        /** Null: not such a code, or one without a name. */
        fun parse(text: String): WifiCode? {
            if (!text.startsWith(HEAD, ignoreCase = true) || text.length > 500) return null
            val fields = HashMap<String, String>()
            val part = StringBuilder()
            var key: String? = null
            var at = HEAD.length
            while (at < text.length) {
                val c = text[at++]
                when {
                    c == '\\' && at < text.length -> part.append(text[at++])
                    c == ':' && key == null -> { key = part.toString().uppercase(); part.clear() }
                    c == ';' -> { key?.let { fields.putIfAbsent(it, part.toString()) }; key = null; part.clear() }
                    else -> part.append(c)
                }
            }
            return fields["S"]?.takeIf(String::isNotEmpty)?.let { WifiCode(it, fields["P"].orEmpty()) }
        }
    }
}
