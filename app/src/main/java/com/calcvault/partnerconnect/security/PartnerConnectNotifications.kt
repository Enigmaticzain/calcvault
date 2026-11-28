package com.calcvault.partnerconnect.security

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.calcvault.partnerconnect.ui.PartnerConnectActivity

/**
 * PartnerConnectNotifications
 *
 * Visible status for Partner Connect: pairing changes, live session state,
 * permission transitions and security alerts. Content is intentionally
 * generic on lock screens (no private partner content in notifications).
 */
class PartnerConnectNotifications private constructor(private val context: Context) {

    companion object {
        private const val CHANNEL_PARTNER = "partner_connect_status"
        private const val CHANNEL_SECURITY = "partner_connect_security"
        private const val ID_STATUS = 3101
        private const val ID_SECURITY = 3102

        @Volatile
        private var instance: PartnerConnectNotifications? = null

        fun getInstance(context: Context): PartnerConnectNotifications =
            instance ?: synchronized(this) {
                instance ?: PartnerConnectNotifications(context.applicationContext).also { instance = it }
            }
    }

    private val manager: NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_PARTNER,
                    "Partner Connect",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_SECURITY,
                    "Partner Connect Security",
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }
    }

    private fun contentIntent(): PendingIntent {
        val intent = Intent(context, PartnerConnectActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(context, 0, intent, flags)
    }

    /** Ongoing, silent indicator shown while a live session is active. */
    fun showLiveSessionIndicator(sessionType: String): Notification {
        val notification = NotificationCompat.Builder(context, CHANNEL_PARTNER)
            .setSmallIcon(android.R.drawable.presence_audio_online)
            .setContentTitle("Partner Connect session active")
            .setContentText(sessionType)
            .setOngoing(true)
            .setContentIntent(contentIntent())
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .build()
        manager.notify(ID_STATUS, notification)
        return notification
    }

    fun cancelLiveSessionIndicator() {
        manager.cancel(ID_STATUS)
    }

    fun notifyPairingChanged(message: String) {
        val notification = NotificationCompat.Builder(context, CHANNEL_SECURITY)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("Partner pairing changed")
            .setContentText(message)
            .setContentIntent(contentIntent())
            .setAutoCancel(true)
            .build()
        manager.notify(ID_SECURITY, notification)
    }

    fun notifySecurityAlert(title: String, message: String) {
        val notification = NotificationCompat.Builder(context, CHANNEL_SECURITY)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(message)
            .setContentIntent(contentIntent())
            .setAutoCancel(true)
            .build()
        manager.notify(ID_SECURITY + 1, notification)
    }

    fun notifyPermissionChange(capability: String, phase: String) {
        val notification = NotificationCompat.Builder(context, CHANNEL_SECURITY)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("Partner Connect permission updated")
            .setContentText("$capability: $phase")
            .setContentIntent(contentIntent())
            .setAutoCancel(true)
            .build()
        manager.notify(ID_SECURITY + 2, notification)
    }
}
