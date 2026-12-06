package app.orangedrop.android

import android.app.Application
import android.os.Build
import app.orangedrop.core.HostCoordinator
import app.orangedrop.core.FileKeyValueStore
import app.orangedrop.core.HostSettings
import app.orangedrop.core.MimeTypes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Process-wide owner of the session, so the activity and the foreground service share one server. */
class OrangeApplication : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var coordinator: HostCoordinator
        private set
    lateinit var controller: AndroidHostController
        private set

    override fun onCreate() {
        super.onCreate()
        val notifier = ReceivedNotifier(this)
        val prefs = getSharedPreferences("orangedrop", MODE_PRIVATE)
        val staging = (getExternalFilesDir(null) ?: filesDir).resolve("incoming").apply { mkdirs() }
        val settings = HostSettings(
            port = prefs.getInt("port", 8080),
            idleMinutes = prefs.getInt("idle", 15),
            saveDir = staging,
        )
        coordinator = HostCoordinator(
            scope = scope,
            initialSettings = settings,
            deviceName = deviceName(),
            store = FileKeyValueStore(filesDir.resolve("state")),
            persistSettings = { s -> prefs.edit().putInt("port", s.port).putInt("idle", s.idleMinutes).apply() },
            onFileReceived = { received ->
                val name = received.file.name
                val uri = MediaStoreExport.export(this, received)
                notifier.received(name, uri, MimeTypes.guess(name))
            },
        )
        controller = AndroidHostController(this, scope, coordinator)
    }

    private fun deviceName(): String {
        val maker = Build.MANUFACTURER.orEmpty().replaceFirstChar { it.uppercase() }
        val model = Build.MODEL.orEmpty()
        return if (model.startsWith(maker, ignoreCase = true)) model else "$maker $model".trim()
    }
}
