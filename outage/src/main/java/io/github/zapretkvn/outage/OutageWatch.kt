package io.github.zapretkvn.outage

/** Where a check of the server itself, past the tunnel, ended. */
enum class ServerCheck { NotPossible, NoConnection, NoHandshake, Answered }

/** What to do after a request through the tunnel. */
enum class OutageStep {
    /** Nothing changes. */
    None,

    /** The server is silent: hold back new connections to it, check it once, tell the person and the service. */
    Begin,

    /** It was dialled again after a check and still carries nothing: hold the connections back again, tell nobody twice. */
    HoldAgain,

    /** It carries data again: tell the person. */
    End,
}

/**
 * A server that dies under a WORKING connection (owner 2026-12-22: "in any such case say that the VPN does not work instead of
 * pouring errors, and wait until the server is back"). Pure rules: no clock, no network, no core, no screen; the caller passes the
 * time in milliseconds and carries out the answers. The Windows twin is `Kvn.Outage.OutageWatch`; both are held to the same cases,
 * `shared/outage-cases.json`. Not thread-safe: the runtime's actor owns it.
 */
class OutageWatch {
    var silent = false
        private set

    /** Checks planned since the silence began. */
    var checks = 0
        private set
    var nextCheckAt: Long? = null
        private set

    /**
     * The result of a request through the tunnel. [failingForMillis]: how long such requests have failed; [limitMillis]: how long
     * they may; [leaving]: the app is about to take another server, so there is nothing to wait for; [held]: new connections to the
     * server are held back now.
     */
    fun onTunnelRequest(
        answered: Boolean,
        trafficFlows: Boolean,
        failingForMillis: Long,
        limitMillis: Long,
        leaving: Boolean,
        held: Boolean,
    ): OutageStep {
        if (answered || trafficFlows) return if (reset()) OutageStep.End else OutageStep.None
        if (leaving) return OutageStep.None
        if (silent) return if (held) OutageStep.None else OutageStep.HoldAgain
        if (failingForMillis < limitMillis) return OutageStep.None
        silent = true
        checks = 0
        return OutageStep.Begin
    }

    fun planCheck(now: Long) {
        nextCheckAt = now + checkAfterMillis(checks++)
    }

    fun checkDue(now: Long): Boolean = silent && nextCheckAt?.let { now >= it } == true

    /**
     * The result of a due check: true = let the connections through again, the next request through the tunnel decides;
     * false = the next check is planned.
     */
    fun onCheck(result: ServerCheck, now: Long): Boolean {
        if (result == ServerCheck.Answered || result == ServerCheck.NotPossible || checks % REAL_TRY_EVERY == 0) return true
        planCheck(now)
        return false
    }

    /** Another server, or no connection: whatever was silent is over. True when something was. */
    fun reset(): Boolean {
        val was = silent
        silent = false
        checks = 0
        nextCheckAt = null
        return was
    }

    companion object {
        /**
         * At every such check the line is tried for real even if the server did not answer the check: some servers answer only the
         * core's own disguised handshake.
         */
        const val REAL_TRY_EVERY = 4

        /** The pause before check number [n] (from 0): 10, 20, 40 s, then a minute. */
        fun checkAfterMillis(n: Int): Long = when {
            n <= 0 -> 10_000L
            n == 1 -> 20_000L
            n == 2 -> 40_000L
            else -> 60_000L
        }
    }
}
