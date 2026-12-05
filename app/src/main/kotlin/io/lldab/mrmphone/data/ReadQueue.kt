package io.lldab.mrmphone.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.io.IOException

/**
 * Read/unread marks made while hearth was unreachable. Persisted as a small
 * JSON file so they survive the process dying; flushed by [ReadQueueWorker]
 * once there is connectivity. One entry per chapter: a later mark replaces an
 * earlier one (read then unread offline sends only "unread").
 */
class ReadQueue(private val file: File) {

    @Serializable
    data class Entry(val chapterId: Long, val read: Boolean, val seq: Long)

    private val lock = Any()

    private val _chapters = MutableStateFlow(load().map { it.chapterId }.toSet())

    /** Chapters with a mark still waiting to be sent; changes as marks are queued and sent. */
    val chapters: StateFlow<Set<Long>> = _chapters.asStateFlow()

    /**
     * Chapters whose last queued mark the server refused for good (see
     * [ReadQueueFlusher]), so a screen waiting on [chapters] can tell a
     * dropped mark from a sent one. In memory only; re-marking clears it.
     */
    private val dropped = mutableSetOf<Long>()

    fun wasDropped(chapterId: Long): Boolean = synchronized(lock) { chapterId in dropped }

    fun pending(): List<Entry> = synchronized(lock) { load() }

    fun isEmpty(): Boolean = pending().isEmpty()

    fun enqueue(chapterId: Long, read: Boolean): Entry = synchronized(lock) {
        val list = load()
        val seq = (list.maxOfOrNull { it.seq } ?: 0L) + 1
        val entry = Entry(chapterId, read, seq)
        dropped -= chapterId
        save(list.filter { it.chapterId != chapterId } + entry)
        entry
    }

    /** Remove [entry] if it is still the newest mark for its chapter (it was sent). */
    fun remove(entry: Entry) = synchronized(lock) {
        val list = load()
        if (list.any { it == entry }) save(list.filter { it != entry })
    }

    /** Drop [entry] because the server refused it for good; [wasDropped] reports it. */
    fun drop(entry: Entry) = synchronized(lock) {
        val list = load()
        if (list.any { it == entry }) {
            dropped += entry.chapterId
            save(list.filter { it != entry })
        }
    }

    /** Drop whatever is queued for a chapter (a direct send just superseded it). */
    fun removeChapter(chapterId: Long) = synchronized(lock) {
        val list = load()
        if (list.any { it.chapterId == chapterId }) save(list.filter { it.chapterId != chapterId })
    }

    private fun load(): List<Entry> {
        if (!file.exists()) return emptyList()
        return try {
            MrmJson.decodeFromString(ListSerializer(Entry.serializer()), file.readText())
        } catch (e: Exception) {
            // A corrupt queue must not crash the app; the marks are lost, the
            // user can re-mark. Keep the broken file aside for inspection.
            file.renameTo(File(file.parentFile, file.name + ".corrupt"))
            emptyList()
        }
    }

    private fun save(list: List<Entry>) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(MrmJson.encodeToString(ListSerializer(Entry.serializer()), list))
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) throw IOException("could not write ${file.path}")
        }
        _chapters.value = list.map { it.chapterId }.toSet()
    }
}

object ReadQueueFlusher {
    data class Result(val sent: Int, val dropped: Int, val retry: Boolean)

    /**
     * Send every queued mark in order. A network failure (or a 5xx) stops the
     * flush and asks for a retry, keeping the rest, and so does a 401/403: a
     * wrong or rotated token must not throw marks away. Any other permanent
     * 4xx (chapter deleted on the server) drops that entry so it cannot block
     * the queue.
     */
    suspend fun flush(queue: ReadQueue, send: suspend (chapterId: Long, read: Boolean) -> Unit): Result {
        var sent = 0
        var dropped = 0
        for (e in queue.pending()) {
            try {
                send(e.chapterId, e.read)
                queue.remove(e)
                sent++
            } catch (ex: ApiException) {
                if (ex.permanent && !ex.unauthorized) {
                    queue.drop(e)
                    dropped++
                } else {
                    return Result(sent, dropped, retry = true)
                }
            } catch (ex: IOException) {
                return Result(sent, dropped, retry = true)
            }
        }
        return Result(sent, dropped, retry = false)
    }
}
