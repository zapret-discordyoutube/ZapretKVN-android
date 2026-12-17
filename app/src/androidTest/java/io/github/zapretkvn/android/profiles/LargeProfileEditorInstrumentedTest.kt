package io.github.zapretkvn.android.profiles

import android.os.SystemClock
import android.util.Log
import android.widget.EditText
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.ui.JsonEditText
import java.io.FileInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Owner 2026-12-17 «JSON не даёт редактировать: открываю — зависает и крашит». The profile is built by the real importer from
 * the REAL test subscription body (`/data/local/tmp/kvn-test-sub-body`, `adb push`; without it the test skips), three times
 * over (840 servers, ~0.9 M characters: a person with several subscriptions). The old Compose field crashed at this size
 * (autofill sent the whole text over Binder: TransactionTooLargeException) and took 0.4-0.7 s per key already at a third of it.
 * The editor's field must take the text, keep the person's keys and answer a key within half a second (emulator; 0.07 s
 * measured at twice this size). Prints sizes and timings only.
 */
@RunWith(AndroidJUnit4::class)
class LargeProfileEditorInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8) }
        }

    @Test
    fun aBigRealProfileOpensAndTakesKeysWithoutFreezingOrCrashing() {
        val body = shell("cat /data/local/tmp/kvn-test-sub-body").trim()
        assumeTrue("no real subscription body on the device (adb push to /data/local/tmp/kvn-test-sub-body)", body.length > 100)
        val repeat = InstrumentationRegistry.getArguments().getString("repeat")?.toIntOrNull() ?: 3
        val servers = (ImportParser.parse(body, ProfileSource.Subscription) as ImportCandidate.Managed).servers
        val many = (1..repeat).flatMap { round -> servers.map { it.copy(displayName = "${it.displayName} $round", identityKey = "${it.identityKey}#$round") } }
        val text = ManagedProfileFactory.subscription(many)
        var value by mutableStateOf(text)
        var field: EditText? = null
        val start = SystemClock.elapsedRealtime()
        composeRule.setContent {
            MaterialTheme {
                AndroidView(
                    factory = { context -> JsonEditText.create(context) { value = it }.also { field = it } },
                    update = { JsonEditText.show(it, value, editable = true, wrap = false) },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        composeRule.waitForIdle()
        val opened = SystemClock.elapsedRealtime() - start
        composeRule.runOnUiThread { field!!.requestFocus(); field!!.setSelection(10); field!!.text.insert(10, "x") }
        composeRule.waitForIdle()
        val keyStart = SystemClock.elapsedRealtime()
        composeRule.runOnUiThread { field!!.text.insert(11, "y") }
        composeRule.waitForIdle()
        val key = SystemClock.elapsedRealtime() - keyStart
        Log.i("KVN-EDITOR", "servers=${many.size} chars=${text.length} open_ms=$opened key_ms=$key")
        assertEquals("the person's keys reach the editor state", text.substring(0, 10) + "xy" + text.substring(10), value)
        assertTrue("a key took $key ms on ${text.length} characters", key < 500)
    }
}
