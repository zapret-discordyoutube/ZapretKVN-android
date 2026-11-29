package io.github.zapretkvn.android.diagnostics

import android.content.Intent
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.zapretkvn.android.MainActivity
import io.github.zapretkvn.core.designsystem.PathTestButton
import io.github.zapretkvn.core.designsystem.ZapretTheme
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The real button in a real Compose host: the host-name tick is passed to the run, progress is shown, the button is idle again afterwards (a tap while running STOPS the run: see theSameButtonStopsARunningPass). */
@RunWith(AndroidJUnit4::class)
class PathTestButtonInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun tickIsPassedAndProgressIsShown() {
        val includeNames = AtomicBoolean(false)
        val calls = AtomicInteger()
        val allServers = AtomicBoolean(false)
        val shared = java.util.concurrent.atomic.AtomicReference<Intent?>(null)
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                ZapretTheme {
                    PathTestButton(
                        onRunPathTest = { include, every, onProgress ->
                            calls.incrementAndGet()
                            includeNames.set(include)
                            allServers.set(every)
                            onProgress(1, 3)
                            delay(1_500)
                            Intent(Intent.ACTION_SEND).apply { type = "text/plain" }
                        },
                        share = { shared.set(it) },
                    )
                }
            }
        }
        composeRule.onNodeWithText("Проверить соединение").assertExists()
        composeRule.onNodeWithTag("path-test-names").performClick()
        composeRule.onNodeWithTag("path-test-all").performClick()
        composeRule.onNodeWithTag("path-test").performClick()
        composeRule.waitUntil(5_000) { calls.get() == 1 }
        assertTrue("the owner's tick must reach the run", includeNames.get())
        composeRule.waitUntil(5_000) {
            runCatching { composeRule.onNodeWithText("Остановить · 1 из 3").assertExists() }.isSuccess
        }
        // The run ends, the log intent reaches the share step, and the button is idle again.
        composeRule.waitUntil(8_000) {
            runCatching { composeRule.onNodeWithText("Проверить соединение").assertExists() }.isSuccess
        }
        assertEquals(1, calls.get())
        assertTrue(includeNames.get())
        assertTrue("the all-servers tick must reach the run", allServers.get())
        assertEquals(Intent.ACTION_SEND, shared.get()?.action)
    }

    @Test
    fun theSameButtonStopsARunningPass() {
        val started = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                ZapretTheme {
                    PathTestButton(
                        onRunPathTest = { _, _, _ ->
                            started.set(true)
                            try {
                                delay(60_000)
                            } catch (stop: kotlinx.coroutines.CancellationException) {
                                cancelled.set(true)
                                throw stop
                            }
                            Intent(Intent.ACTION_SEND)
                        },
                        share = {},
                    )
                }
            }
        }
        composeRule.onNodeWithTag("path-test").performClick()
        composeRule.waitUntil(5_000) { started.get() }
        composeRule.onNodeWithText("Остановить проверку").assertExists()
        composeRule.onNodeWithTag("path-test").performClick()
        composeRule.waitUntil(5_000) { cancelled.get() }
        composeRule.waitUntil(5_000) {
            runCatching { composeRule.onNodeWithText("Проверить соединение").assertExists() }.isSuccess
        }
    }
}
