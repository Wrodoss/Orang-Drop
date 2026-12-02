package app.orangedrop.core

object FileNames {
    const val MAX_SEGMENT_BYTES = 200

    private val INVALID_CHARS = Regex("[\\u0000-\\u001F\\u007F<>:\"/\\\\|?*]")
    private val RESERVED = Regex("^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?$", RegexOption.IGNORE_CASE)

    /** Makes one path segment safe on Windows, Android and Linux file systems. */
    fun sanitizeSegment(raw: String): String {
        var s = INVALID_CHARS.replace(raw, "_").trim().trimEnd('.', ' ')
        if (s.isEmpty()) s = "file"
        if (RESERVED.matches(s)) s = "_$s"
        return truncateUtf8(s, MAX_SEGMENT_BYTES)
    }

    /** "a.txt", 2 -> "a (2).txt"; counter <= 0 returns the name unchanged. */
    fun withCounter(name: String, counter: Int): String {
        if (counter <= 0) return name
        val dot = name.lastIndexOf('.')
        return if (dot > 0) {
            name.substring(0, dot) + " ($counter)" + name.substring(dot)
        } else {
            "$name ($counter)"
        }
    }

    /** Content-Disposition value that cannot be used for header injection and keeps Unicode names. */
    fun attachment(name: String): String {
        val ascii = buildString {
            for (ch in name) {
                val ok = ch.code in 0x20..0x7E && ch != '"' && ch != '\\' && ch != '%'
                append(if (ok) ch else '_')
            }
        }
        return "attachment; filename=\"$ascii\"; filename*=UTF-8''${percentEncode(name)}"
    }

    internal fun percentEncode(value: String): String {
        val sb = StringBuilder()
        for (b in value.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            val unreserved = (c in 'a'.code..'z'.code) || (c in 'A'.code..'Z'.code) ||
                (c in '0'.code..'9'.code) || "-._~".indexOf(c.toChar()) >= 0
            if (unreserved) {
                sb.append(c.toChar())
            } else {
                sb.append('%').append("0123456789ABCDEF"[c shr 4]).append("0123456789ABCDEF"[c and 0x0F])
            }
        }
        return sb.toString()
    }

    internal fun utf8Length(s: String): Int = s.toByteArray(Charsets.UTF_8).size

    /** Truncates the base name (not the extension) so the UTF-8 length stays within [maxBytes]. */
    internal fun truncateUtf8(s: String, maxBytes: Int): String {
        if (utf8Length(s) <= maxBytes) return s
        val dot = s.lastIndexOf('.')
        val ext = if (dot > 0 && s.length - dot <= 16) s.substring(dot) else ""
        val base = s.removeSuffix(ext)
        val budget = maxBytes - utf8Length(ext)
        val sb = StringBuilder()
        var bytes = 0
        var i = 0
        while (i < base.length) {
            val cp = base.codePointAt(i)
            val size = when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            if (bytes + size > budget) break
            sb.appendCodePoint(cp)
            bytes += size
            i += Character.charCount(cp)
        }
        return sb.toString() + ext
    }
}
