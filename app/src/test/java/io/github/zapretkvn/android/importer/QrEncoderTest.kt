package io.github.zapretkvn.android.importer

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.Assert.assertEquals
import org.junit.Test

class QrEncoderTest {
    @Test
    fun `a login link drawn as the page draws it is read back`() {
        for (link in listOf("https://login.tailscale.com/a/0123456789abcdef", "https://headscale.example.org/register/hskey-authreq-0123456789abcdefghijklmn")) {
            val matrix = qrMatrix(link)
            val side = (matrix.size + 8) * MODULE
            val pixels = IntArray(side * side) { i ->
                val x = i % side / MODULE - 4
                val y = i / side / MODULE - 4
                if (x in 0 until matrix.size && y in 0 until matrix.size && matrix.isDark(x, y)) 0x000000 else 0xFFFFFF
            }
            assertEquals(link, QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(side, side, pixels)))).text)
        }
    }

    private companion object {
        const val MODULE = 6
    }
}
