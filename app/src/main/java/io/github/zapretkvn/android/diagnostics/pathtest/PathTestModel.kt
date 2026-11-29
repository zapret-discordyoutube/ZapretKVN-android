package io.github.zapretkvn.android.diagnostics.pathtest

/**
 * "Check connection" path test (owner order 2026-11-29, see .memory/path-test-module-design.md).
 *
 * Rule from the owner: the test uses the SAME client code as the real connection. The ClientHello of the real client is
 * produced by the stock naive client (`libnaive.so`, Chromium's own network stack); this module never builds a hello of
 * its own and has no fingerprint variants. The platform TLS step is only a CONTROL (a different, real stack) that tells
 * "the network drops everything" from "only this client's look is dropped".
 */
enum class PathStep(val id: String) {
    Dns("dns"),
    Tcp("tcp"),

    /** The platform TLS stack (Conscrypt): a real stack that is not the client, used as a control. */
    PlatformTls("platform_tls"),

    /** The stock naive client started with the real flags and DUMMY credentials, one request through it. */
    RealClient("real_client"),
}

/** What came back for one attempt. Names are log vocabulary: keep them stable, owners hand these logs around. */
enum class PathOutcome(val id: String, val answered: Boolean) {
    /** DNS: addresses came back. TCP: connected. */
    Ok("ok", true),

    /** Platform TLS: handshake completed. */
    HandshakeOk("handshake_ok", true),

    /** Real client: the tunnel came up and the server answered the CONNECT (auth refused as expected for dummy credentials). */
    TunnelUp("tunnel_up", true),

    /** The peer answered with a TLS alert or an HTTP error before the handshake finished: it IS reachable. */
    Alert("alert", true),

    /** TCP is open, nothing at all came back before the deadline. */
    Silent("silent", false),
    Reset("reset", false),

    /** The peer closed the connection without an answer. */
    Closed("closed", false),
    Timeout("timeout", false),
    Refused("refused", false),
    Unreachable("unreachable", false),
    DnsFailed("dns_failed", false),

    /** The step could not run (no client binary, local error). Not evidence about the network. */
    NotRun("not_run", false),
}

data class PathAttempt(
    val step: PathStep,
    val outcome: PathOutcome,
    val millis: Long,
    /** Short machine detail, never a secret or an address: `bytes=517`, `ERR_TIMED_OUT`, `status=407`. */
    val detail: String = "",
    /** Wall clock, for the log. */
    val atEpochMillis: Long = 0L,
)

/** A host to test. [ref] is the masked stable id the diagnostics already use (`ep-…`); [host] is never logged unless asked. */
data class PathTarget(
    val ref: String,
    val host: String,
    val port: Int,
    val control: Boolean = false,
    /** Outbound type of the saved server (`naive`, `vless`, ...). Only `naive` has the real-client step in this release. */
    val kind: String = "",
)

data class PathTargetResult(
    val target: PathTarget,
    val attempts: List<PathAttempt>,
)

enum class PathVerdict(val id: String, val plain: String) {
    Ok("ok", "The connection reaches the server and the client's own handshake is answered."),
    DnsFailed("dns_failed", "The name does not resolve on this network."),
    TcpBlocked("tcp_blocked", "TCP to the server never opens: the network or the server drops the connection."),
    SilentAfterTcp(
        "silent_after_tcp",
        "TCP opens but nothing answers the handshake. The server's front is silent, or something on the path drops the hello.",
    ),
    ResetAfterTcp("reset_after_tcp", "TCP opens and the handshake is cut with a reset or a close: something on the path interferes."),
    Intermittent("intermittent", "Only some attempts are answered: an overloaded server or an unstable path, not a fixed rule."),
    FingerprintDependent(
        "fingerprint_dependent",
        "The platform TLS stack is answered but the real client is not (or the reverse): the look of the client's hello matters on this path.",
    ),
    ControlAlsoFails(
        "control_also_fails",
        "The control host fails too: the network on this device is the problem, not this server.",
    ),
    NotRun(
        "not_run",
        "The real-client step did not run for this server (only naive is covered in this release, or the client could not start), so only DNS and TCP are reliable here.",
    ),
}

data class PathHostVerdict(
    val target: PathTarget,
    val verdict: PathVerdict,
    /** Answered attempts of the real client over attempts run, e.g. 3 of 12. -1 when the step did not run. */
    val realAnswered: Int,
    val realTotal: Int,
    val platformAnswered: Int,
    val platformTotal: Int,
)

/** Everything that identifies the run, never secrets. */
data class PathTestEnvironment(
    val appName: String,
    val appVersion: String,
    val startedAtEpochMillis: Long,
    val timeZoneId: String,
    val networkType: String,
    val vpnActive: Boolean,
    val privateDnsMode: String,
    val clientBinary: String,
    val notes: List<String> = emptyList(),
)
