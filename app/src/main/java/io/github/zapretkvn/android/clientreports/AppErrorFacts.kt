package io.github.zapretkvn.android.clientreports

import io.github.zapretkvn.android.diagnostics.AppCrashRecord
import io.github.zapretkvn.android.diagnostics.AppProcessExitRecord
import io.github.zapretkvn.android.importer.FetchTrouble
import io.github.zapretkvn.clientreports.AppError
import io.github.zapretkvn.clientreports.AppErrors
import io.github.zapretkvn.clientreports.ReportChecks
import io.github.zapretkvn.clientreports.SubscriptionFact
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * The app's own failures as app errors (vpnbot «app_error live» 2026-11-20): codes and frames only. Nothing here reads
 * a message, a URL or an address; a subscription failure is named by its HTTP class or its transport error.
 */
internal object AppErrorFacts {
    /**
     * The newest uncaught crash of an earlier run: `crash:<Exception>` of the innermost cause, its frames innermost first.
     * After the first one the platform's frames are left out: a signature keeps three, and three of Android's own named no place.
     */
    fun crash(record: AppCrashRecord?): Pair<Long, AppError>? {
        record ?: return null
        val code = AppErrors.code("crash", record.rootType ?: record.exceptionType) ?: return null
        val stack = record.rootStack.ifEmpty { record.stack }
        val telling = stack.filterIndexed { index, frame -> index == 0 || !frame.platform }.takeIf { it.size > 1 } ?: stack
        val frames = telling.mapNotNull { AppErrors.frame(it.className + "." + it.methodName, it.lineNumber) }
            .take(AppErrors.MAX_FRAMES)
        return record.occurredAtEpochMillis to AppError(AppErrors.STEP_CRASH, code, frames)
    }

    /**
     * A native crash or an ANR of an earlier run (a Java crash comes from [crash] with its frames). The core's own words [go] name the place
     * better than the tombstone; they also stand alone, where Android keeps no exit record (before 11) or the app has ended once more since.
     */
    fun exit(
        record: AppProcessExitRecord?,
        native: io.github.zapretkvn.clientreports.NativeCrash? = null,
        go: io.github.zapretkvn.android.diagnostics.GoPanicRecord? = null,
    ): Pair<Long, AppError>? {
        if (go != null) {
            // The system writes the exit a moment after the text: one time for both, or the next start would tell the same crash again.
            val same = record?.takeIf { it.reason == "native_crash" && it.occurredAtEpochMillis - go.atMillis in 0..SAME_CRASH_MILLIS }?.occurredAtEpochMillis
            return (same ?: go.atMillis) to AppError(AppErrors.STEP_CRASH, "crash:native_crash", go.panic.where)
        }
        record ?: return null
        val reason = record.reason.takeIf { it == "native_crash" || it == "anr" } ?: return null
        return record.occurredAtEpochMillis to AppError(AppErrors.STEP_CRASH, "crash:$reason", if (reason == "native_crash") native?.where.orEmpty() else emptyList())
    }

    private const val SAME_CRASH_MILLIS = 60_000L

    /** A start that failed before any server was chosen: the app's own failure code (`VPN-120`, `DNS-110` …). */
    fun start(code: String): AppError? = AppErrors.code(if (code == "LOCAL_BIND_COLLISION") "port" else "start", if (code == "LOCAL_BIND_COLLISION") "bind" else code)
        ?.let { AppError(AppErrors.STEP_START, it) }

    /**
     * A start failure that carries only the app's own code (`VPN-200`, `DNS-101`, `CFG-…`): it says nothing about the
     * server, so it goes as an app error `start:<code>` and not as a server report (owner decision 2026-11-26, option b:
     * the report used to lose the code and read as «request / no_response» at 0 ms). A core code (`TARGET_*`, `LOCAL_*`)
     * or a lost network stays a server report.
     */
    fun startIsAppFailure(code: String, networkLost: Boolean): Boolean =
        !networkLost && ReportChecks.coreCodeOf(code).isEmpty()

    /** The VPN permission: `vpn_denied` (the dialog was refused) or `vpn_revoked` (another VPN took it). */
    fun permission(value: String): AppError? = AppErrors.code("perm", value)?.let { AppError(AppErrors.STEP_PERMISSION, it) }

    /** An update that failed: `update:<code>` from [io.github.zapretkvn.android.updates]. */
    fun update(value: String): AppError? = AppErrors.code("update", value)?.let { AppError(AppErrors.STEP_UPDATE, it) }

    /**
     * A subscription that could not be fetched: [status] the HTTP status when the server answered, else the transport
     * error. [ours] — the link answered with our service's header before; [route] — the way of the last try.
     */
    fun subscription(status: Int?, error: Throwable?, ours: Boolean, route: String, names: SubscriptionFact? = null): AppError? {
        val code = AppErrors.code("sub", if (status != null) http(status) else transport(error)) ?: return null
        val way = route.takeIf { it in AppErrors.ROUTES } ?: "direct"
        return AppError(AppErrors.STEP_SUBSCRIPTION, code, subscription = names?.copy(ours = ours, route = way) ?: SubscriptionFact(ours, way))
    }

    private fun http(status: Int) = when (status) {
        in 400..499 -> "http_4xx"
        in 500..599 -> "http_5xx"
        else -> "http_other"
    }

    /** The same from what the fetcher tells. The names go out for a subscription of our own service only. */
    fun subscription(trouble: FetchTrouble, ours: Boolean): AppError? = subscription(
        trouble.status, trouble.error, ours, trouble.route,
        SubscriptionFact(
            ours, trouble.route,
            host = if (ours) trouble.host else "",
            spare = if (ours) trouble.spare else "",
            spareHost = if (ours) trouble.spareHost else "",
            direct = trouble.direct?.let { transport(it) } ?: "skipped",
        ),
    )

    internal fun transport(error: Throwable?): String {
        val chain = generateSequence(error) { it.cause }.take(8).toList()
        val text = chain.joinToString(" ") { it.message.orEmpty() }
        return when {
            chain.any { it is SocketTimeoutException } || "ETIMEDOUT" in text -> "timeout"
            chain.any { it is UnknownHostException } -> "dns"
            chain.any { it is SSLException } -> "tls"
            chain.any { it is ConnectException || it is NoRouteToHostException } || "ECONNREFUSED" in text -> "refused"
            "ECONNRESET" in text || text.contains("reset", ignoreCase = true) -> "reset"
            chain.any { it is IOException } -> "unreachable"
            else -> "other"
        }
    }
}
