package pw.fullvpn.android.vpn.openvpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build

object OpenVPN3Notification {
    private const val CHANNEL_ID = "teh_openvpn3"

    fun create(context: Context, text: String): Notification {
        val manager = context.getSystemService(NotificationManager::class.java)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "OpenVPN",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("TEH VPN")
                .setContentText(text)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("TEH VPN")
                .setContentText(text)
                .setOngoing(true)
                .build()
        }
    }
}
