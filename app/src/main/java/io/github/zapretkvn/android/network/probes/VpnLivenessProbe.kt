package io.github.zapretkvn.android.network.probes

import io.github.zapretkvn.android.config.CheckSites
import io.github.zapretkvn.android.config.ManagedHealthProbe
import io.github.zapretkvn.android.diagnostics.VpnTestHooks
import io.github.zapretkvn.android.network.VpnNetworkProvider
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface LivenessResult {
    data class Alive(val endpoint: String, val elapsedMillis: Long) : LivenessResult

    data class Dead(val detail: String) : LivenessResult

    /** The check got no answer, but data comes through the line meanwhile ([io.github.zapretkvn.outage.LineVerdict]): it is alive. */
    data class Carries(val detail: String) : LivenessResult

    /** VPN-сеть Android недоступна: о сервере это ничего не говорит. */
    data object Unknown : LivenessResult
}

/**
 * Подтверждение живости текущего сервера перед автоматической сменой.
 *
 * Запрос идёт тем же маршрутом, что health-check подключения: хосты
 * [ManagedHealthProbe] у пакета приложения направлены в селектор, то есть в
 * сервер, выбранный прямо сейчас. Только generate_204 — политика узлов
 * отклоняет DoH и сервисы определения IP.
 *
 * Запросы идут внахлёст, каждый новый через [STAGGER_MILLIS], и ни один не обрывается до общего срока: повтор
 * лечит потерянный пакет и обрыв QUIC (Hysteria переподключается на следующем потоке), а медленной линии хватает
 * времени на первый обмен. До 0.7.40 запрос обрывался через 4 с и начинался заново: линия с кругом 1,3 с, живая и
 * с данными, не успевала ответить никогда и считалась мёртвой.
 */
class VpnLivenessProbe(
    private val vpnNetworks: VpnNetworkProvider,
) {
    internal suspend fun check(): LivenessResult {
        VpnTestHooks.consumeLivenessOverride()?.let { alive ->
            return if (alive) LivenessResult.Alive("test_override", 0) else LivenessResult.Dead("test_override")
        }
        val network = withTimeoutOrNull(NETWORK_WAIT_MILLIS) { vpnNetworks.awaitActive() }
            ?: return LivenessResult.Unknown
        if (runCatching { vpnNetworks.requireActive(network) }.isFailure) return LivenessResult.Unknown
        val failures = mutableListOf<String>()
        // Запросы — в отдельной области: HttpsURLConnection блокирующий, а резолв имени
        // через мёртвый DNS узла не ограничен connectTimeout. withTimeoutOrNull не прервал
        // бы такой вызов, и проверка растягивалась до ~27 с вместо бюджета; ожидание
        // await() отменяемо, зависший запрос заканчивается сам по своим тайм-аутам.
        val requests = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val result = try {
            withTimeoutOrNull(BUDGET_MILLIS) {
                val race = HealthProbeRace.firstSuccess(ManagedHealthProbe.endpoints, STAGGER_MILLIS) { endpoint ->
                    val started = System.nanoTime()
                    requests.async { request(network, endpoint.url) }.await()?.let { reason -> throw IOException(reason) }
                    (System.nanoTime() - started) / 1_000_000
                }
                when (race) {
                    is HealthProbeRace.Outcome.Success -> LivenessResult.Alive(race.candidate.code, race.value)
                    is HealthProbeRace.Outcome.AllFailed -> {
                        race.failures.forEach { (endpoint, error) -> failures += "${endpoint.code}:${error.message}" }
                        null
                    }
                }
            }
        } finally {
            requests.cancel()
        }
        return result ?: LivenessResult.Dead(failures.joinToString(" ").ifBlank { "timeout" })
    }

    /**
     * Whether the exit of the line is sick ([io.github.zapretkvn.outage.SickExit]): all sites of the check asked at once, and one that answers is not
     * enough, since such an exit answers for some addresses always.
     */
    internal suspend fun checkMost(): LivenessResult {
        val network = withTimeoutOrNull(NETWORK_WAIT_MILLIS) { vpnNetworks.awaitActive() } ?: return LivenessResult.Unknown
        if (runCatching { vpnNetworks.requireActive(network) }.isFailure) return LivenessResult.Unknown
        val requests = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val started = System.nanoTime()
            val asked = ManagedHealthProbe.endpoints.map { endpoint -> endpoint to requests.async { request(network, endpoint.url) } }
            val silent = asked.filterNot { (_, answer) ->
                val left = MOST_MILLIS - (System.nanoTime() - started) / 1_000_000
                withTimeoutOrNull(left.coerceAtLeast(1)) { answer.await() == null } == true
            }
            return if (silent.size >= CheckSites.silentOf(asked.size)) LivenessResult.Dead("sick_exit silent=" + silent.joinToString(",") { it.first.code }) else LivenessResult.Alive("most", (System.nanoTime() - started) / 1_000_000)
        } finally {
            requests.cancel()
        }
    }

    /** null — ответ получен; иначе короткое имя причины отказа. */
    private fun request(network: android.net.Network, url: String): String? {
        val connection = try {
            network.openConnection(URL(url)) as HttpsURLConnection
        } catch (error: IOException) {
            return error.javaClass.simpleName
        }
        return try {
            connection.connectTimeout = BUDGET_MILLIS.toInt()
            connection.readTimeout = BUDGET_MILLIS.toInt()
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Connection", "close")
            // over https any status is the word of the site itself: the line carried it there and back
            if (connection.responseCode > 0) null else "no_http"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            error.javaClass.simpleName
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val NETWORK_WAIT_MILLIS = 3_000L
        const val STAGGER_MILLIS = 2_000L
        const val BUDGET_MILLIS = 12_000L
        const val MOST_MILLIS = 10_000L
    }
}
