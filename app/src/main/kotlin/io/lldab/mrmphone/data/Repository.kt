package io.lldab.mrmphone.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** A value plus whether it came from the offline copy instead of the server. */
data class Loaded<T>(val value: T, val offline: Boolean = false)

/** Named JSON files on disk, written atomically; the store under [LocalLibrary]. */
class ResponseCache(private val dir: File) {
    fun put(name: String, text: String) {
        dir.mkdirs()
        val tmp = File(dir, "$name.tmp")
        tmp.writeText(text)
        tmp.renameTo(File(dir, name))
    }

    fun get(name: String): String? = File(dir, name).takeIf { it.isFile }?.readText()

    fun names(): List<String> = dir.list()?.toList().orEmpty()

    fun remove(name: String) {
        File(dir, name).delete()
    }
}

/** One page of a chapter for the reader: a cached [File] or a server URL. */
data class PageRef(val index: Int, val model: Any)

interface WorkScheduler {
    fun scheduleFlush()
    fun schedulePrefetch(seriesId: Long, chapterIds: List<Long>)
}

/** Pages of one chapter fetched at once when prefetching. */
const val PAGE_DOWNLOADS = 4

class Repository(
    private val api: ApiClient,
    private val queue: ReadQueue,
    private val pageCache: PageCache,
    private val responses: ResponseCache,
    private val scheduler: WorkScheduler,
    private val settings: () -> AppSettings,
) {
    private val local = LocalLibrary(responses, queue)

    /** Chapters open in the reader: never evicted while open. */
    private val open = ConcurrentHashMap.newKeySet<Long>()

    /** Network failure (not an HTTP error from a reachable server). */
    private fun isOffline(e: Throwable) = e is IOException && e !is ApiException

    suspend fun library(): Loaded<List<Series>> = withContext(Dispatchers.IO) {
        try {
            val list = api.library()
            local.putLibrary(list)
            Loaded(local.library() ?: list)
        } catch (e: IOException) {
            val cached = if (isOffline(e)) local.library() else null
            Loaded(cached ?: throw e, offline = true)
        }
    }

    suspend fun series(id: Long): Loaded<SeriesDetail> = withContext(Dispatchers.IO) {
        try {
            Loaded(remember(api.series(id)))
        } catch (e: IOException) {
            val cached = if (isOffline(e)) local.detail(id) else null
            cached ?: throw e
            Loaded(cached, offline = true)
        }
    }

    /**
     * Series [id] as the phone holds it, no network: the last fetch plus every
     * change since, queued marks included. What [series] shows offline and
     * what prefetch reads; null if the series was never fetched.
     */
    suspend fun localSeries(id: Long): SeriesDetail? = withContext(Dispatchers.IO) { local.detail(id) }

    /**
     * A detail fresh from the server: into the local copy, and the read flags
     * of its prefetched chapters follow it (marks made elsewhere, e.g. the
     * TUI, change eviction order). Returns it with queued marks folded in.
     */
    private fun remember(d: SeriesDetail): SeriesDetail {
        local.putDetail(d)
        val shown = local.detail(d.id) ?: d
        shown.chapters.forEach { pageCache.setRead(it.id, it.read) }
        return shown
    }

    suspend fun refresh(id: Long): SeriesDetail = withContext(Dispatchers.IO) { remember(api.refresh(id)) }

    /** Set a series' status; `up_to_date` also marks every chapter read (as the server does). */
    suspend fun setStatus(id: Long, status: String): Series = withContext(Dispatchers.IO) {
        val s = api.setStatus(id, status)
        if (status == SeriesStatus.UpToDate.wire) {
            val ids = local.detail(id)?.chapters?.map { it.id }?.toSet().orEmpty()
            local.markChapters(id, ids, read = true, series = s)
            ids.forEach { pageCache.setRead(it, true) }
        } else {
            local.putSeries(s)
        }
        s
    }

    /**
     * Delete a series on the server, then drop what the phone holds for it:
     * the offline copy, prefetched pages and queued read marks. Online only:
     * an offline failure throws and leaves everything in place.
     */
    suspend fun deleteSeries(detail: SeriesDetail) = withContext(Dispatchers.IO) {
        api.deleteSeries(detail.id)
        local.remove(detail.id)
        val chapterIds = detail.chapters.map { it.id }.toSet()
        chapterIds.forEach { queue.removeChapter(it) }
        pageCache.entries()
            .map { it.chapterId }
            .filter { it in chapterIds || pageCache.meta(it)?.seriesId == detail.id }
            .forEach { pageCache.delete(it) }
    }

    /**
     * Merge [from] into [keep] on the server, then drop the phone's copies of
     * [from]: its library row, offline detail and prefetched pages (prefetch
     * fetches them again under [keep]). Online only.
     */
    suspend fun mergeSeries(keep: Long, from: Long): SeriesDetail = withContext(Dispatchers.IO) {
        val d = api.mergeSeries(keep, from)
        local.remove(from)
        pageCache.entries()
            .map { it.chapterId }
            .filter { pageCache.meta(it)?.seriesId == from }
            .forEach { pageCache.delete(it) }
        remember(d)
    }

    /**
     * Mark a chapter read/unread. Online: the server's answer (fresh Series).
     * Offline: queued for [ReadQueueWorker] and null is returned. Either way
     * the local copy shows the mark at once.
     */
    suspend fun markRead(chapterId: Long, read: Boolean): Series? = withContext(Dispatchers.IO) {
        pageCache.setRead(chapterId, read)
        try {
            val r = api.markRead(chapterId, read)
            queue.removeChapter(chapterId)
            local.markChapters(r.series.id, setOf(chapterId), read, r.series)
            r.series
        } catch (e: IOException) {
            if (e is ApiException && e.permanent) throw e
            queue.enqueue(chapterId, read)
            scheduler.scheduleFlush()
            null
        }
    }

    /**
     * Mark every chapter of [detail] up to [chapter] read. Online only: an
     * offline failure throws and queues nothing, since the queue is per
     * chapter. On success, queued marks for those chapters are dropped so a
     * stale "unread" cannot undo this.
     */
    suspend fun markReadThrough(detail: SeriesDetail, chapter: Chapter): ReadThroughResponse =
        withContext(Dispatchers.IO) {
            val r = api.markReadThrough(chapter.id)
            val through = detail.chapters.filter { it.number <= chapter.number }.map { it.id }.toSet()
            through.forEach {
                queue.removeChapter(it)
                pageCache.setRead(it, true)
            }
            local.markChapters(detail.id, through, read = true, series = r.series)
            r
        }

    /**
     * Pages for the reader, preferring prefetched files. Opens the chapter:
     * its pages are not evicted until [closeChapter].
     */
    suspend fun pages(chapterId: Long): List<PageRef> = withContext(Dispatchers.IO) {
        open += chapterId
        pageCache.touch(chapterId)
        val meta = pageCache.meta(chapterId)
        if (meta != null && pageCache.isComplete(chapterId)) {
            return@withContext (0 until meta.pageCount).map { PageRef(it, pageCache.pageFile(chapterId, it)) }
        }
        currentPages(chapterId)
    }

    /**
     * Pages to show instead of [shown], or null to keep them: a prefetched
     * copy opens without asking the server, so this asks afterwards whether
     * the source has replaced the chapter since. Throws when it cannot tell.
     */
    suspend fun replacedPages(chapterId: Long, shown: List<PageRef>): List<PageRef>? = withContext(Dispatchers.IO) {
        if (shown.none { it.model is File }) return@withContext null
        val before = pageCache.meta(chapterId)?.paths
        val now = currentPages(chapterId)
        if (now.isEmpty() || before == pageCache.meta(chapterId)?.paths) null else now
    }

    /** The server's page list, with files already here for the same revision. */
    private suspend fun currentPages(chapterId: Long): List<PageRef> {
        val paths = api.pages(chapterId).pages
        dropReplaced(chapterId, paths)
        return paths.mapIndexed { i, p -> PageRef(i, pageCache.localPage(chapterId, i) ?: api.url(p)) }
    }

    /** Delete local pages that came from another page list than [paths]. */
    private fun dropReplaced(chapterId: Long, paths: List<String>) {
        if (paths.isNotEmpty() && pageCache.meta(chapterId)?.paths != paths) pageCache.delete(chapterId)
    }

    /** After opening [chapterId]: queue the next unread chapters for download. */
    fun prefetchAfter(detail: SeriesDetail, chapterId: Long) {
        if (!settings().prefetch) return
        val targets = Prefetch.targets(detail.chapters, chapterId)
            .filter { !pageCache.isComplete(it.id) }
        if (targets.isNotEmpty()) scheduler.schedulePrefetch(detail.id, targets.map { it.id })
    }

    /** Download one chapter into the page cache (worker side). */
    suspend fun downloadChapter(seriesId: Long, chapterId: Long, protect: Set<Long>) = withContext(Dispatchers.IO) {
        if (pageCache.isComplete(chapterId)) return@withContext
        val paths = api.pages(chapterId).pages
        val read = pageCache.meta(chapterId)?.read
            ?: local.detail(seriesId)?.chapters?.firstOrNull { it.id == chapterId }?.read
            ?: false
        dropReplaced(chapterId, paths)
        pageCache.writeMeta(
            PageCache.Meta(chapterId, seriesId, paths.size, complete = false, read = read,
                lastAccess = System.currentTimeMillis(), paths = paths),
        )
        // A few pages at a time; each lands in its own indexed file, so order
        // is kept. The first failure cancels the rest and is rethrown.
        val gate = Semaphore(PAGE_DOWNLOADS)
        coroutineScope {
            paths.mapIndexed { i, p ->
                async {
                    if (pageCache.localPage(chapterId, i) == null) {
                        gate.withPermit { pageCache.writePage(chapterId, i, api.bytes(p)) }
                    }
                }
            }.awaitAll()
        }
        pageCache.meta(chapterId)?.let { pageCache.writeMeta(it.copy(complete = true)) }
        enforce(settings().cacheCapMb, protect)
    }

    /** The reader left [chapterId]: its pages may be evicted again. */
    fun closeChapter(chapterId: Long) {
        open -= chapterId
    }

    /** Evict prefetched pages down to [capMb], sparing chapters open in the reader. */
    fun trimCache(capMb: Int) = enforce(capMb)

    /** Drop every prefetched page except those of chapters open in the reader. */
    fun clearCache() = enforce(0)

    fun cacheBytes(): Long = pageCache.totalBytes()

    private fun enforce(capMb: Int, protect: Set<Long> = emptySet()) {
        pageCache.enforce(capMb * 1024L * 1024L, protect + open)
    }

    suspend fun search(q: String): SearchResponse = api.search(q)

    suspend fun add(hit: SearchHit): SeriesDetail = withContext(Dispatchers.IO) {
        remember(api.addSeries(hit.source, hit.sourceUrl))
    }

    suspend fun health(): Health = api.health()

    /** Read marks waiting for a connection. */
    fun queuedMarks(): Int = queue.pending().size

    /** Chapters whose read mark is waiting for a connection, as it changes. */
    val queuedChapters: StateFlow<Set<Long>> get() = queue.chapters

    /** Whether the last queued mark for [chapterId] was refused by the server instead of sent. */
    fun markWasDropped(chapterId: Long): Boolean = queue.wasDropped(chapterId)

    /** At start: schedule a flush if marks were left queued. */
    fun flushIfQueued() {
        if (!queue.isEmpty()) scheduler.scheduleFlush()
    }

    suspend fun flushQueue(): ReadQueueFlusher.Result =
        ReadQueueFlusher.flush(queue) { id, read ->
            val r = api.markRead(id, read)
            local.markChapters(r.series.id, setOf(id), read, r.series)
        }
}
