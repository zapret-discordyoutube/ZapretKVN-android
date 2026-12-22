package io.github.zapretkvn.android.ui.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import io.github.zapretkvn.android.link.DeviceLinkState
import io.github.zapretkvn.android.ui.AppDependencies
import io.github.zapretkvn.android.ui.UiSettings
import java.util.Locale
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray

/** The Android side of «Устройства»: the camera, the system's «add this network» window, the link itself. */
@Composable
internal fun DevicesRoute(deps: AppDependencies, padding: PaddingValues) {
    val link = deps.deviceLink
    val settings by rememberUiSettings(deps)
    val state by link.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var notice by remember { mutableStateOf<String?>(null) }
    LifecycleStartEffect(link) {
        link.setPageOpen(true)
        onStopOrDispose { link.setPageOpen(false) }
    }
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let { if (!link.pairByCode(it)) notice = "Это не код страницы «Устройства» на компьютере" }
    }
    val scan = { scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt("Наведите на QR-код на компьютере").setBeepEnabled(false).setOrientationLocked(false)) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scan() else notice = "Без камеры код не прочитать. Найдите компьютер в сети: кнопка «Найти в сети»"
    }
    val ui = remember(state, settings, notice) { devicesUi(state, settings).let { if (notice != null) it.copy(message = notice) else it } }
    DevicesScreen(
        contentPadding = padding,
        ui = ui,
        actions = DevicesActions(
            onAllowChange = deps.profiles.settings::setAllowDeviceControl,
            onAlwaysChange = deps.profiles.settings::setDeviceLinkAlways,
            onPick = link::pick,
            onForget = link::forget,
            onScan = { if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) scan() else camera.launch(Manifest.permission.CAMERA) },
            onSearch = link::search,
            onPair = { id -> state.found?.firstOrNull { it.id == id }?.let(link::pair) },
            onConfirm = link::confirmPairing,
            onReject = link::rejectPairing,
            onVpn = { on -> link.command(if (on) "vpn.on" else "vpn.off") },
            onServer = { id -> link.command("server.select", JsonObject(mapOf("server" to JsonPrimitive(id)))) },
            onPing = { link.command("ping.start") },
            onShare = { on -> link.command("share.set", JsonObject(mapOf("on" to JsonPrimitive(on)))) },
            onHotspot = { on -> link.command("hotspot.set", JsonObject(mapOf("on" to JsonPrimitive(on)))) },
            onJoinHotspot = { ui.remote?.hotspot?.let { joinNetwork(context, it) } },
            onUsePc = { link.usePc(deps.startVpn) },
            onMessageShown = { if (notice != null) notice = null else link.consumeMessage() },
        ),
    )
}

internal fun devicesUi(state: DeviceLinkState, settings: UiSettings): DevicesUi {
    val picked = state.peers.firstOrNull { it.id == state.picked }
    val remote = state.remote?.takeIf { picked != null && picked.id in state.online }
    return DevicesUi(
        allowControl = settings.allowDeviceControl,
        always = settings.deviceLinkAlways,
        devices = state.peers.map { DeviceUi(it.id, it.name, it.id in state.online, it.id == state.picked) },
        remote = remote?.let { remoteUi(picked!!.name, it, state) },
        searching = state.searching,
        found = state.found?.map { FoundUi(it.id, it.name, it.address) },
        pairing = state.pairing?.let { PairingUi(it.peerName, it.digits, it.confirmed) },
        busy = state.busy,
        message = state.message,
    )
}

private fun remoteUi(name: String, said: JsonObject, state: DeviceLinkState): RemoteUi {
    val vpn = said.word("vpn")
    val server = said["server"] as? JsonObject
    val current = server?.word("id")
    val hotspot = state.hotspot ?: said["hotspot"] as? JsonObject
    val subs = (state.servers?.get("subs") as? kotlinx.serialization.json.JsonArray).orEmpty().mapNotNull { it as? JsonObject }.associate { it.word("id") to it.word("name") }
    return RemoteUi(
        name = name,
        state = when (vpn) { "on" -> "VPN подключён"; "connecting" -> "Подключается…"; "stopping" -> "Отключается…"; else -> "VPN выключен" },
        server = server?.word("name").orEmpty().ifEmpty { "Сервер не выбран" },
        speed = if (vpn == "on") String.format(Locale.ROOT, "↓ %.1f · ↑ %.1f Мбит/с", state.downMbps, state.upMbps) else "",
        button = when (vpn) { "on" -> "Отключить VPN"; "connecting" -> "Отменить"; else -> "Подключить VPN" },
        turnsOff = vpn == "on" || vpn == "connecting",
        allowed = said.yes("control"),
        usable = vpn == "on",
        share = said.yes("share"),
        hotspot = HotspotUi(hotspot.yes("possible"), hotspot.yes("on"), hotspot.yes("vpn"), hotspot?.word("name")?.ifEmpty { null }, hotspot?.word("password")?.ifEmpty { null }),
        servers = state.servers?.get("servers")?.jsonArray?.mapNotNull { it as? JsonObject }?.map { s ->
            val ping = (s["ping"] as? JsonPrimitive)?.intOrNull ?: 0
            RemoteServerUi(s.word("id"), s.word("name"), listOf(s.word("proto"), subs[s.word("sub")].orEmpty(), if (ping in 1..9998) "$ping мс" else "").filter(String::isNotEmpty).joinToString(" · "), s.word("id") == current)
        }?.distinctBy { it.id }?.sortedByDescending { it.current },
    )
}

private fun JsonObject.word(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
private fun JsonObject?.yes(key: String): Boolean = (this?.get(key) as? JsonPrimitive)?.booleanOrNull == true

/** Android 11+: the system's own window «save this network?»; before it the person picks the network in the Wi-Fi settings and types the password shown here. */
private fun joinNetwork(context: Context, hotspot: HotspotUi) {
    val name = hotspot.name ?: return
    val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val network = WifiNetworkSuggestion.Builder().setSsid(name).setWpa2Passphrase(hotspot.password.orEmpty()).build()
        Intent(Settings.ACTION_WIFI_ADD_NETWORKS).putParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST, arrayListOf(network))
    } else {
        Intent(Settings.ACTION_WIFI_SETTINGS)
    }
    runCatching { context.startActivity(intent) }
}
