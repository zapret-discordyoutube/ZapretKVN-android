package io.github.zapretkvn.android.diagnostics

import android.net.VpnService
import io.github.zapretkvn.android.BuildConfig
import io.github.zapretkvn.android.engines.hysteria.HysteriaFailureCode
import io.github.zapretkvn.android.platform.VpnSystemPolicy
import java.net.DatagramSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Small lifecycle counters used by diagnostics and the Android lifecycle gate. */
internal object VpnRuntimeMetrics {
    private val sessions = AtomicInteger()
    private val libboxInstances = AtomicInteger()
    private val adapters = AtomicInteger()
    private val tunDescriptors = AtomicInteger()
    private val outerTunMtu = AtomicInteger()
    private val networkCallbacks = AtomicInteger()
    private val createdLibboxInstances = AtomicInteger()
    private val registeredNetworkCallbacks = AtomicInteger()
    private val uplinkTotal = AtomicLong()
    private val downlinkTotal = AtomicLong()
    private val trafficStatusUpdates = AtomicInteger()
    private val statusClients = AtomicInteger()
    private val logClients = AtomicInteger()
    private val speedMonitorClients = AtomicInteger()

    fun snapshot(): VpnRuntimeSnapshot = VpnRuntimeSnapshot(
        activeSessions = sessions.get(),
        activeLibboxInstances = libboxInstances.get(),
        activePlatformAdapters = adapters.get(),
        activeTunDescriptors = tunDescriptors.get(),
        outerTunMtu = outerTunMtu.get().takeIf { it > 0 },
        activeNetworkCallbacks = networkCallbacks.get(),
        activeStatusClients = statusClients.get(),
        activeLogClients = logClients.get(),
        activeSpeedMonitorClients = speedMonitorClients.get(),
    )

    fun sessionOpened() {
        uplinkTotal.set(0)
        downlinkTotal.set(0)
        trafficStatusUpdates.set(0)
        sessions.incrementAndGet()
    }
    fun sessionClosed() = sessions.decrementAndGet().requireNonNegative("session")
    fun libboxOpened() {
        createdLibboxInstances.incrementAndGet()
        libboxInstances.incrementAndGet()
    }
    fun libboxClosed() = libboxInstances.decrementAndGet().requireNonNegative("libbox")
    fun adapterOpened() = adapters.incrementAndGet()
    fun adapterClosed() = adapters.decrementAndGet().requireNonNegative("adapter")
    fun tunOpened(mtu: Int) {
        outerTunMtu.set(mtu)
        tunDescriptors.incrementAndGet()
    }
    fun tunClosed() {
        tunDescriptors.decrementAndGet().requireNonNegative("TUN")
        outerTunMtu.set(0)
    }
    fun callbackOpened() {
        registeredNetworkCallbacks.incrementAndGet()
        networkCallbacks.incrementAndGet()
    }
    fun callbackClosed() = networkCallbacks.decrementAndGet().requireNonNegative("callback")
    fun libboxCreationCount(): Int = createdLibboxInstances.get()
    fun callbackRegistrationCount(): Int = registeredNetworkCallbacks.get()
    fun updateTraffic(uplink: Long, downlink: Long) {
        uplinkTotal.set(uplink.coerceAtLeast(0))
        downlinkTotal.set(downlink.coerceAtLeast(0))
        trafficStatusUpdates.incrementAndGet()
    }
    fun trafficTotal(): Long = uplinkTotal.get() + downlinkTotal.get()
    fun trafficUpdateCount(): Int = trafficStatusUpdates.get()
    fun statusClientOpened() = statusClients.incrementAndGet()
    fun statusClientClosed() = statusClients.decrementAndGet().requireNonNegative("status client")
    /** Отдельный счётчик: status-клиент главной экрана остаётся «0 при скрытой главной». */
    fun speedMonitorClientOpened() = speedMonitorClients.incrementAndGet()
    fun speedMonitorClientClosed() =
        speedMonitorClients.decrementAndGet().requireNonNegative("speed monitor client")
    fun logClientOpened() = logClients.incrementAndGet()
    fun logClientClosed() = logClients.decrementAndGet().requireNonNegative("log client")

    private fun Int.requireNonNegative(resource: String) {
        check(this >= 0) { "Отрицательный lifecycle-счётчик: $resource." }
    }
}

internal data class VpnRuntimeSnapshot(
    val activeSessions: Int,
    val activeLibboxInstances: Int,
    val activePlatformAdapters: Int,
    val activeTunDescriptors: Int,
    val outerTunMtu: Int?,
    val activeNetworkCallbacks: Int,
    val activeStatusClients: Int,
    val activeLogClients: Int,
    /** CommandStatus «умной проверки» (раз в 5 с, только при включённой настройке). */
    val activeSpeedMonitorClients: Int = 0,
) {
    val isIdle: Boolean
        get() = this == Idle

    companion object {
        val Idle = VpnRuntimeSnapshot(0, 0, 0, 0, null, 0, 0, 0)
    }
}

