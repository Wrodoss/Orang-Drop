package app.orangedrop.android

import android.app.Application
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.core.content.ContextCompat
import app.orangedrop.core.FileSource
import app.orangedrop.core.FolderScanner
import app.orangedrop.core.TextShare
import app.orangedrop.core.HostCoordinator
import app.orangedrop.core.HostMode
import app.orangedrop.core.QrEncoder
import app.orangedrop.core.ServerPhase
import app.orangedrop.ui.HostController
import app.orangedrop.ui.HostState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class AndroidHostController(
    private val app: Application,
    private val scope: CoroutineScope,
    private val coordinator: HostCoordinator,
) : HostController {

    private val saveLabel = "Pobrane/OrangeDrop"

    override val canChooseFolder: Boolean = false
    override val canScanQr: Boolean = true
    override val platformHint: String? = null

    override val state: StateFlow<HostState> = coordinator.snapshot
        .map { it.toUi(saveLabel) }
        .stateIn(scope, SharingStarted.Eagerly, coordinator.snapshot.value.toUi(saveLabel))

    @Volatile
    private var pickFiles: (() -> Unit)? = null

    @Volatile
    private var scanLauncher: (() -> Unit)? = null

    @Volatile
    private var folderLauncher: (() -> Unit)? = null

    private var multicastLock: WifiManager.MulticastLock? = null

    fun attach(pickFiles: () -> Unit, scanQr: () -> Unit, pickFolder: () -> Unit) {
        this.pickFiles = pickFiles
        this.scanLauncher = scanQr
        this.folderLauncher = pickFolder
    }

    fun detach() {
        pickFiles = null
        scanLauncher = null
        folderLauncher = null
    }

    override fun scanQr() {
        scanLauncher?.invoke()
    }

    /** Text read from a QR code: the sender's join link, which also carries the sign-in token. */
    fun onQrScanned(text: String) {
        connectRemote(text, "")
    }

    override fun setDiscovering(on: Boolean) {
        // Android drops broadcast packets unless a multicast lock is held.
        if (on) {
            if (multicastLock == null) {
                val wifi = app.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                multicastLock = wifi.createMulticastLock("orangedrop:discovery").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } else {
            multicastLock?.takeIf { it.isHeld }?.release()
            multicastLock = null
        }
        coordinator.setDiscovering(on)
    }

    override fun connectDevice(id: String) {
        scope.launch {
            val service = Intent(app, ServerService::class.java)
            ContextCompat.startForegroundService(app, service)
            val connected = coordinator.connectDevice(id)
            val snap = coordinator.snapshot.value
            if (!connected && snap.phase == ServerPhase.STOPPED && snap.remote == null) app.stopService(service)
        }
    }

    override fun cancelConnect() = coordinator.cancelConnect()

    override fun kickDevice(id: String) = coordinator.revokeSession(id)

    override fun runSpeedTest() {
        scope.launch { coordinator.runSpeedTest() }
    }

    override fun answerAccess(id: String, allow: Boolean, remember: Boolean) =
        coordinator.answerAccess(id, allow, remember)

    override fun startSend() {
        pickFiles?.invoke()
    }

    override fun addFiles() {
        pickFiles?.invoke()
    }

    /** Called by the activity with the result of the system file picker. */
    fun onFilesPicked(uris: List<Uri>) {
        if (uris.isEmpty()) return
        keepAccess(uris, folder = false)
        val sources: List<FileSource> = uris.mapNotNull { ContentUriSource.from(app.contentResolver, it) }
        shareSources(sources)
    }

    /** Called with the folder chosen in the system folder picker; the whole tree is shared. */
    fun onFolderPicked(tree: Uri?) {
        if (tree == null) return
        keepAccess(listOf(tree), folder = true)
        scope.launch {
            val sources = withContext(Dispatchers.IO) { scanTree(tree) }
            shareSources(sources)
        }
    }

    /** Content from Android's Share menu: files, or just text. */
    fun onSharedContent(uris: List<Uri>, text: String?) {
        if (uris.isNotEmpty()) {
            // Shared content is readable only while this screen lives, so each file is opened now and kept open.
            val sources: List<FileSource> = uris.mapIndexedNotNull { index, uri ->
                val held = if (index < MAX_HELD_FILES) HeldFileSource.hold(app.contentResolver, uri) else null
                held ?: ContentUriSource.from(app.contentResolver, uri)
            }
            shareSources(sources)
        } else if (!text.isNullOrBlank()) {
            sendText(text)
        }
    }

    override fun startSendFolder() {
        folderLauncher?.invoke()
    }

    override fun addFolder() {
        folderLauncher?.invoke()
    }

    override fun sendText(text: String) {
        if (text.isBlank()) return
        shareSources(listOf(TextShare.create(text)))
    }

    override fun readClipboard(): String? {
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0).coerceToText(app)?.toString()?.takeIf { it.isNotBlank() }
    }

    override fun forgetTrusted(id: String) = coordinator.forgetTrusted(id)

    override fun clearHistory() = coordinator.clearHistory()

    /** Adds to the running share, or starts a new one. */
    private fun shareSources(sources: List<FileSource>) {
        if (sources.isEmpty()) return
        if (coordinator.snapshot.value.phase != ServerPhase.STOPPED) {
            coordinator.addFiles(sources)
        } else {
            launchSession(HostMode.SEND, sources)
        }
    }

    /** The server keeps reading these files in the background, so ask Android to keep the grant. */
    private fun keepAccess(uris: List<Uri>, folder: Boolean) {
        for (uri in uris) {
            try {
                app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) {
                // Not every provider offers persistable grants; the temporary one still works while the app is open.
            }
        }
    }

    private fun scanTree(tree: Uri): List<FileSource> {
        val root = DocumentFile.fromTreeUri(app, tree) ?: return emptyList()
        val out = ArrayList<FileSource>()

        fun walk(dir: DocumentFile, prefix: String) {
            for (child in dir.listFiles()) {
                if (out.size >= FolderScanner.MAX_FILES) return
                val name = child.name ?: continue
                if (child.isDirectory) {
                    walk(child, "$prefix$name/")
                } else if (child.isFile) {
                    val size = child.length()
                    if (size >= 0) {
                        out += ContentUriSource(app.contentResolver, child.uri, name, size, child.type, "$prefix$name")
                    }
                }
            }
        }

        walk(root, (root.name ?: "Folder") + "/")
        return out
    }

    override fun startReceive() {
        launchSession(HostMode.RECEIVE, emptyList())
    }

    override fun connectRemote(address: String, pin: String) {
        scope.launch {
            val service = Intent(app, ServerService::class.java)
            ContextCompat.startForegroundService(app, service)
            val connected = coordinator.connectRemote(address, pin)
            val snap = coordinator.snapshot.value
            if (!connected && snap.phase == ServerPhase.STOPPED && snap.remote == null) app.stopService(service)
        }
    }

    override fun disconnectRemote() {
        scope.launch { coordinator.disconnectRemote() }
    }

    override fun downloadRemote(ids: List<String>) = coordinator.downloadRemote(ids)

    private fun launchSession(mode: HostMode, sources: List<FileSource>) {
        scope.launch {
            val service = Intent(app, ServerService::class.java)
            ContextCompat.startForegroundService(app, service)
            val started = coordinator.start(mode, sources)
            if (!started && coordinator.snapshot.value.phase == ServerPhase.STOPPED) {
                app.stopService(service)
            }
        }
    }

    override fun stop() {
        scope.launch { coordinator.stop() }
    }

    override fun removeFiles(ids: List<String>) = coordinator.removeFiles(ids)

    override fun cancelTransfer(id: String) = coordinator.cancelTransfer(id)

    override fun copy(text: String) {
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("OrangeDrop", text))
    }

    override fun saveSettings(port: Int, idleMinutes: Int) = coordinator.updateSettings(port, idleMinutes)

    override fun chooseSaveFolder() {
        // The save folder is fixed to Downloads/OrangeDrop on Android.
    }

    override fun openSaveFolder() {
        try {
            app.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            // No app can show the Downloads list; the files are still there.
        }
    }

    override fun dismissNotice() = coordinator.dismissNotice()

    override fun qr(text: String): Array<BooleanArray> = QrEncoder.encode(text)

    private companion object {
        const val MAX_HELD_FILES = 200
    }
}
