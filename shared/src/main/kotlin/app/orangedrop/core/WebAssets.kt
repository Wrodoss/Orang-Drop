package app.orangedrop.core

/** Serves the bundled receiver web page. Only whitelisted names are ever looked up (no path traversal). */
internal object WebAssets {
    class Asset(val bytes: ByteArray, val contentType: String)

    private val types = mapOf(
        "index.html" to "text/html; charset=utf-8",
        "app.css" to "text/css; charset=utf-8",
        "app.js" to "text/javascript; charset=utf-8",
        "util.js" to "text/javascript; charset=utf-8",
        "logo.svg" to "image/svg+xml",
    )

    private val cache = HashMap<String, Asset>()

    @Synchronized
    fun get(name: String): Asset? {
        val type = types[name] ?: return null
        cache[name]?.let { return it }
        val bytes = WebAssets::class.java.classLoader
            ?.getResourceAsStream("web/$name")
            ?.use { it.readBytes() }
            ?: return null
        return Asset(bytes, type).also { cache[name] = it }
    }
}
