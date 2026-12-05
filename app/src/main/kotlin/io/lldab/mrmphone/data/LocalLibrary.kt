package io.lldab.mrmphone.data

import kotlinx.serialization.builtins.ListSerializer

/**
 * The phone's copy of the library: `library.json` (the rows) and
 * `series-<id>.json` (one detail per series). [Repository] writes every fetch
 * and every change it makes (read marks, status, add, delete, merge) here, so
 * the offline view is the last online view plus what was done since.
 *
 * A row is only inserted into `library.json` once that file exists: a lone
 * series fetched before the library would otherwise pose as the whole library.
 */
internal class LocalLibrary(private val files: ResponseCache) {
    private val rows = ListSerializer(Series.serializer())
    private val lock = Any()

    fun library(): List<Series>? = synchronized(lock) { readLibrary() }

    fun detail(id: Long): SeriesDetail? = synchronized(lock) { readDetail(id) }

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
     * Set the read flag of [chapterIds] in series [seriesId]. With [series]
     * (the server's answer) its counts are taken as they are; without (an
     * offline mark) the unread count moves by the chapters that changed.
     */
    fun markChapters(seriesId: Long, chapterIds: Set<Long>, read: Boolean, series: Series? = null) = synchronized(lock) {
        val d = readDetail(seriesId)
        var changed = 0
        if (d != null) {
            val chapters = d.chapters.map {
                if (it.id in chapterIds && it.read != read) { changed++; it.copy(read = read) } else it
            }
            writeDetail(d.copy(chapters = chapters))
        }
        if (series != null) {
            putSeries(series)
        } else if (changed > 0) {
            val delta = if (read) -changed else changed
            readDetail(seriesId)?.let { writeDetail(it.copy(unread = (it.unread + delta).coerceAtLeast(0))) }
            updateRow(seriesId) { old -> old?.copy(unread = (old.unread + delta).coerceAtLeast(0)) }
        }
    }

    fun remove(id: Long) = synchronized(lock) {
        files.remove(detailName(id))
        readLibrary()?.let { list -> if (list.any { it.id == id }) writeLibrary(list.filter { it.id != id }) }
    }

    /** The series a chapter belongs to, from the cached details. */
    fun seriesOf(chapterId: Long): Long? = synchronized(lock) {
        files.names()
            .mapNotNull { DETAIL.matchEntire(it)?.groupValues?.get(1)?.toLongOrNull() }
            .firstOrNull { id -> readDetail(id)?.chapters?.any { it.id == chapterId } == true }
    }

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
