package app.orangedrop.core

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class SharedFile(
    val id: String,
    val name: String,
    val size: Long,
    val mimeType: String,
    val source: FileSource,
)

/** The list of files the user chose to share. Clients can only reach files through random ids from this list. */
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
            size = source.size,
            mimeType = MimeTypes.guess(source.name, source.mimeType),
            source = source,
        )
        state.update { it + file }
        revisionCounter.incrementAndGet()
        return file
    }

    fun remove(id: String): Boolean {
        var removed = false
        state.update { list ->
            val next = list.filterNot { it.id == id }
            removed = next.size != list.size
            next
        }
        if (removed) revisionCounter.incrementAndGet()
        return removed
    }

    fun clear() {
        state.value = emptyList()
        revisionCounter.incrementAndGet()
    }

    fun get(id: String): SharedFile? = state.value.firstOrNull { it.id == id }
}
