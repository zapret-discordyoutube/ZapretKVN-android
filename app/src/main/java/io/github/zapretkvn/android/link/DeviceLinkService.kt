package io.github.zapretkvn.android.link

import android.app.AppOpsManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Process
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.zapretkvn.android.MainActivity
import io.github.zapretkvn.android.R
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.diagnostics.RuntimeLog

/** «Всегда доступен» (owner 2026-12-22): only keeps the process alive with a visible notification; the link itself is [DeviceLinkController]. Off by default. */
class DeviceLinkService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Связь с компьютером", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_vpn_notification)
            .setContentTitle("Телефон доступен компьютеру")
            .setContentText("Компьютер может включить на нём VPN и сменить сервер")
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED else 0
        try {
            ServiceCompat.startForeground(this, NOTIFICATION, notification, type)
        } catch (error: RuntimeException) {
            // the VPN consent was taken back while the service was on its way
            RuntimeLog.app(5, "устройства: служба не запущена: ${error.javaClass.simpleName}")
            stopSelf()
            return START_NOT_STICKY
        }
        (application as ZapretApplication).container // a process the system has restarted for this service
        return START_STICKY
    }

    companion object {
        private const val CHANNEL = "device-link"
        private const val NOTIFICATION = 1003

        fun start(context: Context) {
            // Android lets only an app with the VPN consent run a service of this type. Asked of AppOps: VpnService.prepare would end the VPN of another app.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val consent = context.getSystemService(AppOpsManager::class.java)?.unsafeCheckOpNoThrow("android:activate_vpn", Process.myUid(), context.packageName)
                if (consent != AppOpsManager.MODE_ALLOWED) return
            }
            runCatching { ContextCompat.startForegroundService(context, Intent(context, DeviceLinkService::class.java)) }
                .onFailure { RuntimeLog.app(5, "устройства: служба не запущена: ${it.javaClass.simpleName}") }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, DeviceLinkService::class.java))
        }
    }
}
