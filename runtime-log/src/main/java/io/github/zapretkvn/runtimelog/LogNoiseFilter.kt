package io.github.zapretkvn.runtimelog

/** Решает, что в журнал не пишется вовсе (владелец 2026-11-08: шум пусть отбрасывается, полезное сохраняется). */
fun interface LogNoiseFilter {
    fun isNoise(layer: LogLayer, level: Int, text: String): Boolean

    companion object {
        /** Пишется всё. */
        val None = LogNoiseFilter { _, _, _ -> false }

        /**
         * Только `TRACE connection: … upload/download closed`: по две строки на каждое закрытое
         * соединение, а сведений в них нет — длительность и так видна по строкам `outbound` и
         * по отсчётам трафика. Всё остальное, включая DEBUG и TRACE других видов, остаётся.
         */
        val Default = object : LogNoiseFilter {
            /** Texts of deprecation warnings already written once in this process. */
            private val deprecationSeen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

            override fun isNoise(layer: LogLayer, level: Int, text: String): Boolean {
                if (layer != LogLayer.Core) return false
                if (level >= TRACE_LEVEL && text.contains("connection: ") &&
                    (text.endsWith(" upload closed") || text.endsWith(" download closed"))
                ) return true
                // 2026-12-20 (584-server check on the owner's phone): every one-server probe starts its own Xray instance, and each start printed
                // the same «feature … is deprecated» warnings, 830 lines of 10 766 in eight minutes, each through the secret redactor. The text is
                // fixed by the Xray build, so the first occurrence of each is kept and the repeats are counted as filtered.
                if (level == WARN_LEVEL && text.contains(XRAY_WARNING) && text.contains("deprecated")) {
                    return !deprecationSeen.add(text.substringAfter(XRAY_WARNING))
                }
                return false
            }
        }

        private const val TRACE_LEVEL = 6
        private const val WARN_LEVEL = 3
        private const val XRAY_WARNING = "xray: [Warning] common/errors: "
    }
}
