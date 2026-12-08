package io.github.zapretkvn.android

import android.graphics.Bitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.diagnostics.RuntimeLog
import io.github.zapretkvn.android.vpn.VpnConnectionState
import io.github.zapretkvn.clientreports.DiagnosticsUpload
import io.github.zapretkvn.core.designsystem.DiagnosticUploadHook
import io.github.zapretkvn.runtimelog.LogLayer
import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The whole cycle of the diagnostics upload on a real Android build (zapret-kvn/next docs/design/diagnostics-upload.md): the failure card shows the install code, Settings › Диагностика
 * shows it too, and «Отправить диагностику» sends to the LIVE report intake and shows «Диагностика отправлена · KVN-…»; the admin lookup must then find that code. Opt-in
 * (`-e liveDiag 1`): it reaches the production intake, so ordinary device runs skip it. Screenshots go to the app's external files folder for the release review.
 */
@RunWith(AndroidJUnit4::class)
class DiagnosticsUploadLiveTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val container get() = (composeRule.activity.application as ZapretApplication).container

    private fun shot(name: String) {
        composeRule.waitForIdle()
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        val dir = composeRule.activity.getExternalFilesDir(null) ?: return
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun theButtonSendsToTheLiveIntakeAndTheCodeIsShownEverywhere() {
        assumeTrue("opt-in: -e liveDiag 1", InstrumentationRegistry.getArguments().getString("liveDiag") == "1")
        DiagnosticsUpload.enabled = true
        DiagnosticsUpload.liveForMillis = 75_000L; DiagnosticsUpload.lastLive = null   // the live tail closes within the test (part M+1, M+2, then final=true)
        DiagnosticUploadHook.upload = container::sendDiagnostics
        val code = container.clientReporter.installCode

        // the failure card: the code under «Отправить диагностику»
        composeRule.runOnUiThread {
            val token = container.vpnController.nextGeneration()
            container.vpnController.publish(token, VpnConnectionState.Error("Сервер не ответил"))
        }
        composeRule.waitUntil(15_000) { composeRule.onAllNodes(hasTestTag("vpn-error-install-code")).fetchSemanticsNodes().isNotEmpty() }
        // the app may reset a published state when its own controller settles: show the failure again until the code line stays on screen, then take the picture
        var pictured = false
        repeat(5) {
            if (pictured) return@repeat
            composeRule.runOnUiThread { val token = container.vpnController.nextGeneration(); container.vpnController.publish(token, VpnConnectionState.Error("Сервер не ответил")) }
            composeRule.waitUntil(10_000) { composeRule.onAllNodes(hasTestTag("vpn-error-install-code")).fetchSemanticsNodes().isNotEmpty() }
            composeRule.onNodeWithTag("vpn-error-install-code").performScrollTo(); composeRule.waitForIdle(); Thread.sleep(1500)
            if (composeRule.onAllNodes(hasTestTag("vpn-error-install-code")).fetchSemanticsNodes().isNotEmpty()) { shot("diag-home-error"); pictured = true }
        }

        // Settings › Дополнительно › Диагностика: the code card, then the button
        composeRule.onNode(hasText("Настройки") and hasClickAction()).performClick()
        composeRule.onNodeWithTag("settings-list").performScrollToNode(hasText("Дополнительно"))
        composeRule.onNode(hasText("Дополнительно") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(hasText("Диагностика") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNode(hasText("Диагностика") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(hasTestTag("diagnostics-install-code")).fetchSemanticsNodes().isNotEmpty() }
        shot("diag-settings-code")
        composeRule.onNodeWithTag("export-diagnostics").performClick()
        composeRule.waitUntil(90_000) { composeRule.onAllNodes(hasText("Диагностика отправлена", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        shot("diag-settings-sent")
        composeRule.onNode(hasText("Диагностика отправлена · $code", substring = true)).assertExists()
        android.util.Log.i("KvnDiagLive", "sent with code $code")

        // the live tail: new runtime-log lines go out every 30 s as parts of the same upload and the last one closes it; a refused part stops it with an error
        var i = 0
        while (DiagnosticsUpload.lastLive?.contains("final=true") != true && i < 60) { RuntimeLog.log(LogLayer.App, 4, "строка живого хвоста $i"); i++; Thread.sleep(2_500) }
        val live = DiagnosticsUpload.lastLive
        android.util.Log.i("KvnDiagLive", "live tail: $live")
        org.junit.Assert.assertTrue("the live tail did not close: $live", live?.contains("final=true") == true && live.endsWith("error=null"))
    }
}
