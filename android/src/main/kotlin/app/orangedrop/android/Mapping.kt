package app.orangedrop.android

import app.orangedrop.core.HostMode
import app.orangedrop.core.HostSnapshot
import app.orangedrop.core.ServerPhase
import app.orangedrop.core.ShareGroups
import app.orangedrop.core.TransferDirection
import app.orangedrop.core.TransferInfo
import app.orangedrop.core.TransferStatus
import app.orangedrop.ui.HostState
import app.orangedrop.ui.UiAccessRequest
import app.orangedrop.ui.UiConnected
import app.orangedrop.ui.UiDevice
import app.orangedrop.ui.UiFile
import app.orangedrop.ui.UiMode
import app.orangedrop.ui.UiRemote
import app.orangedrop.ui.UiSettings
import app.orangedrop.ui.UiShareItem
import app.orangedrop.ui.UiTrusted
import app.orangedrop.ui.UiStatus
import app.orangedrop.ui.UiTransfer

fun TransferInfo.toUi() = UiTransfer(
    id = id,
    name = name,
    upload = direction == TransferDirection.UPLOAD,
    total = totalBytes,
    done = doneBytes,
    speed = speedBytesPerSec,
    etaSeconds = etaSeconds,
    status = when (status) {
        TransferStatus.ACTIVE -> UiStatus.ACTIVE
        TransferStatus.DONE -> UiStatus.DONE
        TransferStatus.FAILED -> UiStatus.FAILED
        TransferStatus.CANCELLED -> UiStatus.CANCELLED
    },
    message = message,
)

fun HostSnapshot.toUi(saveFolderLabel: String) = HostState(
    starting = phase == ServerPhase.STARTING,
    running = phase == ServerPhase.RUNNING,
    mode = when (mode) {
        HostMode.SEND -> UiMode.SEND
        HostMode.RECEIVE -> UiMode.RECEIVE
        null -> null
    },
    address = status.url?.removePrefix("http://")?.removeSuffix(":80"),
    joinUrl = status.joinUrl,
    pin = status.pin,
    devices = status.connectedDevices,
    connected = status.sessions.map { UiConnected(it.id, it.label, it.address) },
    files = files.map { UiFile(it.id, it.path, it.size) },
    items = ShareGroups.group(files).map { UiShareItem(it.label, it.isFolder, it.count, it.totalSize, it.ids) },
    trusted = trusted.map { UiTrusted(it.id, it.name) },
    active = active.map { it.toUi() },
    history = history.map { it.toUi() },
    network = networkIp,
    settings = UiSettings(settings.port, settings.idleMinutes, saveFolderLabel),
    remote = remote?.let { r ->
        UiRemote(
            r.address, r.connecting, r.canDownload, r.files.map { f -> UiFile(f.id, f.path, f.size) },
            r.batchTotal, r.batchDone, r.testingSpeed, r.speedBytesPerSec,
        )
    },
    nearby = devices.map { UiDevice(it.id, it.name, if (it.port == 80) it.host else "${it.host}:${it.port}") },
    requests = requests.map { UiAccessRequest(it.id, it.label, it.address) },
    notice = notice,
)