/** Debug-only deterministic fault injection. R8 removes these branches from release. */
internal object VpnTestHooks {
    private val failProtect = AtomicBoolean(false)
    private val failAfterEstablish = AtomicBoolean(false)
    private val nextHealthSuccess = AtomicBoolean(false)
    private val nextHealthFailure = AtomicBoolean(false)
    private val nextBootstrapResolutionFailure = AtomicBoolean(false)
    private val nextDnsProbeFailures = AtomicInteger(0)
    private val nextHttpsProbeFailure = AtomicBoolean(false)
    private val nextCaptivePortal = AtomicBoolean(false)
    private val nextVpnSystemPolicy = AtomicReference<VpnSystemPolicy?>(null)
    private val nextHysteriaFailure = AtomicReference<HysteriaFailureCode?>(null)
    private val nextHysteriaReplacementFailure = AtomicBoolean(false)
    private val nextHysteriaFailureObserverConnectFailure = AtomicBoolean(false)
    private val nextHysteriaFailureObserverDisconnect = AtomicBoolean(false)
    private val effectiveRoutingTransform = AtomicReference<((String) -> String)?>(null)
    private val nextCoreHint = AtomicReference<HysteriaFailureCode?>(null)
    private val nextLivenessAlive = AtomicReference<Boolean?>(null)
    private val nextSwitchVerificationSuccess = AtomicBoolean(false)

    private val familyOf = AtomicReference<((String) -> Boolean)?>(null)

    /** Which servers carry IPv6, by tag, and a network that has it: an emulator has none. null = the real rows again. */
    fun rowsWithIpv6(rows: ((tag: String) -> Boolean)?) {
        check(BuildConfig.DEBUG)
        familyOf.set(rows)
    }

    fun rowIpv6(): ((String) -> Boolean)? = if (BuildConfig.DEBUG) familyOf.get() else null

    /** Следующая проверка кандидата после переключения селектора считается успешной. */
    fun succeedNextSwitchVerification() {
        check(BuildConfig.DEBUG)
        nextSwitchVerificationSuccess.set(true)
    }

    fun consumeSwitchVerificationSuccess(): Boolean =
        BuildConfig.DEBUG && nextSwitchVerificationSuccess.compareAndSet(true, false)

    /** После Connected: подсказка ядра об отказе текущего сервера (путь через пробу). */
    fun reportNextCoreHint(code: HysteriaFailureCode) {
        check(BuildConfig.DEBUG)
        nextCoreHint.set(code)
    }

    /** Результат следующей пробы живости сервера вместо реального запроса. */
    fun forceNextLivenessProbe(alive: Boolean) {
        check(BuildConfig.DEBUG)
        nextLivenessAlive.set(alive)
    }

    fun consumeCoreHint(): HysteriaFailureCode? =
        if (BuildConfig.DEBUG) nextCoreHint.getAndSet(null) else null

    fun consumeLivenessOverride(): Boolean? =
        if (BuildConfig.DEBUG) nextLivenessAlive.getAndSet(null) else null

    fun failNextProtect() {
        check(BuildConfig.DEBUG)
        failProtect.set(true)
    }

    fun failNextPostEstablish() {
        check(BuildConfig.DEBUG)
        failAfterEstablish.set(true)
    }

    fun succeedNextHealthCheck() {
        check(BuildConfig.DEBUG)
        nextHealthSuccess.set(true)
    }

    fun failNextHealthCheck() {
        check(BuildConfig.DEBUG)
        nextHealthFailure.set(true)
    }

    fun failNextBootstrapResolution() {
        check(BuildConfig.DEBUG)
        nextBootstrapResolutionFailure.set(true)
    }

    fun failNextDnsProbe() = failNextDnsProbes(1)

    /** Мёртвый внутренний DNS: столько DNS-проб подряд провалятся (повторы запуска тоже). */
    fun failNextDnsProbes(count: Int) {
        check(BuildConfig.DEBUG)
        nextDnsProbeFailures.set(count)
    }

    fun failNextHttpsProbe() {
        check(BuildConfig.DEBUG)
        nextHttpsProbeFailure.set(true)
    }

    fun reportNextNetworkAsCaptivePortal() {
        check(BuildConfig.DEBUG)
        nextCaptivePortal.set(true)
    }

