package io.github.zapretkvn.android.vpn.runtime

import io.github.zapretkvn.android.engines.failover.FailoverTarget
import io.github.zapretkvn.android.engines.failover.LatencyHint
import io.github.zapretkvn.android.engines.hysteria.HysteriaFailureCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PathSupervisorTest {
    private var now = 1_000L
    private val supervisor = PathSupervisor { now }

    private fun plan(current: String, type: String = "vless", vararg ids: String = arrayOf("a", "b", "c")) =
        FailoverPlan("proxy", current, type, ids.map { FailoverTarget(it, valid = true) })

    private fun timeout(tag: String, type: String = "vless") =
        PathHint(tag, type, HysteriaFailureCode.TARGET_NETWORK_TIMEOUT)

    @Test
    fun `single log line only probes, never switches`() {
        val decision = supervisor.onHint(timeout("a")) { plan("a") }
        assertTrue(decision is PathDecision.Probe)
        assertTrue(supervisor.busy)
    }

    @Test
    fun `alive probe is a false alarm and mutes the server`() {
        val probe = supervisor.onHint(timeout("a")) { plan("a") } as PathDecision.Probe
        val result = supervisor.onProbeResult(probe.episode, alive = true, plan("a"), emptyMap())
        assertTrue(result is PathDecision.Ignore)
        assertFalse(supervisor.busy)
        // Повтор той же строки через 10 с не запускает новую пробу.
        now += 10_000
        assertTrue(supervisor.onHint(timeout("a")) { plan("a") } is PathDecision.Ignore)
        now += PathSupervisor.FALSE_ALARM_MUTE_MILLIS
        assertTrue(supervisor.onHint(timeout("a")) { plan("a") } is PathDecision.Probe)
    }

    /** Emulator, 2026-12-28: a server died under a slow download; the data that was still on its way kept the line, and the next sign was not looked at for a minute. */
    @Test
    fun `data without an answer keeps the server and does not hide the next sign`() {
        val probe = supervisor.onHint(timeout("a")) { plan("a") } as PathDecision.Probe
        assertTrue(supervisor.onProbeResult(probe.episode, alive = true, plan("a"), emptyMap(), carries = true) is PathDecision.Ignore)
        assertFalse(supervisor.busy)
        assertTrue(supervisor.onHint(timeout("a")) { plan("a") } is PathDecision.Ignore)
        now += 15_000 // three empty windows of the older rule
        val next = supervisor.onHint(timeout("a")) { plan("a") } as PathDecision.Probe
        assertTrue(supervisor.onProbeResult(next.episode, alive = false, plan("a"), emptyMap()) is PathDecision.Switch)
    }

    @Test
    fun `dead probe switches to best latency candidate`() {
        val probe = supervisor.onHint(timeout("a")) { plan("a") } as PathDecision.Probe
        val hints = mapOf("b" to LatencyHint(300, false), "c" to LatencyHint(80, false))
        val decision = supervisor.onProbeResult(probe.episode, alive = false, plan("a"), hints)
        assertEquals(PathDecision.Switch(probe.episode, "proxy", "a", "c"), decision)
    }

    @Test
    fun `hints about a non-selected server are ignored`() {
        assertTrue(supervisor.onHint(timeout("b")) { plan("a") } is PathDecision.Ignore)
        assertTrue(supervisor.onHint(timeout("a")) { null } is PathDecision.Ignore)
    }

    @Test
    fun `hints are coalesced while an episode runs`() {
        supervisor.onHint(timeout("a")) { plan("a") }
        assertTrue(supervisor.onHint(timeout("a")) { plan("a") } is PathDecision.Ignore)
    }

    @Test
    fun `failed replacement means network-wide failure and stops ping-pong`() {
        val probe = supervisor.onHint(timeout("a")) { plan("a") } as PathDecision.Probe
        val switch = supervisor.onProbeResult(probe.episode, false, plan("a"), emptyMap()) as PathDecision.Switch
        supervisor.onSwitchResult(switch.episode, committed = false)
        assertFalse(supervisor.busy)
        now += 30_000
        assertTrue(supervisor.onHint(timeout("a")) { plan("a") } is PathDecision.Ignore)
        now += PathSupervisor.NETWORK_WIDE_HOLD_MILLIS
        assertTrue(supervisor.onHint(timeout("a")) { plan("a") } is PathDecision.Probe)
    }

    @Test
    fun `stale lines right after a commit are fenced`() {
        val probe = supervisor.onHint(timeout("a")) { plan("a") } as PathDecision.Probe
        val switch = supervisor.onProbeResult(probe.episode, false, plan("a"), emptyMap()) as PathDecision.Switch
        supervisor.onSwitchResult(switch.episode, committed = true)
        assertTrue(supervisor.onHint(timeout("b")) { plan("b") } is PathDecision.Ignore)
        now += PathSupervisor.COMMIT_FENCE_MILLIS
        assertTrue(supervisor.onHint(timeout("b")) { plan("b") } is PathDecision.Probe)
    }

    @Test
    fun `dead server is not offered as candidate during cooldown`() {
        val first = supervisor.onHint(timeout("a")) { plan("a") } as PathDecision.Probe
        val switch = supervisor.onProbeResult(first.episode, false, plan("a"), emptyMap()) as PathDecision.Switch
        assertEquals("b", switch.toId)
        supervisor.onSwitchResult(switch.episode, committed = true)
        now += PathSupervisor.COMMIT_FENCE_MILLIS
        val second = supervisor.onHint(timeout("b")) { plan("b") } as PathDecision.Probe
        val next = supervisor.onProbeResult(second.episode, false, plan("b"), emptyMap()) as PathDecision.Switch
        assertEquals("c", next.toId)
    }

    @Test
    fun `switch rate is limited per window`() {
        val ids = arrayOf("a", "b", "c", "d", "e")
        var current = "a"
        repeat(PathSupervisor.MAX_SWITCHES_PER_WINDOW) {
            val probe = supervisor.onHint(timeout(current)) { plan(current, "vless", *ids) } as PathDecision.Probe
            val switch = supervisor.onProbeResult(probe.episode, false, plan(current, "vless", *ids), emptyMap())
                as PathDecision.Switch
            supervisor.onSwitchResult(switch.episode, committed = true)
            current = switch.toId
            now += PathSupervisor.COMMIT_FENCE_MILLIS
        }
        val probe = supervisor.onHint(timeout(current)) { plan(current, "vless", *ids) } as PathDecision.Probe
        assertTrue(
            supervisor.onProbeResult(probe.episode, false, plan(current, "vless", *ids), emptyMap())
                is PathDecision.Ignore,
        )
    }

    @Test
    fun `a dead server without a candidate keeps the tunnel and waits, whatever its protocol`() {
        for (type in listOf("hysteria2", "vless", "naive")) {
            val alone = PathSupervisor { now }
            val probe = alone.onHint(timeout("a", type)) { plan("a", type, "a") } as PathDecision.Probe
            val decision = alone.onProbeResult(probe.episode, false, plan("a", type, "a"), emptyMap())
            assertEquals(type, PathDecision.Ignore(PathSupervisor.REASON_NO_CANDIDATE), decision)
        }
    }

    @Test
    fun `while the server is waited for, a line that comes back is taken`() {
        val ids = arrayOf("a", "b")
        supervisor.markDead(listOf("b"))
        val probe = supervisor.onHint(timeout("a")) { plan("a", "vless", *ids) } as PathDecision.Probe
        assertTrue(supervisor.onProbeResult(probe.episode, false, plan("a", "vless", *ids), emptyMap()) is PathDecision.Ignore)
        assertFalse(supervisor.spareReady(plan("a", "vless", *ids), emptyMap()))
        now += PathSupervisor.DEAD_SERVER_COOLDOWN_MILLIS
        assertTrue(supervisor.spareReady(plan("a", "vless", *ids), emptyMap()))
        val decision = supervisor.onConfirmedFailure(plan("a", "vless", *ids), emptyMap())
        assertEquals("b", (decision as PathDecision.Switch).toId)
    }

    @Test
    fun `security failure terminates hysteria only`() {
        val tls = PathHint("a", "hysteria2", HysteriaFailureCode.TARGET_TLS_REJECTED)
        assertTrue(supervisor.onHint(tls) { plan("a", "hysteria2") } is PathDecision.Terminate)
        val vless = PathHint("a", "vless", HysteriaFailureCode.TARGET_TLS_REJECTED)
        assertTrue(supervisor.onHint(vless) { plan("a") } is PathDecision.Ignore)
    }

    @Test
    fun `stale probe results are ignored after abandon`() {
        val probe = supervisor.onHint(timeout("a")) { plan("a") } as PathDecision.Probe
        supervisor.abandon()
        assertTrue(supervisor.onProbeResult(probe.episode, false, plan("a"), emptyMap()) is PathDecision.Ignore)
    }

    @Test
    fun `server changed during probe cancels the episode`() {
        val probe = supervisor.onHint(timeout("a")) { plan("a") } as PathDecision.Probe
        assertTrue(supervisor.onProbeResult(probe.episode, false, plan("b"), emptyMap()) is PathDecision.Ignore)
        assertFalse(supervisor.busy)
    }

    @Test
    fun `record-only and unknown codes never probe`() {
        val closed = PathHint("a", "vless", HysteriaFailureCode.TARGET_CONNECTION_CLOSED)
        assertTrue(supervisor.onHint(closed) { plan("a") } is PathDecision.Ignore)
    }

    @Test
    fun `servers that failed the startup check are not offered until cooldown ends`() {
        supervisor.markDead(listOf("a", "b"))
        assertEquals(listOf("d"), supervisor.candidates(plan("c", ids = arrayOf("a", "b", "c", "d")), emptyMap()).map { it.id })
        now += PathSupervisor.DEAD_SERVER_COOLDOWN_MILLIS
        assertEquals(
            listOf("a", "b", "d"),
            supervisor.candidates(plan("c", ids = arrayOf("a", "b", "c", "d")), emptyMap()).map { it.id },
        )
    }

    /** Архив 0.5.48 (2026-11-14 10:19): уйдя с titiru (мёртвый кластер) и упав на пробе, замена по пингу вернула titiru. */
    @Test
    fun `a server with a dead YouTube cluster is offered last but not excluded`() {
        val hints = mapOf("titiru" to LatencyHint(140, false), "horologium" to LatencyHint(300, false), "tiraru" to LatencyHint(900, false))
        val withTitiru = plan("tiraru", ids = arrayOf("titiru", "horologium", "tiraru"))
        assertEquals(listOf("titiru", "horologium"), supervisor.candidates(withTitiru, hints).map { it.id })
        supervisor.avoidForYoutube("titiru")
        assertEquals(listOf("horologium", "titiru"), supervisor.candidates(withTitiru, hints).map { it.id })
        // единственный кандидат остаётся, даже если помечен
        assertEquals(listOf("titiru"), supervisor.candidates(plan("a", ids = arrayOf("titiru", "a")), hints).map { it.id })
        now += PathSupervisor.YOUTUBE_AVOID_MILLIS
        assertEquals(listOf("titiru", "horologium"), supervisor.candidates(withTitiru, hints).map { it.id })
        supervisor.avoidForYoutube("titiru")
        supervisor.reset()
        assertEquals(listOf("titiru", "horologium"), supervisor.candidates(withTitiru, hints).map { it.id })
    }

    @Test
    fun `deadServerIds lists confirmed dead servers until the cooldown ends`() {
        supervisor.markDead(listOf("a", "b"))
        assertEquals(setOf("a", "b"), supervisor.deadServerIds())
        now += PathSupervisor.DEAD_SERVER_COOLDOWN_MILLIS
        assertEquals(emptySet<String>(), supervisor.deadServerIds())
    }

    @Test
    fun `startup ranks candidates exactly like the supervisor`() {
        val plan = plan("a")
        val hints = mapOf("c" to LatencyHint(millis = 40, failed = false), "b" to LatencyHint(millis = null, failed = true))
        assertEquals(listOf("c"), PathSupervisor.rank(plan, hints).map { it.id })
        assertEquals(supervisor.candidates(plan, hints), PathSupervisor.rank(plan, hints))
    }

    @Test
    fun `dead server without replacement reports an unrecovered reason`() {
        val probe = supervisor.onHint(timeout("a")) { plan("a", "vless", "a") } as PathDecision.Probe
        val decision = supervisor.onProbeResult(probe.episode, false, plan("a", "vless", "a"), emptyMap())
        assertTrue((decision as PathDecision.Ignore).reason in PathSupervisor.DEAD_UNRECOVERED_REASONS)
    }

    @Test
    fun `switch rate limit reports an unrecovered reason`() {
        val ids = arrayOf("a", "b", "c", "d", "e")
        var current = "a"
        repeat(PathSupervisor.MAX_SWITCHES_PER_WINDOW) {
            val probe = supervisor.onHint(timeout(current)) { plan(current, "vless", *ids) } as PathDecision.Probe
            val switch = supervisor.onProbeResult(probe.episode, false, plan(current, "vless", *ids), emptyMap())
                as PathDecision.Switch
            supervisor.onSwitchResult(switch.episode, committed = true)
            current = switch.toId
            now += PathSupervisor.COMMIT_FENCE_MILLIS
        }
        val probe = supervisor.onHint(timeout(current)) { plan(current, "vless", *ids) } as PathDecision.Probe
        val decision = supervisor.onProbeResult(probe.episode, false, plan(current, "vless", *ids), emptyMap())
        assertEquals(PathSupervisor.REASON_SWITCH_RATE_LIMIT, (decision as PathDecision.Ignore).reason)
    }

    @Test
    fun `smart switches share the automation budget with failover`() {
        val ids = arrayOf("a", "b", "c")
        repeat(PathSupervisor.MAX_SWITCHES_PER_WINDOW) {
            supervisor.recordExternalSwitch()
            now += PathSupervisor.COMMIT_FENCE_MILLIS
        }
        val probe = supervisor.onHint(timeout("a")) { plan("a", "vless", *ids) } as PathDecision.Probe
        val decision = supervisor.onProbeResult(probe.episode, false, plan("a", "vless", *ids), emptyMap())
        assertEquals(PathSupervisor.REASON_SWITCH_RATE_LIMIT, (decision as PathDecision.Ignore).reason)
    }

    @Test
    fun `external switch fences stale hints like a committed failover`() {
        supervisor.recordExternalSwitch()
        val decision = supervisor.onHint(timeout("a")) { plan("a") }
        assertTrue(decision is PathDecision.Ignore)
    }

    @Test
    fun `false alarm and stale probe are not unrecovered failures`() {
        val alive = supervisor.onHint(timeout("a")) { plan("a") } as PathDecision.Probe
        val ignored = supervisor.onProbeResult(alive.episode, true, plan("a"), emptyMap()) as PathDecision.Ignore
        assertFalse(ignored.reason in PathSupervisor.DEAD_UNRECOVERED_REASONS)
        val stale = supervisor.onProbeResult(alive.episode, false, plan("a"), emptyMap()) as PathDecision.Ignore
        assertFalse(stale.reason in PathSupervisor.DEAD_UNRECOVERED_REASONS)
    }

    @Test
    fun `passive stall alarm goes through the same single probe and is muted after a false alarm`() {
        // Подозрение детектора приходит как обычная подсказка о таймауте текущего сервера.
        val probe = supervisor.onHint(timeout("a")) { plan("a") }
        assertTrue(probe is PathDecision.Probe)
        // Пока проба идёт, вторая тревога не запускает ещё одну.
        assertTrue(supervisor.onHint(timeout("a")) { plan("a") } is PathDecision.Ignore)
        supervisor.onProbeResult((probe as PathDecision.Probe).episode, true, plan("a"), emptyMap())
        now += 5 * 60_000L
        assertTrue(supervisor.onHint(timeout("a")) { plan("a") } is PathDecision.Probe)
    }
}
