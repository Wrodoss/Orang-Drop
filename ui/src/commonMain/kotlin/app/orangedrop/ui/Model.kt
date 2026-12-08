package app.orangedrop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.StateFlow

enum class UiMode { SEND, RECEIVE }

enum class UiStatus { ACTIVE, DONE, FAILED, CANCELLED }

data class UiFile(val id: String, val name: String, val size: Long)

data class UiTransfer(
    val id: String,
    val name: String,
    /** true = the other device uploaded to us (received), false = we served a download (sent). */
    val upload: Boolean,
    val total: Long?,
    val done: Long,
    val speed: Long,
    val etaSeconds: Long?,
    val status: UiStatus,
    val message: String? = null,
)

data class UiSettings(
    val port: Int = 8080,
    val idleMinutes: Int = 15,
    val saveFolderLabel: String = "",
)

/** One row in the share list: a single file, or a whole folder collapsed into one line. */
data class UiShareItem(
    val label: String,
    val isFolder: Boolean,
    val count: Int,
    val totalSize: Long,
    val ids: List<String>,
)

/** A device this one remembers and lets in without asking. */
data class UiTrusted(val id: String, val name: String)

/** Another device on the network that is sharing files right now. */
data class UiDevice(val id: String, val name: String, val address: String)

/** A device connected to this one right now; the host can disconnect it. */
data class UiConnected(val id: String, val label: String, val address: String)

/** A device asking this one for access; the user answers Allow or Deny. */
data class UiAccessRequest(val id: String, val label: String, val address: String)

/** This device is signed in to another one and can download from it. */
data class UiRemote(
    val address: String,
    val connecting: Boolean,
    val canDownload: Boolean,
    val files: List<UiFile>,
    val batchTotal: Int = 0,
    val batchDone: Int = 0,
    val testingSpeed: Boolean = false,
    val speedBytesPerSec: Long? = null,
)

data class HostState(
    val starting: Boolean = false,
    val running: Boolean = false,
    val mode: UiMode? = null,
    /** "192.168.1.23:8080" — short enough to type into a browser. */
    val address: String? = null,
    val joinUrl: String? = null,
    val pin: String? = null,
    val devices: Int = 0,
    val connected: List<UiConnected> = emptyList(),
    val files: List<UiFile> = emptyList(),
    val items: List<UiShareItem> = emptyList(),
    val trusted: List<UiTrusted> = emptyList(),
    val active: List<UiTransfer> = emptyList(),
    val history: List<UiTransfer> = emptyList(),
    /** Local IP of the current Wi-Fi/Ethernet network, null when offline. */
    val network: String? = null,
    val settings: UiSettings = UiSettings(),
    val remote: UiRemote? = null,
    /** Devices on the network sharing files right now, for one-tap connecting. */
    val nearby: List<UiDevice> = emptyList(),
    val requests: List<UiAccessRequest> = emptyList(),
    val notice: String? = null,
)

/** What the screens need from the platform. Each app implements it on top of HostCoordinator. */
interface HostController {
    val state: StateFlow<HostState>
    val canChooseFolder: Boolean

    /** true on phones: the receive screen offers to scan a QR code with the camera. */
    val canScanQr: Boolean

    /** Platform-specific tip shown while nobody has connected yet (e.g. the Windows firewall). */
    val platformHint: String?

    /** Pick files, then start sharing them. */
    fun startSend()

    /** Pick one or more folders, then start sharing them with their structure. */
    fun startSendFolder()

    /** Share a piece of text (it arrives as a small .txt file). */
    fun sendText(text: String)

    /** Current clipboard text, if any. */
    fun readClipboard(): String?

    /** Remove devices from the "remembered" list. */
    fun forgetTrusted(id: String)

    fun clearHistory()
    /** Show our own address and code so another device can upload to us from its browser. */
    fun startReceive()

    /** Sign in to a device that is sharing, using the address and code shown there. */
    fun connectRemote(address: String, pin: String)
    fun disconnectRemote()
    fun downloadRemote(ids: List<String>)

    /** Open the camera and read a QR code shown by the sending device. */
    fun scanQr()

    /** Start/stop listing devices on the network (only while the receive screen is open). */
    fun setDiscovering(on: Boolean)

    /** Connect to a listed device with one tap; its user approves. */
    fun connectDevice(id: String)

    /** Stop waiting for the other device's approval. */
    fun cancelConnect()

    /** Disconnect one device from this host (its next request is refused). */
    fun kickDevice(id: String)

    /** Measure the real speed of the connection to the device we are connected to. */
    fun runSpeedTest()

    /** Answer a device that asked this one for access. */
    fun answerAccess(id: String, allow: Boolean, remember: Boolean)
    fun stop()

    /** Add more files to the running share. */
    fun addFiles()

    /** Add another folder to the running share. */
    fun addFolder()
    fun removeFiles(ids: List<String>)
    fun cancelTransfer(id: String)
    fun copy(text: String)
    fun saveSettings(port: Int, idleMinutes: Int)
    fun chooseSaveFolder()

    /** Opens the folder where received files end up (Downloads on Android). */
    fun openSaveFolder()

    fun dismissNotice()
    fun qr(text: String): Array<BooleanArray>
}

enum class Screen { HOME, CONNECT, TEXT, SETTINGS, HISTORY }

/** Tiny navigation state; the Android activity forwards the back button to [back]. */
class AppNav {
    var screen by mutableStateOf(Screen.HOME)

    /** Kept here so typed values survive switching between screens. */
    var connectAddress by mutableStateOf("")
    var connectPin by mutableStateOf("")
    var textDraft by mutableStateOf("")

    fun open(target: Screen) {
        screen = target
    }

    /** Returns true if the press was consumed. */
    fun back(): Boolean {
        if (screen == Screen.HOME) return false
        screen = Screen.HOME
        return true
    }
}
