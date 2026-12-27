package io.github.zapretkvn.clientreports

/**
 * What the person is told about a failed line (owner order 2026-12-03 via the vpnbot coordinator: «show whether the
 * server broke or the internet»; owner decision: split by sensitivity, «everything is checked on the server anyway»).
 * The app decides at once ONLY what reveals nothing about how blocks are told apart: no internet at all, the core did
 * not start, the key was refused. Everything else is first the neutral «server did not answer, we are checking» with the
 * stage the core stopped at; then vpnbot's verdict for the report replaces it with the full text (the rules stay private
 * on the server, owner 2026-11-19). The codes go into the report as `notice` / `notice_stage`. Same codes, stages and
 * words as Windows `FailureNotice`.
 */
data class Notice(val code: String, val stage: String, val text: String)

object FailureNotice {
    const val NO_INTERNET = "no_internet"
    const val CORE_FAILED = "core_failed"
    const val KEY_REFUSED = "key_refused"
    const val SERVER_SILENT = "server_silent"
    const val VERDICT = "verdict"
    const val NONE = "none"
    val CODES = setOf(NO_INTERNET, CORE_FAILED, KEY_REFUSED, SERVER_SILENT, VERDICT, NONE)

    /** The stage the core stopped at, in the contract's step words, from the core's own code. */
    fun stageOf(facts: AttemptFacts): String {
        if (facts.handshakeSilent) return "handshake"
        if (facts.trafficFailed) return "request"
        return when (ReportChecks.coreCodeOf(facts.coreCode)) {
            "TARGET_NETWORK_TIMEOUT", "TARGET_CONNECTION_REFUSED", "TARGET_DESTINATION_UNREACHABLE" -> "connect"
            "TARGET_TLS_INTERNAL", "TARGET_TLS_REJECTED", "TARGET_TLS_UNKNOWN_AUTHORITY", "TARGET_PIN_MISMATCH" -> "handshake"
            "TARGET_AUTH_REJECTED", "TARGET_OBFS_REJECTED" -> "auth"
            "TARGET_CONNECTION_CLOSED" -> "tunnel"
            else -> ""
        }
    }

    private fun stageWords(stage: String): String = when (stage) {
        "resolve" -> "поиск адреса сервера"
        "connect" -> "подключение к серверу"
        "handshake" -> "защищённое соединение TLS"
        "auth" -> "проверка ключа"
        "tunnel" -> "туннель через сервер"
        "request" -> "передача данных через сервер"
        else -> ""
    }

    /** [checks]: the probes that ran (the neutral site of the path check proves the person's own internet); [verdictText]: vpnbot's text, when it has come. */
    fun of(line: String, facts: AttemptFacts, checks: Map<String, ReportCheck>, verdictText: String?): Notice {
        val name = if (line.isNotEmpty()) "«$line»: " else ""
        val code = AttemptOutcome.coreCode(facts)
        val neutral = checks["control_neutral"]
        // «unknown»: the check did not run (no address of the site, no road), so it proves nothing and nothing is claimed from it (owner 2026-12-25).
        val notChecked = neutral?.result == ReportChecks.UNKNOWN
        if (code == ReportChecks.NETWORK_LOST || (neutral != null && neutral.result != ReportChecks.ANSWERED && !notChecked)) {
            return Notice(NO_INTERNET, "connect", name + "нет интернета у вас: не открывается и обычный сайт мимо VPN. Проверьте подключение к сети.")
        }
        if (code.startsWith("LOCAL_")) return Notice(CORE_FAILED, "", name + "приложение не смогло запустить ядро на этом устройстве. Сервер тут ни при чём.")
        if (code == "TARGET_AUTH_REJECTED") return Notice(KEY_REFUSED, "auth", name + "сервер не принял ключ. Обновите подписку; если не поможет, ключ отозван или устарел.")
        val stage = stageOf(facts)
        if (!verdictText.isNullOrBlank()) return Notice(VERDICT, stage, name + verdictText.trim())
        val where = if (facts.handshakeSilent) "рукопожатие с сервером WireGuard" else stageWords(stage)
        return Notice(SERVER_SILENT, stage, name + "сервер не ответил" + (if (where.isNotEmpty()) " (этап: $where)" else "") + "." +
            (if (notChecked) " Проверить вашу сеть не удалось." else "") + " Проверяем на сервере, в чём причина…")
    }
}
