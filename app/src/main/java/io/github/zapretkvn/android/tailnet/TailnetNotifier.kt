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

/** The notices of Tailscale: the login has ended, an app does not see the home devices. Both open the page, the VPN itself goes on. */
class TailnetNotifier(context: Context) {
    private val appContext = context.applicationContext

    fun loginEnded() = show(ID, "Войдите в Tailscale снова", "Домашние устройства не откроются, пока вы не войдёте. На сам VPN это не влияет.")

    fun appsOutside(labels: List<String>) = show(
        APPS_ID,
        if (labels.size == 1) "«${labels[0]}» не видит домашние устройства" else "Приложения не видят домашние устройства",
        (if (labels.size == 1) "Приложение идёт" else labels.take(3).joinToString() + (if (labels.size > 3) " и ещё ${labels.size - 3}" else "") + " идут") +
            " мимо VPN, а Tailscale работает внутри него. Нажмите, чтобы пустить к домашним устройствам. Обычный интернет не изменится.",
    )

    private fun show(id: Int, title: String, text: String) {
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
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(PendingIntent.getActivity(appContext, id, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        runCatching { manager.notify(id, notification) }
    }

    fun cancel() = cancel(ID)

    /** The person has answered the question of the page. */
    fun cancelApps() = cancel(APPS_ID)

    private fun cancel(id: Int) {
        appContext.getSystemService(NotificationManager::class.java)?.cancel(id)
    }

    private companion object {
        const val CHANNEL_ID = "tailscale"
        const val ID = 4103
        const val APPS_ID = 4104
    }
}
