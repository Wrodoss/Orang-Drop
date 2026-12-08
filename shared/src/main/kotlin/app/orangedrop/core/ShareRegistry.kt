package app.orangedrop.core

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class SharedFile(
    val id: String,
    val name: String,
    /** Safe relative path with "/" separators; equals [name] for a single file. */
    val path: String,
    val size: Long,
    val mimeType: String,
    val source: FileSource,
)

/** The list of files the user chose to share. Clients can only reach files through random ids from this list. */
object SharePaths {
    /** Drops "." / ".." / empty segments and sanitizes every segment, so the path is safe to hand to clients. */
    fun normalize(relative: String?, name: String): String {
        val segments = (relative ?: name).replace('\\', '/').split('/')
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .map { FileNames.sanitizeSegment(it) }
            .take(SafePaths.MAX_DEPTH)
        return if (segments.isEmpty()) FileNames.sanitizeSegment(name) else segments.joinToString("/")
    }
}

/** One row in the UI: a single file, or a whole shared folder collapsed into one line. */
data class ShareItem(
    val label: String,
    val isFolder: Boolean,
    val count: Int,
    val totalSize: Long,
    val ids: List<String>,
)

object ShareGroups {
    fun group(files: List<SharedFile>): List<ShareItem> {
        val order = LinkedHashMap<String, MutableList<SharedFile>>()
        for (f in files) {
            val key = if ('/' in f.path) "D:" + f.path.substringBefore('/') else "F:" + f.id
            order.getOrPut(key) { mutableListOf() }.add(f)
        }
        return order.map { (key, list) ->
            if (key.startsWith("D:")) {
                ShareItem(key.removePrefix("D:"), true, list.size, list.sumOf { it.size }, list.map { it.id })
            } else {
                ShareItem(list[0].name, false, 1, list[0].size, listOf(list[0].id))
            }
        }
    }
}

class ShareRegistry {
    private val state = MutableStateFlow<List<SharedFile>>(emptyList())
    private val revisionCounter = AtomicLong(0)

    val files: StateFlow<List<SharedFile>> = state.asStateFlow()

    /** Increases on every change so the web page knows when to re-render the list. */
    val revision: Long get() = revisionCounter.get()

    fun add(source: FileSource): SharedFile {
        val file = SharedFile(
            id = Tokens.randomHex(8),
            name = source.name,
            path = SharePaths.normalize(source.relativePath, source.name),
            size = source.size,
            mimeType = MimeTypes.guess(source.name, source.mimeType),
            source = source,
        )
        state.update { it + file }
        revisionCounter.incrementAndGet()
        return file
    }

    fun removeAll(ids: Collection<String>) {
        val wanted = ids.toSet()
        var removed: List<SharedFile> = emptyList()
        state.update { list ->
            removed = list.filter { it.id in wanted }
            list.filterNot { it.id in wanted }
        }
        if (removed.isNotEmpty()) {
            revisionCounter.incrementAndGet()
            releaseAll(removed)
        }
    }

    fun remove(id: String): Boolean {
        var removed: List<SharedFile> = emptyList()
        state.update { list ->
            removed = list.filter { it.id == id }
            list.filterNot { it.id == id }
        }
        if (removed.isEmpty()) return false
        revisionCounter.incrementAndGet()
        releaseAll(removed)
        return true
    }

    fun clear() {
        val old = state.value
        state.value = emptyList()
        revisionCounter.incrementAndGet()
        releaseAll(old)
    }

    private fun releaseAll(files: List<SharedFile>) {
        for (file in files) {
            try {
                file.source.release()
            } catch (e: Exception) {
                // Letting go must never break the session.
            }
        }
    }

    fun get(id: String): SharedFile? = state.value.firstOrNull { it.id == id }
}
