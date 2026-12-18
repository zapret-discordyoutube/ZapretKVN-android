package io.github.zapretkvn.android.ui.servers

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import io.github.zapretkvn.android.importer.PhoneSendServer

/**
 * «С телефона»: a QR code of a page on the home network; the phone opens it, pastes the link and sends it here (Android TV, owner
 * 2026-12-18, «как в хаппе»). The page lives while this dialog is open (at most [PhoneSendServer.LIFETIME_MS]).
 */
@Composable
internal fun PhoneSendDialog(onDismiss: () -> Unit, onText: (String) -> Unit) {
    var url by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    val qr = remember(url) {
        url?.let { runCatching<Bitmap> { BarcodeEncoder().encodeBitmap(it, BarcodeFormat.QR_CODE, 640, 640) }.getOrNull() }
    }
    DisposableEffect(Unit) {
        val main = Handler(Looper.getMainLooper())
        val server = PhoneSendServer(onText = { text -> main.post { onText(text) } })
        Thread {
            val started = runCatching { server.start() }.getOrNull()
            main.post { if (started == null) failed = true else url = started }
        }.start()
        onDispose { server.stop() }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Отправить с телефона") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                when {
                    failed -> Text("Устройство не подключено к домашней сети (Wi-Fi или кабель): телефону не к чему подключиться. Подключите сеть и откройте снова.")
                    url == null -> Text("Открываю страницу в домашней сети…")
                    else -> {
                        Text("Отсканируйте код камерой телефона, подключённого к той же сети. На открывшейся странице вставьте ссылку подписки или ключ и нажмите «Отправить».")
                        qr?.let {
                            Box(Modifier.background(Color.White, RoundedCornerShape(12.dp)).padding(10.dp)) {
                                Image(it.asImageBitmap(), contentDescription = "QR-код страницы для отправки ссылки", modifier = Modifier.size(240.dp))
                            }
                        }
                        Text("Или откройте в браузере телефона:", style = MaterialTheme.typography.bodySmall)
                        Text(url.orEmpty(), style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                        Text("Страница работает 10 минут и только в домашней сети.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } },
    )
}
