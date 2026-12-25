package io.github.zapretkvn.android.network.probes

import io.github.zapretkvn.android.vpn.LatencyFailure
import io.github.zapretkvn.android.vpn.LatencyProbeState
import io.github.zapretkvn.android.vpn.LatencySample
import io.github.zapretkvn.android.vpn.RuntimeOutboundItem
import org.junit.Assert.assertEquals
import org.junit.Test

class MassCheckPolicyTest {
    private val now = 10_000_000_000L
    private val minute = 60_000L
    private val wifi = "wifi:1"

    private fun item(tag: String, relay: LatencyProbeState, type: String = "vless") =
        RuntimeOutboundItem(tag, type, null, relay)

    private fun answered(minutesAgo: Long, network: String? = wifi) =
        LatencyProbeState.Success(LatencySample(100, now - minutesAgo * minute, network))

    private fun silent(minutesAgo: Long) =
        LatencyProbeState.Failed(LatencyFailure.NoResponse, null, now - minutesAgo * minute)

    @Test
    fun `a repeat press skips what answered or stayed silent less than ten minutes ago and continues with the rest`() {
        val items = listOf(
            item("a", answered(2)),
            item("b", silent(3)),
            item("c", LatencyProbeState.NotTested),
            item("d", answered(11)),
            item("e", silent(30)),
            item("f", LatencyProbeState.Stale(LatencySample(90, now - 2 * minute, "mobile:2"))),
        )
        val plan = MassCheckPolicy.plan(items, only = null, networkIdentity = wifi, nowEpochMillis = now)
        assertEquals(listOf("c", "d", "e", "f"), plan.tags)
        assertEquals(2, plan.skipped)
    }

    @Test
    fun `an answer taken on another network is not recent here`() {
        val items = listOf(item("a", answered(1, network = "mobile:2")), item("b", answered(1, network = null)))
        val plan = MassCheckPolicy.plan(items, null, wifi, now)
        assertEquals(listOf("a"), plan.tags)
        assertEquals(1, plan.skipped)
    }

    @Test
    fun `a subset check looks only at its own servers and nested groups are never probed`() {
        val items = listOf(
            item("a", answered(1)),
            item("b", LatencyProbeState.NotTested),
            item("c", LatencyProbeState.NotTested),
            item("group", LatencyProbeState.NotTested, type = "selector"),
        )
        val plan = MassCheckPolicy.plan(items, only = setOf("a", "b", "group"), networkIdentity = wifi, nowEpochMillis = now)
        assertEquals(listOf("b"), plan.tags)
        assertEquals(1, plan.skipped)
    }

    @Test
    fun `nothing is skipped on a first check`() {
        val items = (1..5).map { item("s$it", LatencyProbeState.NotTested) }
        val plan = MassCheckPolicy.plan(items, null, wifi, now)
        assertEquals(5, plan.tags.size)
        assertEquals(0, plan.skipped)
    }

    @Test
    fun `the summary says how many answered and hides what is empty`() {
        // the numbers of the report of 2026-12-25 (white lists: 6 of 23 answered)
        assertEquals(
            "Проверка закончена: ответили 6, не ответили 17. Пропущено 3: проверены меньше 10 минут назад",
            MassCheckPolicy.doneMessage(answered = 6, silent = 17, unsupported = 0, skipped = 3),
        )
        assertEquals("Проверка закончена: ответили 6, не ответили 17", MassCheckPolicy.doneMessage(6, 17, 0, 0))
    }
}
