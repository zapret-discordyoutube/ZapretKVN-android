package io.github.zapretkvn.android.ui.settings

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.zapretkvn.android.BuildConfig
import io.github.zapretkvn.android.ui.AppDependencies
import io.github.zapretkvn.android.ui.AppNavigation
import io.github.zapretkvn.android.ui.AppPickerMode
import io.github.zapretkvn.android.vpn.VpnConnectionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The Android side of «Tailscale»: the browser for the login, the leave through the running core. */
@Composable
internal fun TailscaleRoute(deps: AppDependencies, nav: AppNavigation, padding: PaddingValues) {
    val settings by rememberUiSettings(deps)
    val vpnState by deps.vpn.state.collectAsStateWithLifecycle()
    val tailnet by deps.vpn.tailnet.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var strictDns by remember { mutableStateOf(strictPrivateDns(context)) }
    LifecycleResumeEffect(Unit) {
        strictDns = strictPrivateDns(context)
        onPauseOrDispose { }
    }
    TailscaleScreen(
        contentPadding = padding,
        ui = TailscaleUi(
            enabled = settings.tailscale,
            connected = vpnState is VpnConnectionState.Connected,
            state = tailnet,
            homeDomain = settings.tailscaleHomeDomain,
            homeDns = settings.tailscaleHomeDns,
            strictPrivateDns = strictDns,
            loggedIn = settings.tailscaleLoggedIn || tailnet.selfAddress.isNotEmpty(),
        ),
        actions = TailscaleActions(
            onEnabledChange = deps.profiles.settings::setTailscale,
            onLogin = { url -> openLogin(context, url, onFailed = { deps.vpn.publishMessage("Не нашлось браузера, чтобы открыть вход в Tailscale.") }) },
            onLogout = {
                scope.launch {
                    withContext(Dispatchers.IO) { deps.vpn.tailnetLogout?.invoke() }
                    deps.profiles.settings.resetTailscale(keepOn = false)
                }
            },
            onLoginAgain = { deps.profiles.settings.resetTailscale(keepOn = true) },
            onHomeNames = deps.profiles.settings::setTailscaleHomeNames,
            onApps = { nav.openAppPicker(AppPickerMode.VpnScope) },
        ),
    )
}

private fun strictPrivateDns(context: Context): Boolean =
    runCatching { Settings.Global.getString(context.contentResolver, "private_dns_mode") == "hostname" }.getOrDefault(false)

/** The link comes from the control server: nothing but a web page may be opened by it. */
private fun openLogin(context: Context, url: String, onFailed: () -> Unit) {
    val target = url.toUri()
    if (target.scheme != "https" && !(BuildConfig.DEBUG && target.scheme == "http")) return onFailed()
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, target).addCategory(Intent.CATEGORY_BROWSABLE)) }.onFailure { onFailed() }
}
