package app.orangedrop.android

import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat

/** "Odebrano plik" notification; several files in a row are folded into one "Odebrano N plików". */
class ReceivedNotifier(private val context: Context) {
    private val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private var count = 0
    private var lastAt = 0L

    init {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Odebrane pliki", NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    @Synchronized
    fun received(name: String, uri: Uri?, mimeType: String) {
        val now = System.currentTimeMillis()
        count = if (now - lastAt < GROUP_WINDOW_MS) count + 1 else 1
        lastAt = now

        val open = if (count == 1 && uri != null) {
            // A single file: tapping opens it.
            val view = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, mimeType)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            PendingIntent.getActivity(context, 2, view, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        } else {
            val downloads = Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            PendingIntent.getActivity(context, 3, downloads, PendingIntent.FLAG_IMMUTABLE)
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (count == 1) "Odebrano plik" else "Odebrano $count plików")
            .setContentText(if (count == 1) name else "Folder Pobrane/OrangeDrop")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    private companion object {
        const val CHANNEL_ID = "received"
        const val NOTIFICATION_ID = 2
        const val GROUP_WINDOW_MS = 30_000L
    }
}
