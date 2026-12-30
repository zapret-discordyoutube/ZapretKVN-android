package io.github.zapretkvn.android.diagnostics

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A failed helper thread is told and the process goes on; a failure of the main thread goes to the system as before. */
class BackgroundFailureTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val before = Thread.getDefaultUncaughtExceptionHandler()

    @After
    fun restore() = Thread.setDefaultUncaughtExceptionHandler(before)

    @Test
    fun `only the main thread can end the app`() {
        val ended = CopyOnWriteArrayList<Throwable>()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> ended += error }
        val store = AppCrashStore(folder.root) { it.name == "main-of-the-app" }
        store.install()

        Thread({ throw InterruptedException() }, "early").apply { start(); join(60_000) }
        val told = CopyOnWriteArrayList<String>()
        store.onSurvived = { told += it.threadName }
        assertEquals("the failure before the reporter was there", listOf("early"), told.toList())
        val pool = Executors.newSingleThreadExecutor { Thread(it, "pool") }
        repeat(2) { pool.execute { error("a task") } }
        pool.shutdown()
        assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS))
        val until = System.nanoTime() + 60_000_000_000
        while (told.size < 3 && System.nanoTime() < until) Thread.sleep(20)
        assertEquals("the pool goes on with its next task", listOf("early", "pool", "pool"), told.toList())
        assertTrue("nobody ended the app", ended.isEmpty())
        assertNull("and it is no crash of an earlier run", store.read())

        Thread({ throw IllegalStateException("window") }, "main-of-the-app").apply { start(); join(60_000) }
        assertEquals(1, ended.size)

        store.onMain = { it.message == "window" }
        Thread({ throw IllegalStateException("window") }, "main-of-the-app").apply { start(); join(60_000) }
        assertEquals("the guard of the main thread took it", 1, ended.size)
        Thread({ throw IllegalStateException("given up") }, "main-of-the-app").apply { start(); join(60_000) }
        assertEquals(2, ended.size)
    }

    /** The stack Android 16 gave in the emulator on 2026-12-30: the end of a window that had failed while it was made. */
    @Test
    fun `the end of a window that is gone does not touch the new one`() {
        fun failure(vararg frames: Pair<String, String>) = IllegalStateException().apply {
            stackTrace = frames.map { StackTraceElement(it.first, it.second, "", 1) }.toTypedArray()
        }
        val item = "android.app.servertransaction.ActivityTransactionItem"
        val gone = failure(item to "getActivityClientRecord", item to "execute", "android.app.servertransaction.TransactionExecutor" to "executeNonLifecycleItem")
        val policy = MainFailurePolicy()
        assertEquals(MainFailurePolicy.Step.Reopen, policy.next(0, failure("MainActivity" to "onCreate")))
        repeat(5) { assertEquals(MainFailurePolicy.Step.Nothing, policy.next(600, gone)) }
        assertEquals("the new one is on its way", MainFailurePolicy.Step.Nothing, policy.next(650, failure("MainActivity" to "onResume"), replaced = true))
        assertEquals(MainFailurePolicy.Step.Reopen, policy.next(700, failure("MainActivity" to "onCreate")))
        assertEquals(MainFailurePolicy.Step.Close, policy.next(800, failure("MainActivity" to "onCreate")))
        assertEquals(MainFailurePolicy.Step.Nothing, policy.next(900, failure("android.app.ActivityThread" to "performDestroyActivity")))
    }

    @Test
    fun `a window that fails again and again is closed, and only a main thread that fails without end ends the app`() {
        val policy = MainFailurePolicy()
        val steps = (0 until 21).map { policy.next(it * 100L, IllegalStateException("window")) }
        assertEquals(List(2) { MainFailurePolicy.Step.Reopen } + List(18) { MainFailurePolicy.Step.Close } + MainFailurePolicy.Step.End, steps)
        assertEquals("a minute later it starts anew", MainFailurePolicy.Step.Reopen, policy.next(2_000L + MainFailurePolicy.WITHIN_MILLIS + 1, IllegalStateException("window")))
    }
}
