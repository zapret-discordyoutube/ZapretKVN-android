package io.github.zapretkvn.android.ui.servers

import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.zapretkvn.android.ui.AppDependencies

/**
 * «Продлить» of an ended subscription, the same on Home and on «Подписки»: opens the payment in the bot, or the cabinet when the phone
 * has no Telegram, and looks once whether it was paid when the person comes back. No timer: a late payment is found when the app is
 * opened, the VPN connects or the scheduled refresh runs.
 */
@Composable
internal fun rememberRenewAction(deps: AppDependencies): (profileId: String, renew: RenewUi) -> Unit {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    var renewing by rememberSaveable { mutableStateOf<String?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val id = renewing ?: return@LifecycleEventEffect
        renewing = null
        deps.profiles.refreshNow(id)
    }
    return remember(deps, context, uriHandler) {
        { id, renew ->
            val telegram = context.packageManager.resolveActivity(Intent(Intent.ACTION_VIEW, Uri.parse("tg://resolve")), 0) != null
            val page = if (telegram || renew.webUrl.isEmpty()) renew.url else renew.webUrl
            if (runCatching { uriHandler.openUri(page) }.isSuccess) renewing = id
        }
    }
}