    fun reportNextVpnSystemPolicy(alwaysOn: Boolean, lockdown: Boolean) {
        check(BuildConfig.DEBUG)
        nextVpnSystemPolicy.set(VpnSystemPolicy(true, alwaysOn, lockdown))
    }

    fun setEffectiveRoutingTransform(transform: (String) -> String) {
        check(BuildConfig.DEBUG)
        effectiveRoutingTransform.set(transform)
    }

    fun reportNextHysteriaFailure(code: HysteriaFailureCode) {
        check(BuildConfig.DEBUG)
        nextHysteriaFailure.set(code)
    }

    fun failNextHysteriaReplacement() {
        check(BuildConfig.DEBUG)
        nextHysteriaReplacementFailure.set(true)
    }

    fun failNextHysteriaFailureObserverConnect() {
        check(BuildConfig.DEBUG)
        nextHysteriaFailureObserverConnectFailure.set(true)
    }

    fun disconnectNextHysteriaFailureObserverAfterConnected() {
        check(BuildConfig.DEBUG)
        nextHysteriaFailureObserverDisconnect.set(true)
    }

    fun reset() {
        failProtect.set(false)
        failAfterEstablish.set(false)
        nextHealthSuccess.set(false)
        nextHealthFailure.set(false)
        nextBootstrapResolutionFailure.set(false)
        nextDnsProbeFailures.set(0)
        nextHttpsProbeFailure.set(false)
        nextCaptivePortal.set(false)
        nextVpnSystemPolicy.set(null)
        nextHysteriaFailure.set(null)
        nextHysteriaReplacementFailure.set(false)
        nextHysteriaFailureObserverConnectFailure.set(false)
        nextHysteriaFailureObserverDisconnect.set(false)
        effectiveRoutingTransform.set(null)
        nextCoreHint.set(null)
        nextLivenessAlive.set(null)
        nextSwitchVerificationSuccess.set(false)
    }

    fun transformEffectiveRouting(raw: String): String =
        if (BuildConfig.DEBUG) effectiveRoutingTransform.get()?.invoke(raw) ?: raw else raw

    fun protect(service: VpnService, fd: Int): Boolean =
        if (BuildConfig.DEBUG && failProtect.compareAndSet(true, false)) false else service.protect(fd)

    fun protect(service: VpnService, socket: DatagramSocket): Boolean =
        if (BuildConfig.DEBUG && failProtect.compareAndSet(true, false)) false else service.protect(socket)

    fun afterTunEstablished() {
        if (BuildConfig.DEBUG && failAfterEstablish.compareAndSet(true, false)) {
            error("Тестовая ошибка после создания TUN.")
        }
    }

    fun consumeHealthSuccessOverride(): Boolean =
        BuildConfig.DEBUG && nextHealthSuccess.compareAndSet(true, false)

    fun consumeHealthFailureOverride(): Boolean =
        BuildConfig.DEBUG && nextHealthFailure.compareAndSet(true, false)

    fun consumeBootstrapResolutionFailure(): Boolean =
        BuildConfig.DEBUG && nextBootstrapResolutionFailure.compareAndSet(true, false)

    fun consumeDnsProbeFailure(): Boolean =
        BuildConfig.DEBUG && nextDnsProbeFailures.getAndUpdate { if (it > 0) it - 1 else 0 } > 0

    fun consumeHttpsProbeFailure(): Boolean =
        BuildConfig.DEBUG && nextHttpsProbeFailure.compareAndSet(true, false)

    fun consumeCaptivePortalOverride(): Boolean =
        BuildConfig.DEBUG && nextCaptivePortal.compareAndSet(true, false)

    fun consumeVpnSystemPolicyOverride(): VpnSystemPolicy? =
        if (BuildConfig.DEBUG) nextVpnSystemPolicy.getAndSet(null) else null

    fun consumeHysteriaFailure(): HysteriaFailureCode? =
        if (BuildConfig.DEBUG) nextHysteriaFailure.getAndSet(null) else null

    fun consumeHysteriaReplacementFailure(): Boolean =
        BuildConfig.DEBUG && nextHysteriaReplacementFailure.compareAndSet(true, false)

    /** Инъекция отказа резервного сервера ещё не израсходована. */
    fun pendingHysteriaReplacementFailure(): Boolean =
        BuildConfig.DEBUG && nextHysteriaReplacementFailure.get()

    fun consumeHysteriaFailureObserverConnectFailure(): Boolean =
        BuildConfig.DEBUG && nextHysteriaFailureObserverConnectFailure.compareAndSet(true, false)

    fun consumeHysteriaFailureObserverDisconnect(): Boolean =
        BuildConfig.DEBUG && nextHysteriaFailureObserverDisconnect.compareAndSet(true, false)
}
