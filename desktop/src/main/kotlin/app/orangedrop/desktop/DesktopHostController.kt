package app.orangedrop.desktop

import app.orangedrop.core.FileKeyValueStore
import app.orangedrop.core.FileSource
import app.orangedrop.core.FolderScanner
import app.orangedrop.core.HostCoordinator
import app.orangedrop.core.HostMode
import app.orangedrop.core.HostSettings
import app.orangedrop.core.JavaFileSource
import app.orangedrop.core.QrEncoder
import app.orangedrop.core.ServerPhase
import app.orangedrop.core.TextShare
import app.orangedrop.ui.HostController
import app.orangedrop.ui.HostState
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.io.File
import java.util.prefs.Preferences
import javax.swing.JFileChooser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class DesktopHostController(private val scope: CoroutineScope) : HostController {
    private val prefs: Preferences = Preferences.userRoot().node("orangedrop")
    private val notifier = DesktopNotifier()

    private val coordinator: HostCoordinator = HostCoordinator(
        scope = scope,
        initialSettings = HostSettings(
            port = prefs.getInt("port", 80),
            idleMinutes = prefs.getInt("idle", 15),
            saveDir = File(prefs.get("saveDir", defaultSaveDir().absolutePath)),
        ),
        deviceName = computerName(),
        store = FileKeyValueStore(stateDir()),
        onFileReceived = { received -> notifier.received(received.file.name) { openSaveFolderNow() } },
        persistSettings = { s ->
            prefs.putInt("port", s.port)
            prefs.putInt("idle", s.idleMinutes)
            prefs.put("saveDir", s.saveDir.absolutePath)
        },
    )

    override val canChooseFolder: Boolean = true
    override val canScanQr: Boolean = false
    override val platformHint: String? =
        "Jeśli drugie urządzenie nie może się połączyć, zezwól OrangeDrop w Zaporze Windows (sieci prywatne i publiczne)."

    override val state: StateFlow<HostState> = coordinator.snapshot
        .map { it.toUi() }
        .stateIn(scope, SharingStarted.Eagerly, coordinator.snapshot.value.toUi())

    override fun startSend() {
        scope.launch { shareSources(pickFiles()) }
    }

    override fun startSendFolder() {
        scope.launch { shareRoots(pickFolders()) }
    }

    override fun addFolder() {
        scope.launch { shareRoots(pickFolders()) }
    }

    /** Files or folders dropped onto the window. */
    fun onFilesDropped(files: List<File>) {
        scope.launch { shareRoots(files) }
    }

    override fun sendText(text: String) {
        if (text.isBlank()) return
        scope.launch { shareSources(listOf(TextShare.create(text))) }
    }

    override fun readClipboard(): String? = try {
        Toolkit.getDefaultToolkit().systemClipboard.getData(DataFlavor.stringFlavor) as? String
    } catch (e: Exception) {
        null
    }

    override fun forgetTrusted(id: String) = coordinator.forgetTrusted(id)

    override fun clearHistory() = coordinator.clearHistory()

    override fun addFiles() {
        scope.launch { shareSources(pickFiles()) }
    }

    override fun startReceive() {
        scope.launch { coordinator.start(HostMode.RECEIVE) }
    }

    override fun connectRemote(address: String, pin: String) {
        scope.launch { coordinator.connectRemote(address, pin) }
    }

    override fun disconnectRemote() {
        scope.launch { coordinator.disconnectRemote() }
    }

    override fun downloadRemote(ids: List<String>) = coordinator.downloadRemote(ids)

    override fun scanQr() {
        // No camera scanning on the computer; use the address or the device list.
    }

    override fun setDiscovering(on: Boolean) = coordinator.setDiscovering(on)

    override fun connectDevice(id: String) {
        scope.launch { coordinator.connectDevice(id) }
    }

    override fun cancelConnect() = coordinator.cancelConnect()

    override fun kickDevice(id: String) = coordinator.revokeSession(id)

    override fun runSpeedTest() {
        scope.launch { coordinator.runSpeedTest() }
    }

    override fun answerAccess(id: String, allow: Boolean, remember: Boolean) =
        coordinator.answerAccess(id, allow, remember)

    override fun stop() {
        scope.launch { coordinator.stop() }
    }

    override fun removeFiles(ids: List<String>) = coordinator.removeFiles(ids)

    override fun cancelTransfer(id: String) = coordinator.cancelTransfer(id)

    override fun copy(text: String) {
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
    }

    override fun saveSettings(port: Int, idleMinutes: Int) = coordinator.updateSettings(port, idleMinutes)

    override fun chooseSaveFolder() {
        scope.launch {
            val current = coordinator.snapshot.value.settings
            val picked = withContext(Dispatchers.Swing) {
                val chooser = JFileChooser(current.saveDir.takeIf { it.isDirectory } ?: File(System.getProperty("user.home")))
                chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                chooser.dialogTitle = "Wybierz folder zapisu"
                if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
            }
            if (picked != null) coordinator.updateSettings(current.port, current.idleMinutes, picked)
        }
    }

    override fun openSaveFolder() {
        scope.launch(Dispatchers.IO) {
            val dir = coordinator.snapshot.value.settings.saveDir
            try {
                dir.mkdirs()
                Desktop.getDesktop().open(dir)
            } catch (e: Exception) {
                // Desktop integration unavailable; nothing else to do.
            }
        }
    }

    override fun dismissNotice() = coordinator.dismissNotice()

    override fun qr(text: String): Array<BooleanArray> = QrEncoder.encode(text)

    /** Stops the server before the window closes. */
    fun shutdown() {
        runBlocking {
            withTimeoutOrNull(3_000) {
                coordinator.disconnectRemote()
                coordinator.stop()
            }
        }
        coordinator.close()
        notifier.dispose()
    }

    /** Adds to the running share, or starts a new one. */
    private suspend fun shareSources(sources: List<FileSource>) {
        if (sources.isEmpty()) return
        if (coordinator.snapshot.value.phase != ServerPhase.STOPPED) {
            coordinator.addFiles(sources)
        } else {
            coordinator.start(HostMode.SEND, sources)
        }
    }

    /** Walks folders (and takes loose files) off the UI thread, keeping the folder structure. */
    private suspend fun shareRoots(roots: List<File>) {
        if (roots.isEmpty()) return
        shareSources(withContext(Dispatchers.IO) { FolderScanner.scanAll(roots) })
    }

    private suspend fun pickFolders(): List<File> = withContext(Dispatchers.Swing) {
        val start = coordinator.snapshot.value.settings.saveDir.parentFile ?: File(System.getProperty("user.home"))
        val chooser = JFileChooser(start)
        chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        chooser.isMultiSelectionEnabled = true
        chooser.dialogTitle = "Wybierz foldery do udostępnienia"
        if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFiles.toList() else emptyList()
    }

    private fun openSaveFolderNow() {
        val dir = coordinator.snapshot.value.settings.saveDir
        try {
            dir.mkdirs()
            Desktop.getDesktop().open(dir)
        } catch (e: Exception) {
            // ignore
        }
    }

    private suspend fun pickFiles(): List<FileSource> = withContext(Dispatchers.Swing) {
        val dialog = FileDialog(null as Frame?, "Wybierz pliki do udostępnienia", FileDialog.LOAD)
        dialog.isMultipleMode = true
        dialog.isVisible = true
        dialog.files.filter { it.isFile }.map { JavaFileSource(it) }
    }

    private companion object {
        fun computerName(): String =
            System.getenv("COMPUTERNAME")?.takeIf { it.isNotBlank() }
                ?: try {
                    java.net.InetAddress.getLocalHost().hostName
                } catch (e: Exception) {
                    "Komputer"
                }

        fun stateDir(): File {
            val appData = System.getenv("APPDATA")?.takeIf { it.isNotBlank() }
            return if (appData != null) File(appData, "OrangeDrop") else File(System.getProperty("user.home"), ".orangedrop")
        }

        fun defaultSaveDir(): File {
            val home = File(System.getProperty("user.home"))
            val downloads = File(home, "Downloads")
            return File(if (downloads.isDirectory) downloads else home, "OrangeDrop")
        }
    }
}
