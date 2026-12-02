package app.orangedrop.core

sealed interface RangeResult {
    /** No usable Range header: serve the whole file with 200. */
    data object None : RangeResult

    /** Range cannot be satisfied: answer 416. */
    data object Unsatisfiable : RangeResult

    data class Partial(val start: Long, val end: Long) : RangeResult
}

/** Minimal single-range parser (RFC 9110). Multiple ranges and malformed headers fall back to a full response. */
object RangeParser {
    fun parse(header: String?, size: Long): RangeResult {
        if (header.isNullOrBlank() || size <= 0) return RangeResult.None
        val h = header.trim()
        if (!h.startsWith("bytes=", ignoreCase = true)) return RangeResult.None
        val spec = h.substring(6).trim()
        if (spec.contains(',')) return RangeResult.None
        val dash = spec.indexOf('-')
        if (dash < 0) return RangeResult.None
        val first = spec.substring(0, dash).trim()
        val last = spec.substring(dash + 1).trim()

        if (first.isEmpty()) {
            val suffix = last.toLongOrNull() ?: return RangeResult.None
            if (suffix < 0) return RangeResult.None
            if (suffix == 0L) return RangeResult.Unsatisfiable
            return RangeResult.Partial(maxOf(0L, size - suffix), size - 1)
        }

        val start = first.toLongOrNull() ?: return RangeResult.None
        if (start < 0) return RangeResult.None
        // An open-ended range has no explicit end; it must not be mistaken for end < start.
        val end = if (last.isEmpty()) Long.MAX_VALUE else (last.toLongOrNull() ?: return RangeResult.None)
        if (end < start) return RangeResult.None
        if (start >= size) return RangeResult.Unsatisfiable
        return RangeResult.Partial(start, minOf(end, size - 1))
    }
}
