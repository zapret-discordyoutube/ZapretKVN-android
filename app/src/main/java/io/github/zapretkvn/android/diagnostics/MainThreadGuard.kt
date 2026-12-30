package io.github.zapretkvn.android.diagnostics

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast

/** What follows a failure of the main thread, by how many there were within a minute. */
internal class MainFailurePolicy {
    enum class Step { Nothing, Reopen, Close, End }

    /** When, and whether it was a failure of a window that lives. */
    private val times = ArrayDeque<Pair<Long, Boolean>>()

    /** [replaced]: another window is already on its way, so the failing one is on its way out. */
    fun next(nowMillis: Long, failure: Throwable, replaced: Boolean = false): Step {
        while (times.isNotEmpty() && nowMillis - times.first().first > WITHIN_MILLIS) times.removeFirst()
        val living = !replaced && !ofAWindowThatIsGone(failure)
        times.addLast(nowMillis to living)
        return when {
            times.size > LIVES -> Step.End
            !living -> Step.Nothing
            times.count { it.second } <= REOPENS -> Step.Reopen
            else -> Step.Close
        }
    }

    /**
     * A window that failed while it was made is unknown to the app, yet Android still sends it its end, which fails once more («client record must not be
     * null», seen on Android 16). The same for a failure on the way out: either says nothing about the window opened instead.
     */
    private fun ofAWindowThatIsGone(failure: Throwable): Boolean = failure.stackTrace.any {
        it.methodName == "getActivityClientRecord" || it.methodName == "performDestroyActivity" || it.methodName == "handleDestroyActivity"
    }

    companion object {
        const val WITHIN_MILLIS = 60_000L

        /** A window that fails again and again is closed instead of flashing. */
        const val REOPENS = 2

        /** Beyond this the main thread itself does not work any more, and only a new process helps. */
        const val LIVES = 20
    }
}

/**
 * A failure of the window never ends the app and the VPN with it (owner 2026-12-30: «и приложение оба не падало никогда»).
 *
 * The messages of the main thread run in a loop of our own inside the system's one, so an exception of a message is caught before the system sees it.
 * A failed coroutine of the main thread does not leave the loop, it comes through [AppCrashStore.onMain]. Either way the state of the window is unknown,
 * so it is opened anew; the services and the core are not touched.
 */
class MainThreadGuard(
    private val app: Application,
    private val store: AppCrashStore,
    private val window: Class<out Activity>,
) {
    /** Living windows of the app; true = on the screen or on the way there. Main thread only. */
    private val windows = LinkedHashMap<Activity, Boolean>()
    private val policy = MainFailurePolicy()
    private var holding = false

    /** When a new window was asked for that has not come yet; 0 = none. Android goes on telling the failed one to show itself until then. */
    private var askedAt = 0L

    fun install() {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) { askedAt = 0; windows[activity] = true }
            override fun onActivityStarted(activity: Activity) { windows[activity] = true }
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) { windows[activity] = false }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) { windows.remove(activity) }
        })
        store.onMain = { holding && survive(it) }
        Handler(Looper.getMainLooper()).post(::hold)
    }

    private fun hold() {
        holding = true
        while (true) {
            try {
                Looper.loop()
                return
            } catch (failure: Throwable) {
                if (survive(failure)) continue
                holding = false
                throw failure
            }
        }
    }

    private fun survive(failure: Throwable): Boolean {
        val now = SystemClock.elapsedRealtime()
        val step = policy.next(now, failure, replaced = askedAt != 0L && now - askedAt < COMES_WITHIN_MILLIS)
        if (step == MainFailurePolicy.Step.End) return false
        runCatching { store.survived(Thread.currentThread().name, failure) }
        if (step == MainFailurePolicy.Step.Nothing) return true
        val shown = windows.values.any { it }
        if (step == MainFailurePolicy.Step.Reopen && shown && runCatching { reopen() }.isSuccess) {
            askedAt = now
            return true
        }
        windows.keys.toList().forEach { runCatching { it.finishAndRemoveTask() } }
        if (shown) runCatching { Toast.makeText(app, "Окно программы закрылось из-за ошибки.", Toast.LENGTH_LONG).show() }
        return true
    }

    private fun reopen() {
        app.startActivity(
            Intent(app, window)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                .putExtra(EXTRA_REOPENED, true),
        )
    }

    companion object {
        const val EXTRA_REOPENED = "reopened_after_failure"
        private const val COMES_WITHIN_MILLIS = 5_000L
    }
}
