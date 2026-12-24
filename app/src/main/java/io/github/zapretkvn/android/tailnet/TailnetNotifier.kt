package io.github.zapretkvn.android.tailnet

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.zapretkvn.android.MainActivity
import io.github.zapretkvn.android.R

/** «Войдите в Tailscale снова»: one notice when the login has ended. The VPN itself goes on. */
class TailnetNotifier(context: Context) {
    private val appContext = context.applicationContext

    fun loginEnded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Tailscale", NotificationManager.IMPORTANCE_DEFAULT))
        val open = Intent(appContext, MainActivity::class.java).apply {
            action = MainActivity.ACTION_OPEN_TAILSCALE
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val text = "Домашние устройства не откроются, пока вы не войдёте. На сам VPN это не влияет."
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn_notification)
            .setContentTitle("Войдите в Tailscale снова")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(PendingIntent.getActivity(appContext, ID, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        runCatching { manager.notify(ID, notification) }
    }

    fun cancel() {
        appContext.getSystemService(NotificationManager::class.java)?.cancel(ID)
    }

    private companion object {
        const val CHANNEL_ID = "tailscale"
        const val ID = 4103
    }
}
