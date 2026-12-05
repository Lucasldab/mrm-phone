package io.lldab.mrmphone.data

import kotlinx.serialization.builtins.ListSerializer

/**
 * The phone's copy of the library: `library.json` (the rows) and
 * `series-<id>.json` (one detail per series). [Repository] writes every fetch
 * and every change the server confirmed (read marks, status, add, delete,
 * merge) here; read marks still in [queue] are folded in when reading, so
 * [library] and [detail] show the last server state plus what was done since,
 * online or offline, whenever that state was fetched.
 *
 * A row is only inserted into `library.json` once that file exists: a lone
 * series fetched before the library would otherwise pose as the whole library.
 */
internal class LocalLibrary(private val files: ResponseCache, private val queue: ReadQueue) {
    private val rows = ListSerializer(Series.serializer())
    private val lock = Any()

    /** The rows, unread counts including queued marks. */
    fun library(): List<Series>? = synchronized(lock) {
        val list = readLibrary() ?: return@synchronized null
        val marks = queuedMarks()
        if (marks.isEmpty()) return@synchronized list
        val delta = detailIds().mapNotNull { id -> readDetail(id)?.let { id to fold(it, marks).second } }
            .filter { it.second != 0 }.toMap()
        list.map { s -> delta[s.id]?.let { s.copy(unread = (s.unread + it).coerceAtLeast(0)) } ?: s }
    }

    /** One series, its chapters' read flags and unread count including queued marks. */
    fun detail(id: Long): SeriesDetail? = synchronized(lock) {
        val d = readDetail(id) ?: return@synchronized null
        val (chapters, delta) = fold(d, queuedMarks())
        if (delta == 0) d.copy(chapters = chapters)
        else d.copy(chapters = chapters, unread = (d.unread + delta).coerceAtLeast(0))
    }

    fun putLibrary(list: List<Series>) = synchronized(lock) { writeLibrary(list) }

    /** A fresh detail from the server; its library row follows. */
    fun putDetail(d: SeriesDetail) = synchronized(lock) {
        writeDetail(d)
        updateRow(d.id) { old -> d.toSeries().copy(latestRelease = old?.latestRelease) }
    }

    /** A fresh Series from the server (status or read call). */
    fun putSeries(s: Series) = synchronized(lock) {
        readDetail(s.id)?.let { writeDetail(it.withSeries(s)) }
        updateRow(s.id) { old ->
            if (old == null) s
            else s.copy(latestRelease = s.latestRelease ?: old.latestRelease, sources = s.sources.ifEmpty { old.sources })
        }
    }

    /**
     * The server confirmed [chapterIds] of series [seriesId] as [read] and
     * answered with [series], whose counts are taken as they are.
     */
    fun markChapters(seriesId: Long, chapterIds: Set<Long>, read: Boolean, series: Series) = synchronized(lock) {
        readDetail(seriesId)?.let { d ->
            writeDetail(d.copy(chapters = d.chapters.map { if (it.id in chapterIds) it.copy(read = read) else it }))
        }
        putSeries(series)
    }

    fun remove(id: Long) = synchronized(lock) {
        files.remove(detailName(id))
        readLibrary()?.let { list -> if (list.any { it.id == id }) writeLibrary(list.filter { it.id != id }) }
    }

    private fun queuedMarks(): Map<Long, Boolean> = queue.pending().associate { it.chapterId to it.read }

    /** [d]'s chapters with [marks] applied, and how much that moves its unread count. */
    private fun fold(d: SeriesDetail, marks: Map<Long, Boolean>): Pair<List<Chapter>, Int> {
        if (marks.isEmpty()) return d.chapters to 0
        var delta = 0
        val chapters = d.chapters.map { c ->
            val read = marks[c.id]
            if (read == null || read == c.read) c
            else { delta += if (read) -1 else 1; c.copy(read = read) }
        }
        return chapters to delta
    }

    private fun detailIds(): List<Long> =
        files.names().mapNotNull { DETAIL.matchEntire(it)?.groupValues?.get(1)?.toLongOrNull() }

    private fun updateRow(id: Long, f: (Series?) -> Series?) {
        val list = readLibrary() ?: return
        val old = list.firstOrNull { it.id == id }
        val new = f(old) ?: return
        writeLibrary(if (old == null) list + new else list.map { if (it.id == id) new else it })
    }

    private fun readLibrary(): List<Series>? = files.get(LIBRARY)?.let { MrmJson.decodeFromString(rows, it) }

    private fun writeLibrary(list: List<Series>) = files.put(LIBRARY, MrmJson.encodeToString(rows, list))

    private fun readDetail(id: Long): SeriesDetail? =
        files.get(detailName(id))?.let { MrmJson.decodeFromString(SeriesDetail.serializer(), it) }

    private fun writeDetail(d: SeriesDetail) =
        files.put(detailName(d.id), MrmJson.encodeToString(SeriesDetail.serializer(), d))

    private fun detailName(id: Long) = "series-$id.json"

    private companion object {
        const val LIBRARY = "library.json"
        val DETAIL = Regex("""series-(\d+)\.json""")
    }
}
