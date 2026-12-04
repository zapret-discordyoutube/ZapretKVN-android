package io.github.zapretkvn.android.vpn.runtime

import io.github.zapretkvn.android.config.RealSubscription
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Refresh-on-failure (vpnbot coordinator 2026-12-03): a line the service deleted since the session started is never picked as a replacement,
 * on the REAL profile of the test subscription; the current line stays usable (otherwise the planner would give up), and a new session clears the set.
 */
class RemovedLinesTest {
    @After
    fun clear() = RemovedLines.reset()

    @Test
    fun `a deleted line is never a replacement and the current line stays usable`() {
        RealSubscription.requireIt()
        val json = RealSubscription.vlessProfile
        val plan = FailoverPlanner.plan(json, emptyMap(), primaryGroupTag = null) ?: error("the real profile has no failover plan")
        val others = plan.targets.filter { it.id != plan.currentId && it.valid }
        assertTrue("the real profile needs at least two other lines", others.size >= 2)
        val gone = others.first().id
        assertTrue(gone in RemovedLines.outboundTags(json))
        RemovedLines.add(setOf(gone, plan.currentId))
        val after = FailoverPlanner.plan(json, emptyMap(), primaryGroupTag = null) ?: error("the plan vanished: the current line must stay valid")
        assertFalse("the deleted line is not a replacement", after.targets.single { it.id == gone }.valid)
        assertTrue("the current line stays usable", after.targets.single { it.id == after.currentId }.valid)
        assertTrue("other lines stay", after.targets.any { it.id != gone && it.id != after.currentId && it.valid })
        RemovedLines.reset()
        assertTrue(FailoverPlanner.plan(json, emptyMap(), primaryGroupTag = null)!!.targets.single { it.id == gone }.valid)
    }
}
