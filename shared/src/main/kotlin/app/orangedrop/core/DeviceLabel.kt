package app.orangedrop.core

/** Turns a User-Agent into a short label such as "Chrome (Windows)" for "device connected" messages. */
object DeviceLabel {
    fun fromUserAgent(userAgent: String?): String {
        val ua = userAgent.orEmpty()
        val browser = when {
            ua.contains("Edg/") || ua.contains("EdgA/") || ua.contains("EdgiOS/") -> "Edge"
            ua.contains("OPR/") || ua.contains("Opera") -> "Opera"
            ua.contains("SamsungBrowser") -> "Samsung Internet"
            ua.contains("Firefox/") || ua.contains("FxiOS/") -> "Firefox"
            ua.contains("Chrome/") || ua.contains("CriOS/") -> "Chrome"
            ua.contains("Safari/") -> "Safari"
            else -> "Browser"
        }
        val os = when {
            ua.contains("Windows") -> "Windows"
            ua.contains("Android") -> "Android"
            ua.contains("iPhone") || ua.contains("iPad") || ua.contains("iPod") -> "iOS"
            ua.contains("CrOS") -> "ChromeOS"
            ua.contains("Mac OS X") || ua.contains("Macintosh") -> "macOS"
            ua.contains("Linux") || ua.contains("X11") -> "Linux"
            else -> null
        }
        return if (os != null) "$browser ($os)" else browser
    }
}
