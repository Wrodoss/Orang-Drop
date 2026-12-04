package app.orangedrop.ui

import kotlin.math.round

private val units = listOf("B", "KB", "MB", "GB", "TB")

fun formatBytes(n: Long): String {
    if (n < 0) return "—"
    if (n < 1024) return "$n B"
    var value = n.toDouble()
    var i = 0
    while (value >= 1024 && i < units.size - 1) {
        value /= 1024
        i++
    }
    val text = if (value >= 100) round(value).toLong().toString() else (round(value * 10) / 10).toString().replace('.', ',')
    return "$text ${units[i]}"
}

fun formatSpeed(bytesPerSecond: Long): String = if (bytesPerSecond <= 0) "—" else formatBytes(bytesPerSecond) + "/s"

fun formatEta(seconds: Long?): String {
    if (seconds == null || seconds < 0) return "—"
    if (seconds < 60) return "$seconds s"
    if (seconds < 3600) return "${seconds / 60} min ${(seconds % 60).toString().padStart(2, '0')} s"
    return "${seconds / 3600} h ${((seconds % 3600) / 60).toString().padStart(2, '0')} min"
}

/** "123456" -> "123 456" */
fun formatPin(pin: String): String = if (pin.length == 6) pin.substring(0, 3) + " " + pin.substring(3) else pin

/** Short type label for the file badge, from the extension. */
fun extensionBadge(name: String): String {
    val dot = name.lastIndexOf('.')
    if (dot <= 0 || dot == name.length - 1) return "PLIK"
    val ext = name.substring(dot + 1)
    if (ext.length > 4 || ext.any { !it.isLetterOrDigit() }) return "PLIK"
    return ext.uppercase()
}

fun failureText(message: String?): String = when (message) {
    "interrupted" -> "Połączenie zostało przerwane"
    "stalled" -> "Transfer utknął"
    else -> "Błąd transferu"
}
