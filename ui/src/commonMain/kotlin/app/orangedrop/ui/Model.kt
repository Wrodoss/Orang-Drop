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

/** This device is signed in to another one and can download from it. */
data class UiRemote(
    val address: String,
    val connecting: Boolean,
    val canDownload: Boolean,
    val files: List<UiFile>,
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
    val files: List<UiFile> = emptyList(),
    val active: List<UiTransfer> = emptyList(),
    val history: List<UiTransfer> = emptyList(),
    /** Local IP of the current Wi-Fi/Ethernet network, null when offline. */
    val network: String? = null,
    val settings: UiSettings = UiSettings(),
    val remote: UiRemote? = null,
    val notice: String? = null,
)

/** What the screens need from the platform. Each app implements it on top of HostCoordinator. */
interface HostController {
    val state: StateFlow<HostState>
    val canChooseFolder: Boolean

    /** Pick files, then start sharing them. */
    fun startSend()
    /** Show our own address and code so another device can upload to us from its browser. */
    fun startReceive()

    /** Sign in to a device that is sharing, using the address and code shown there. */
    fun connectRemote(address: String, pin: String)
    fun disconnectRemote()
    fun downloadRemote(ids: List<String>)
    fun stop()

    /** Add more files to the running share. */
    fun addFiles()
    fun removeFile(id: String)
    fun cancelTransfer(id: String)
    fun copy(text: String)
    fun saveSettings(port: Int, idleMinutes: Int)
    fun chooseSaveFolder()

    /** Opens the folder where received files end up (Downloads on Android). */
    fun openSaveFolder()

    fun dismissNotice()
    fun qr(text: String): Array<BooleanArray>
}

enum class Screen { HOME, CONNECT, SETTINGS, HISTORY }

/** Tiny navigation state; the Android activity forwards the back button to [back]. */
class AppNav {
    var screen by mutableStateOf(Screen.HOME)

    /** Kept here so typed values survive switching between screens. */
    var connectAddress by mutableStateOf("")
    var connectPin by mutableStateOf("")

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
