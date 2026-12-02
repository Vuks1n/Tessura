package com.tessura.mobile.data

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.tessura.mobile.MainActivity

/** One-shot notifications ("sekiro is on DESKTOP-VUK"). The live progress one belongs to the keep-alive service. */
class Notifier(private val context: Context, private val store: AppStore) {
    init {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Tessura updates", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Finished transfers, failed parts, expired links and lost PCs"
            }
        )
    }

    /** [tag] keeps one notification per game and kind, so a retry updates it instead of stacking. */
    @SuppressLint("MissingPermission") // areNotificationsEnabled() covers the Android 13+ runtime permission
    fun post(kind: NotifyKind, tag: String, title: String, text: String) {
        val nm = NotificationManagerCompat.from(context)
        if (!store.notifyEnabled(kind) || !nm.areNotificationsEnabled()) return
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val icon = when (kind) {
            NotifyKind.DONE, NotifyKind.PART -> android.R.drawable.stat_sys_download_done
            else -> android.R.drawable.stat_notify_error
        }
        nm.notify(
            "$kind:$tag", 1,
            NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(icon)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
        )
    }

    fun clear(kind: NotifyKind, tag: String) = NotificationManagerCompat.from(context).cancel("$kind:$tag", 1)

    private companion object {
        const val CHANNEL = "tessura_events"
    }
}
