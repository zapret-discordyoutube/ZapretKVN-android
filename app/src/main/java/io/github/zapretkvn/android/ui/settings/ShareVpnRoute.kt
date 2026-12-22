package io.github.zapretkvn.android.ui.settings

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.journeyapps.barcodescanner.BarcodeEncoder
import io.github.zapretkvn.android.config.LanShareOptions
import io.github.zapretkvn.android.network.HomeNetworkAddress
import io.github.zapretkvn.android.ui.AppDependencies
import io.github.zapretkvn.android.ui.lanShareOpenPort
import io.github.zapretkvn.android.vpn.VpnConnectionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.long

/** The Android side of «Раздать VPN»: the address, the QR picture, the clipboard and the core's list of devices (asked when the page opens and by the button). */
@Composable
internal fun ShareVpnRoute(deps: AppDependencies, padding: PaddingValues) {
    val settings by rememberUiSettings(deps)
    val vpnState by deps.vpn.state.collectAsStateWithLifecycle()
    val connected = vpnState is VpnConnectionState.Connected
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf<String?>(null) }
    var devices by remember { mutableStateOf<List<ShareDevice>?>(null) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    fun refresh() {
        scope.launch {
            val (place, found) = withContext(Dispatchers.IO) {
                HomeNetworkAddress.current()?.hostAddress to
                    if (connected) lanDevices(deps.vpn.inboundDevices(LanShareOptions.TAG), deps.vpn.inboundDevices(LanShareOptions.OPEN_TAG)) else null
            }
            address = place
            devices = found
            now = System.currentTimeMillis()
        }
    }
    LaunchedEffect(connected, settings.lanShare, settings.lanShareOpen) { refresh() }
    LifecycleResumeEffect(Unit) {
        refresh()
        onPauseOrDispose { }
    }
    val ui = ShareUi(
        enabled = settings.lanShare,
        connected = connected,
        address = address,
        port = settings.lanSharePort,
        openPort = settings.lanShareOpenPort,
        user = settings.lanShareUser,
        password = settings.lanSharePassword,
        open = settings.lanShareOpen,
        devices = devices,
    )
    val link = ui.link
    val qr = remember(link) {
        link?.let { runCatching { BarcodeEncoder().encodeBitmap(it, BarcodeFormat.QR_CODE, 720, 720, mapOf(EncodeHintType.MARGIN to 1)).asImageBitmap() }.getOrNull() }
    }
    ShareVpnScreen(
        contentPadding = padding,
        ui = ui,
        qr = qr,
        nowMillis = now,
        onEnabledChange = deps.profiles.settings::setLanShare,
        onOpenChange = deps.profiles.settings::setLanShareOpen,
        onRenewLogin = deps.profiles.settings::renewLanShareLogin,
        onCopy = { label, value, secret -> copy(context, label, value, secret) },
        onRefreshDevices = ::refresh,
    )
}

/** The two answers of the core as one list: the live devices first, then the last seen. A device on both ports is shown once, by the port it used last. */
internal fun lanDevices(withLogin: String, open: String): List<ShareDevice> =
    (parseDevices(withLogin, withoutPassword = false) + parseDevices(open, withoutPassword = true))
        .sortedWith(compareByDescending<ShareDevice> { it.active }.thenByDescending { it.lastSeenMillis }.thenBy { it.address })
        .distinctBy { it.address }

private fun parseDevices(json: String, withoutPassword: Boolean): List<ShareDevice> = if (json.isBlank()) emptyList() else runCatching {
    Json.parseToJsonElement(json).jsonArray.map { element ->
        val device = element.jsonObject
        ShareDevice(
            address = device.getValue("ip").jsonPrimitive.content,
            active = device.getValue("active").jsonPrimitive.int > 0,
            lastSeenMillis = device.getValue("last").jsonPrimitive.long,
            withoutPassword = withoutPassword,
        )
    }
}.getOrDefault(emptyList())

private fun copy(context: Context, label: String, value: String, secret: Boolean) {
    val clip = ClipData.newPlainText(label, value)
    if (secret) {
        // Android 13+ shows the copied text on the screen: not a password.
        val key = if (Build.VERSION.SDK_INT >= 33) ClipDescription.EXTRA_IS_SENSITIVE else "android.content.extra.IS_SENSITIVE"
        clip.description.extras = PersistableBundle().apply { putBoolean(key, true) }
    }
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(clip)
}
