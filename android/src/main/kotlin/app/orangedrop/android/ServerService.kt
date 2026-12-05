package app.orangedrop.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import app.orangedrop.core.HostMode
import app.orangedrop.core.HostSnapshot
import app.orangedrop.core.ServerPhase
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Keeps the server alive while the app is in the background: foreground notification,
 * Wi-Fi lock and CPU wake lock. Stops itself as soon as the session ends.
 */
class ServerService : Service() {
    private var watcher: Job? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val orange get() = application as OrangeApplication

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(
            NOTIFICATION_ID,
            buildNotification(orange.coordinator.snapshot.value),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        acquireLocks()

        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        var sawSession = false
        watcher = orange.scope.launch {
            orange.coordinator.snapshot.collect { snap ->
                val busy = snap.phase != ServerPhase.STOPPED || snap.remote != null
                if (busy) sawSession = true
                if (sawSession && !busy) {
                    stopSelf()
                } else {
                    manager.notify(NOTIFICATION_ID, buildNotification(snap))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            orange.scope.launch { orange.coordinator.stop() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        watcher?.cancel()
        wifiLock?.takeIf { it.isHeld }?.release()
        wakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    private fun acquireLocks() {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "orangedrop:wifi").apply {
            setReferenceCounted(false)
            acquire()
        }
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "orangedrop:cpu").apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun createChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun buildNotification(snap: HostSnapshot): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, ServerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val remote = snap.remote
        val title = when {
            remote != null -> "Odbieranie plików"
            snap.mode == HostMode.SEND -> "Udostępnianie plików"
            snap.mode == HostMode.RECEIVE -> "Odbieranie plików"
            else -> "OrangeDrop"
        }
        val text = when {
            snap.requests.isNotEmpty() -> "Prośba o dostęp: " + snap.requests.first().label + ". Otwórz aplikację."
            remote != null -> if (remote.connecting) "Łączenie…" else "Połączono z " + remote.address
            snap.phase == ServerPhase.STARTING -> "Uruchamianie…"
            snap.status.url != null ->
                snap.status.url!!.removePrefix("http://") + " · połączone urządzenia: " + snap.status.connectedDevices
            else -> ""
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Zatrzymaj", stop)

        val transfer = snap.active.firstOrNull()
        val total = transfer?.totalBytes
        if (transfer != null && total != null && total > 0) {
            builder.setProgress(100, (transfer.doneBytes * 100 / total).toInt(), false)
        }
        return builder.build()
    }

    companion object {
        const val ACTION_STOP = "app.orangedrop.action.STOP"
        private const val CHANNEL_ID = "server"
        private const val NOTIFICATION_ID = 1
        private const val WAKE_LOCK_TIMEOUT_MS = 4L * 60 * 60 * 1000
    }
}
