package io.github.zapretkvn.android.importer

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.journeyapps.barcodescanner.CaptureActivity
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.ScanOptions

/** Intent-only scanner host. It is opened exclusively after an explicit user action. */
class QrCaptureActivity : CaptureActivity() {
    /** The window reaches under the system bars since Android 15: without this the hint lies on the gesture line. */
    override fun initializeContent(): DecoratedBarcodeView = super.initializeContent().apply {
        val side: View = statusView
        val gap = (HINT_GAP_DP * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(side) { view, insets ->
            view.setPadding(gap, 0, gap, gap + insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom)
            insets
        }
    }

    private companion object {
        const val HINT_GAP_DP = 16
    }
}

const val QR_PROMPT_IMPORT = "Наведите камеру на QR с профилем или ссылкой"
const val QR_PROMPT_COMPUTER = "Наведите на код компьютера или другого телефона"

/**
 * The only way to open the scanner. The library's own host is removed from the manifest, so `ScanOptions()` without
 * [QrCaptureActivity] ends in ActivityNotFoundException: «Устройства» did exactly that in 0.7.6-0.7.8 and every scan of
 * the computer's code crashed the app (intake 2026-12-24).
 */
fun qrScanOptions(prompt: String): ScanOptions = ScanOptions()
    .setCaptureActivity(QrCaptureActivity::class.java)
    .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
    .setPrompt(prompt)
    .setBeepEnabled(false)
    .setBarcodeImageEnabled(false)
    .setOrientationLocked(false)
