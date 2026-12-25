package io.github.zapretkvn.android.ui

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import io.github.zapretkvn.android.MainActivity
import io.github.zapretkvn.android.importer.qrMatrix
import io.github.zapretkvn.android.tailnet.TailnetDevice
import io.github.zapretkvn.android.tailnet.TailnetPhase
import io.github.zapretkvn.android.tailnet.TailnetState
import io.github.zapretkvn.android.ui.settings.DeviceUi
import io.github.zapretkvn.android.ui.settings.DevicesActions
import io.github.zapretkvn.android.ui.settings.DevicesScreen
import io.github.zapretkvn.android.ui.settings.DevicesUi
import io.github.zapretkvn.android.ui.settings.HomeAppUi
import io.github.zapretkvn.android.ui.settings.HotspotUi
import io.github.zapretkvn.android.ui.settings.RemoteUi
import io.github.zapretkvn.android.ui.settings.TailscaleActions
import io.github.zapretkvn.android.ui.settings.TailscaleScreen
import io.github.zapretkvn.android.ui.settings.TailscaleUi
import io.github.zapretkvn.core.designsystem.ZapretTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assume
import org.junit.Rule
import org.junit.Test

/** Pictures of states a clean emulator does not have: many apps to ask about, a PC whose server did not connect. Opt-in: `-e kvnShots 1`. */
class HomeDevicesShotsInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun manyAppsAndAFailedServer() {
        Assume.assumeTrue("opt-in: -e kvnShots 1", InstrumentationRegistry.getArguments().getString("kvnShots") == "1")
        val apps = listOf("Audiobooks", "Droid-ify", "Exploration Pro", "FlintNotes", "Home Panel", "Komi Store", "Mech test", "Reader", "Weather").map { HomeAppUi("com.example." + it.filter(Char::isLetter), it) }
        val tailscale = TailscaleUi(
            enabled = true, connected = true, loggedIn = true, askApps = apps,
            state = TailnetState(TailnetPhase.Running, selfName = "phone.home.test", selfAddress = "100.64.0.2", devices = listOf(TailnetDevice("homeserver.home.test", "100.64.0.1", true))),
        )
        val pc = DevicesUi(
            allowControl = true, always = false, devices = listOf(DeviceUi("a", "Компьютер", true, true)), searching = false, found = null, pairing = null, busy = false, message = null,
            remote = RemoteUi(
                name = "Компьютер", state = "VPN не подключился", server = "Нидерланды 2", speed = "Выберите другой сервер или попробуйте ещё раз", button = "Подключить VPN", turnsOff = false,
                allowed = true, usable = false, joining = false, through = false, share = true, hotspot = HotspotUi(true, false, null, null), servers = emptyList(),
            ),
            shareSummary = "Раздача VPN выключена", tailscaleSummary = "Подключено, других устройств в сети: 1",
        )
        for (dark in listOf(false, true)) {
            val theme = if (dark) "dark" else "light"
            show(dark) { TailscaleScreen(PaddingValues(vertical = 48.dp), tailscale, TailscaleActions({}, {}, {}, {}, { _, _ -> }, {}, {}, {}, {})) }
            save("$theme-tailscale-many-apps")
            composeRule.onNodeWithTag("tailscale-ask-all").performClick()
            save("$theme-tailscale-many-apps-all")
            val link = "https://login.tailscale.com/a/0123456789abcdef"
            val login = TailscaleUi(enabled = true, connected = true, state = TailnetState(TailnetPhase.NeedsLogin, loginUrl = link), loginCode = qrMatrix(link))
            show(dark) { TailscaleScreen(PaddingValues(vertical = 48.dp), login, TailscaleActions({}, {}, {}, {}, { _, _ -> }, {}, {}, {}, {})) }
            save("$theme-tailscale-login")
            composeRule.onNodeWithTag("tailscale-login-elsewhere").performClick()
            assertEquals("the code on the screen is read", link, read(save("$theme-tailscale-login-code")))
            show(dark) { DevicesScreen(PaddingValues(vertical = 48.dp), pc, DevicesActions({}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {})) }
            save("$theme-devices-failed")
        }
    }

    private fun show(dark: Boolean, content: @androidx.compose.runtime.Composable () -> Unit) {
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent { ZapretTheme(darkTheme = dark) { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { content() } } }
        }
        composeRule.waitForIdle()
        Thread.sleep(700)
    }

    /** What a camera would read from the screen. */
    private fun read(picture: Bitmap): String {
        val plain = picture.copy(Bitmap.Config.ARGB_8888, false)
        val pixels = IntArray(plain.width * plain.height).also { plain.getPixels(it, 0, plain.width, 0, 0, plain.width, plain.height) }
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(plain.width, plain.height, pixels))), mapOf(DecodeHintType.TRY_HARDER to true)).text
    }

    private fun save(name: String): Bitmap {
        composeRule.waitForIdle()
        Thread.sleep(500)
        val dir = File(composeRule.activity.getExternalFilesDir(null), "shots").apply { mkdirs() }
        val picture = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        File(dir, "$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return picture
    }
}
