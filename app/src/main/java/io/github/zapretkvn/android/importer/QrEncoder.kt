package io.github.zapretkvn.android.importer

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import io.github.zapretkvn.android.ui.settings.QrMatrix

/** The text as a QR code; the margin belongs to the picture. */
fun qrMatrix(text: String): QrMatrix {
    val bits = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 0))
    return QrMatrix(bits.width, BooleanArray(bits.width * bits.height) { bits.get(it % bits.width, it / bits.width) })
}
