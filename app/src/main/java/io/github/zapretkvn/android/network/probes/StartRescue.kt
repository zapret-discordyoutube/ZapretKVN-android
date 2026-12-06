package io.github.zapretkvn.android.network.probes

/**
 * Start rescue of a NaiveProxy line whose server is answering (vpnbot/owner 2026-12-05 «everything should open»; Windows 0.9.22).
 *
 * Field 2026-12-06 (vpnbot client reports since 14:00Z): NaiveProxy starts on Android failed the start check in 30 % of attempts
 * (101 of 120 with the health check timing out at 5-16 s), Windows on the same servers 5 %; the tunnel probes of those failed
 * attempts answered right after. Reproduced on the emulator with a slowed path and DNS «Secure»: a live first line was declared
 * silent at 5.0 s (`cancelled=server_silent`) after two 2.5 s DNS timeouts through the cold tunnel, while the next line connected.
 *
 * The stock NaiveProxy client answers a CONNECT only after its whole session to the server is up, which on a slow path takes
 * longer than the owner's 5 s fast failover; «upload went through» therefore comes too late (measured: nothing at 5 s). The signal
 * is one layer down: core patch 0040 marks the naive outbound when its loopback forwarder gets the first byte back from the real
 * server (its TLS answer). A TCP connect alone would not do: a transparent proxy on the path accepts it for a dead host too
 * (measured with blackhole.webpagetest.org). A line whose server answered keeps the whole cold budget and is never called silent;
 * a line without that signal keeps the 5 s cap. Only naive outbounds report it.
 */
internal object StartRescue {
    private val ANSWER_REPORTED_BY = setOf("naive")

    /** Whether this outbound type reports that its server answered (core patch 0040). */
    fun appliesTo(outboundType: String?): Boolean = outboundType?.trim()?.lowercase() in ANSWER_REPORTED_BY
}
