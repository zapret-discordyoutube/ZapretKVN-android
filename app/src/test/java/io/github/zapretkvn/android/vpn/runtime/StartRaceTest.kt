package io.github.zapretkvn.android.vpn.runtime

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StartRaceTest {
    private fun answer(outcome: StartRace.Outcome<String>) = (outcome as StartRace.Outcome.Finished).result

    @Test
    fun `a line that answers in its head start is not raced`() = runBlocking {
        var asked = false
        val outcome = StartRace.run(1_000, { false }, { asked = true; "b" }) { "ok" }
        assertEquals("ok", answer(outcome).getOrThrow())
        assertEquals(false, asked)
    }

    @Test
    fun `a silent line is left only for a line that answered`() = runBlocking {
        var ended: Throwable? = null
        val outcome = StartRace.run(20, { false }, { "b" }) {
            try { awaitCancellation() } catch (error: Throwable) { ended = error; throw error }
        }
        assertEquals(StartRace.Outcome.Overtaken("b"), outcome)
        assertTrue(ended.toString(), ended is OvertakenBySpare)
    }

    @Test
    fun `nobody answers, the selected line keeps its time and wins late`() = runBlocking {
        val outcome = StartRace.run(20, { false }, { null }) { delay(150); "late" }
        assertEquals("late", answer(outcome).getOrThrow())
    }

    @Test
    fun `a slow line that has brought something back is not left`() = runBlocking {
        val outcome = StartRace.run(20, { true }, { "b" }) { delay(150); "slow" }
        assertEquals("slow", answer(outcome).getOrThrow())
    }

    @Test
    fun `its own failure is told as it is`() = runBlocking {
        val outcome = StartRace.run(20, { false }, { awaitCancellation() }) { delay(60); error("refused") }
        assertEquals("refused", answer(outcome).exceptionOrNull()?.message)
    }

    @Test
    fun `the first line that answers wins, a dead one is not waited for`() = runBlocking {
        val dead = CompletableDeferred<Boolean>()
        assertEquals("c", StartRace.firstAlive(listOf("a", "b", "c")) { if (it == "c") { delay(30); true } else if (it == "a") false else dead.await() })
        assertNull(StartRace.firstAlive(listOf("a", "b")) { false })
        assertNull(StartRace.firstAlive(emptyList()) { true })
    }
}
