package io.lldab.mrmphone.data

import io.lldab.mrmphone.Fixtures
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class RepositoryTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var server: MockWebServer
    private lateinit var repo: Repository
    private lateinit var queue: ReadQueue
    private lateinit var pageCache: PageCache
    private var settings = AppSettings()
    private val scheduled = mutableListOf<String>()

    private val scheduler = object : WorkScheduler {
        override fun scheduleFlush() { scheduled += "flush" }
        override fun schedulePrefetch(seriesId: Long, chapterIds: List<Long>) { scheduled += "prefetch:$chapterIds" }
    }

    @Before fun setUp() {
        server = MockWebServer().apply { start() }
        settings = AppSettings(serverUrl = server.url("/").toString().trimEnd('/'), token = "t")
        queue = ReadQueue(File(tmp.root, "q.json"))
        pageCache = PageCache(File(tmp.root, "pages"))
        repo = Repository(
            api = ApiClient(buildHttpClient { settings }) { settings },
            queue = queue,
            pageCache = pageCache,
            responses = ResponseCache(File(tmp.root, "responses")),
            scheduler = scheduler,
            settings = { settings },
        )
    }

    @After fun tearDown() = runCatching { server.shutdown() }.let { }

    private fun json(name: String) = MockResponse().setBody(Fixtures.read(name))

    @Test fun mark_read_offline_is_queued_and_flush_scheduled() = runTest {
        server.shutdown() // hearth unreachable
        val result = repo.markRead(103, true)
        assertNull(result)
        assertEquals(listOf(103L to true), queue.pending().map { it.chapterId to it.read })
        assertEquals(listOf("flush"), scheduled)
    }

    @Test fun mark_read_online_clears_a_stale_queued_mark() = runTest {
        queue.enqueue(103, false)
        server.enqueue(json("read_response.json"))
        val s = repo.markRead(103, true)
        assertEquals(1, s!!.unread)
        assertTrue(queue.isEmpty())
    }

    @Test fun read_through_clears_queued_marks_up_to_the_chapter_only() = runTest {
        server.enqueue(json("series_detail.json"))
        val d = repo.series(12).value
        queue.enqueue(102, false)
        queue.enqueue(104, false)

        server.enqueue(json("read_through_response.json"))
        val r = repo.markReadThrough(d, d.chapters.first { it.id == 103L })

        assertEquals(3, r.marked)
        assertEquals(listOf(104L), queue.pending().map { it.chapterId })
    }

    @Test fun read_through_marks_prefetched_copies_up_to_the_chapter_only() = runTest {
        server.enqueue(json("series_detail.json"))
        val d = repo.series(12).value
        pageCache.writeMeta(PageCache.Meta(102, seriesId = 12, pageCount = 1, complete = true, read = false))
        pageCache.writeMeta(PageCache.Meta(104, seriesId = 12, pageCount = 1, complete = true, read = false))

        server.enqueue(json("read_through_response.json"))
        repo.markReadThrough(d, d.chapters.first { it.id == 103L })

        assertTrue(pageCache.meta(102)!!.read)
        assertFalse(pageCache.meta(104)!!.read)
    }

    @Test fun read_through_offline_fails_and_queues_nothing() = runTest {
        server.enqueue(json("series_detail.json"))
        val d = repo.series(12).value
        queue.enqueue(102, false)
        server.shutdown()

        assertThrows(java.io.IOException::class.java) {
            kotlinx.coroutines.runBlocking { repo.markReadThrough(d, d.chapters.first { it.id == 103L }) }
        }

        assertEquals(listOf(102L to false), queue.pending().map { it.chapterId to it.read })
        assertTrue(scheduled.isEmpty())
    }

    @Test fun series_falls_back_to_last_copy_offline_with_queue_overlay() = runTest {
        server.enqueue(json("series_detail.json"))
        assertEquals(false, repo.series(12).offline)
        server.shutdown()
        queue.enqueue(104, true)
        val r = repo.series(12)
        assertTrue(r.offline)
        assertTrue(r.value.chapters.first { it.id == 104L }.read)
    }

    @Test fun prefetch_schedules_next_two_unread() = runTest {
        server.enqueue(json("series_detail.json"))
        val d = repo.series(12).value
        repo.prefetchAfter(d, 102)
        assertEquals(listOf("prefetch:[103, 104]"), scheduled)
        settings = settings.copy(prefetch = false)
        repo.prefetchAfter(d, 102)
        assertEquals(1, scheduled.size)
    }

    /**
     * Serves a [count]-page chapter 103 by path (pages may be requested in any
     * order), page n answering "page<n>" or [failPage] answering 500, and
     * records the most page requests ever in flight at once.
     */
    private fun pageServer(count: Int, failPage: Int? = null, revision: String = "1"): AtomicInteger {
        val inFlight = AtomicInteger()
        val maxInFlight = AtomicInteger()
        val list = (0 until count).joinToString(",") { "\"/api/chapters/103/pages/$it?v=$revision\"" }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path == "/api/chapters/103/pages") {
                    return MockResponse().setBody("""{"chapter_id":103,"pages":[$list]}""")
                }
                val n = path.substringBefore('?').substringAfterLast('/').toInt()
                maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
                Thread.sleep(50)
                inFlight.decrementAndGet()
                return if (n == failPage) MockResponse().setResponseCode(500)
                else MockResponse().setBody("page$n")
            }
        }
        return maxInFlight
    }

    @Test fun download_chapter_fetches_a_few_pages_at_once_in_their_places() = runTest {
        val maxInFlight = pageServer(count = 10)
        repo.downloadChapter(seriesId = 12, chapterId = 103, protect = setOf(103))
        assertTrue(pageCache.isComplete(103))
        assertTrue("pages overlapped: ${maxInFlight.get()}", maxInFlight.get() > 1)
        assertTrue("at most $PAGE_DOWNLOADS: ${maxInFlight.get()}", maxInFlight.get() <= PAGE_DOWNLOADS)
        (0 until 10).forEach { assertEquals("page$it", pageCache.pageFile(103, it).readText()) }
    }

    @Test fun download_chapter_failure_is_rethrown_and_leaves_it_incomplete() = runTest {
        pageServer(count = 6, failPage = 2)
        val e = assertThrows(ApiException::class.java) {
            kotlinx.coroutines.runBlocking { repo.downloadChapter(seriesId = 12, chapterId = 103, protect = setOf(103)) }
        }
        assertEquals(500, e.code)
        assertFalse(pageCache.isComplete(103))
        assertNull(pageCache.localPage(103, 2))

        // A retry fetches only what is missing and completes the chapter.
        val missing = (0 until 6).count { pageCache.localPage(103, it) == null }
        val before = server.requestCount
        pageServer(count = 6)
        repo.downloadChapter(seriesId = 12, chapterId = 103, protect = setOf(103))
        assertTrue(pageCache.isComplete(103))
        assertEquals("page list + missing pages only", 1 + missing, server.requestCount - before)
    }

    @Test fun download_chapter_fills_cache_and_pages_then_come_from_disk() = runTest {
        pageServer(count = 3)
        repo.downloadChapter(seriesId = 12, chapterId = 103, protect = setOf(103))
        assertTrue(pageCache.isComplete(103))
        server.shutdown()
        val pages = repo.pages(103)
        assertEquals(3, pages.size)
        assertTrue(pages.all { it.model is File })
        assertEquals("page2", (pages[2].model as File).readText())
    }

    @Test fun a_prefetched_chapter_the_source_replaced_is_swapped_for_the_new_pages() = runTest {
        pageServer(count = 2)
        repo.downloadChapter(seriesId = 12, chapterId = 103, protect = setOf(103))
        val shown = repo.pages(103)
        assertTrue("opens from disk", shown.all { it.model is File })

        assertNull("same revision: keep them", repo.replacedPages(103, shown))
        assertTrue(pageCache.isComplete(103))

        pageServer(count = 3, revision = "2")
        val now = repo.replacedPages(103, shown)!!
        assertEquals(
            (0 until 3).map { settings.serverUrl + "/api/chapters/103/pages/$it?v=2" },
            now.map { it.model },
        )
        assertFalse("the old copy is gone", pageCache.isComplete(103))
    }

    @Test fun a_copy_saved_before_revisions_is_replaced() = runTest {
        pageCache.writeMeta(PageCache.Meta(103, seriesId = 12, pageCount = 1, complete = true))
        pageCache.writePage(103, 0, "wrong".toByteArray())
        pageServer(count = 2)
        assertEquals(2, repo.replacedPages(103, repo.pages(103))!!.size)
    }

    @Test fun a_prefetched_chapter_survives_a_failed_check() = runTest {
        pageServer(count = 2)
        repo.downloadChapter(seriesId = 12, chapterId = 103, protect = setOf(103))
        val shown = repo.pages(103)
        server.shutdown()
        assertTrue(runCatching { repo.replacedPages(103, shown) }.isFailure)
        assertTrue(pageCache.isComplete(103))
    }

    @Test fun a_half_downloaded_chapter_never_mixes_two_revisions() = runTest {
        pageServer(count = 3, failPage = 2)
        runCatching { repo.downloadChapter(seriesId = 12, chapterId = 103, protect = setOf(103)) }
        pageServer(count = 3, revision = "2")
        assertTrue(repo.pages(103).none { it.model is File })
    }

    @Test fun online_pages_are_absolute_server_urls() = runTest {
        server.enqueue(json("pages.json"))
        val pages = repo.pages(103)
        assertEquals(settings.serverUrl + "/api/chapters/103/pages/0", pages[0].model)
    }

    @Test fun delete_series_clears_its_local_state_only() = runTest {
        server.enqueue(json("series_detail.json"))
        val d = repo.series(12).value
        queue.enqueue(104, true)
        pageCache.writeMeta(PageCache.Meta(103, seriesId = 12, pageCount = 1, complete = true))
        pageCache.writePage(103, 0, "p".toByteArray())
        pageCache.writeMeta(PageCache.Meta(900, seriesId = 99, pageCount = 1, complete = true))
        pageCache.writePage(900, 0, "q".toByteArray())

        server.enqueue(MockResponse().setResponseCode(204))
        repo.deleteSeries(d)

        val req = server.let { it.takeRequest(); it.takeRequest() }
        assertEquals("DELETE", req.method)
        assertEquals("/api/series/12", req.path)
        assertTrue(queue.isEmpty())
        assertFalse(pageCache.isComplete(103))
        assertTrue("other series keeps its pages", pageCache.isComplete(900))
        server.shutdown()
        assertThrows(java.io.IOException::class.java) { kotlinx.coroutines.runBlocking { repo.series(12) } }
    }

    @Test fun delete_series_offline_fails_and_keeps_everything() = runTest {
        server.enqueue(json("series_detail.json"))
        val d = repo.series(12).value
        queue.enqueue(104, true)
        server.shutdown()
        assertThrows(java.io.IOException::class.java) { kotlinx.coroutines.runBlocking { repo.deleteSeries(d) } }
        assertFalse(queue.isEmpty())
        assertTrue(repo.series(12).offline)
    }

    /** Fetch library + series 12 online, so both offline copies exist. */
    private suspend fun primeOfflineCopy(): SeriesDetail {
        server.enqueue(json("library.json"))
        repo.library()
        server.enqueue(json("series_detail.json"))
        return repo.series(12).value
    }

    private suspend fun offlineLibrary(): List<Series> = repo.library().also { assertTrue(it.offline) }.value

    private suspend fun offlineSeries(id: Long): SeriesDetail = repo.series(id).also { assertTrue(it.offline) }.value

    @Test fun mark_read_online_shows_in_the_offline_copy() = runTest {
        primeOfflineCopy()
        server.enqueue(json("read_response.json"))
        repo.markRead(103, true)
        server.shutdown()

        assertTrue(offlineSeries(12).chapters.first { it.id == 103L }.read)
        assertEquals(1, offlineLibrary().first { it.id == 12L }.unread)
    }

    @Test fun prefetch_after_an_online_mark_skips_it_offline() = runTest {
        primeOfflineCopy()
        server.enqueue(json("read_response.json"))
        repo.markRead(103, true)
        server.shutdown()

        repo.prefetchAfter(offlineSeries(12), 102)
        assertEquals(listOf("prefetch:[104]"), scheduled)
    }

    @Test fun mark_read_offline_shows_in_the_offline_library() = runTest {
        primeOfflineCopy()
        server.shutdown()
        repo.markRead(103, true)
        // the series fetch left the row at the detail's 2 unread; one more read leaves 1
        assertEquals(1, offlineLibrary().first { it.id == 12L }.unread)
        assertTrue(offlineSeries(12).chapters.first { it.id == 103L }.read)
    }

    @Test fun read_through_online_shows_in_the_offline_copy() = runTest {
        val d = primeOfflineCopy()
        server.enqueue(json("read_through_response.json"))
        repo.markReadThrough(d, d.chapters.first { it.id == 103L })
        server.shutdown()

        val chapters = offlineSeries(12).chapters
        assertEquals(listOf(101L, 102L, 103L), chapters.filter { it.read }.map { it.id })
        assertEquals(1, offlineLibrary().first { it.id == 12L }.unread)
    }

    @Test fun status_change_online_shows_in_the_offline_copy() = runTest {
        primeOfflineCopy()
        server.enqueue(json("series.json")) // status -> paused
        repo.setStatus(12, "paused")
        server.shutdown()

        assertEquals("paused", offlineSeries(12).status)
        assertEquals("paused", offlineLibrary().first { it.id == 12L }.status)
        assertEquals("sources survive a Series without them", listOf("asura", "mangack"), offlineSeries(12).sources)
    }

    @Test fun up_to_date_online_marks_every_chapter_read_offline() = runTest {
        primeOfflineCopy()
        server.enqueue(MockResponse().setBody(Fixtures.read("series.json").replace("paused", "up_to_date")))
        repo.setStatus(12, "up_to_date")
        server.shutdown()

        assertTrue(offlineSeries(12).chapters.all { it.read })
    }

    @Test fun delete_series_drops_it_from_the_offline_library() = runTest {
        val d = primeOfflineCopy()
        server.enqueue(MockResponse().setResponseCode(204))
        repo.deleteSeries(d)
        server.shutdown()

        assertEquals(listOf(7L), offlineLibrary().map { it.id })
    }

    @Test fun merge_drops_the_merged_series_from_the_offline_library() = runTest {
        primeOfflineCopy()
        server.enqueue(json("series_detail.json"))
        repo.mergeSeries(keep = 12, from = 7)
        server.shutdown()

        assertEquals(listOf(12L), offlineLibrary().map { it.id })
        assertEquals(listOf("asura", "mangack"), offlineLibrary().single().sources)
    }

    @Test fun added_series_is_in_the_offline_library() = runTest {
        server.enqueue(MockResponse().setBody("[]"))
        repo.library()
        server.enqueue(json("series_detail.json"))
        repo.add(SearchHit("Solo Leveling: Ragnarok", "asura", "https://example.org/sl"))
        server.shutdown()

        assertEquals(listOf(12L), offlineLibrary().map { it.id })
    }

    @Test fun flushed_marks_show_in_the_offline_copy() = runTest {
        primeOfflineCopy()
        queue.enqueue(103, true)
        server.enqueue(json("read_response.json"))
        repo.flushQueue()
        server.shutdown()

        assertEquals(1, offlineLibrary().first { it.id == 12L }.unread)
    }

    @Test fun marks_queued_when_the_library_is_fetched_count_in_it() = runTest {
        server.enqueue(json("series_detail.json"))
        repo.series(12)
        queue.enqueue(103, true) // unread on the server: one fewer unread
        queue.enqueue(101, true) // already read there: no change
        server.enqueue(json("library.json")) // series 12 at 3 unread

        assertEquals(2, repo.library().value.first { it.id == 12L }.unread)
        server.shutdown()
        assertEquals(2, offlineLibrary().first { it.id == 12L }.unread)
    }

    @Test fun marks_queued_when_a_series_is_fetched_count_in_it() = runTest {
        server.enqueue(json("library.json"))
        repo.library()
        queue.enqueue(103, true)
        server.enqueue(json("series_detail.json")) // 2 unread: 103, 104

        val d = repo.series(12).value
        assertEquals(1, d.unread)
        assertEquals(listOf(101L, 102L, 103L), d.chapters.filter { it.read }.map { it.id })
        server.shutdown()
        assertEquals(1, offlineSeries(12).unread)
        assertEquals(1, offlineLibrary().first { it.id == 12L }.unread)
    }

    @Test fun a_queued_mark_counts_once_after_it_is_flushed() = runTest {
        primeOfflineCopy()
        queue.enqueue(103, true)
        server.enqueue(json("read_response.json")) // 1 unread
        repo.flushQueue()
        server.shutdown()

        assertEquals(1, offlineLibrary().first { it.id == 12L }.unread)
        assertEquals(1, offlineSeries(12).unread)
    }

    @Test fun an_offline_unmark_counts_in_the_offline_copy() = runTest {
        primeOfflineCopy()
        server.shutdown()
        repo.markRead(102, false)

        assertEquals(3, offlineLibrary().first { it.id == 12L }.unread)
        assertEquals(3, offlineSeries(12).unread)
        assertFalse(offlineSeries(12).chapters.first { it.id == 102L }.read)
    }

    @Test fun the_local_series_follows_marks_online_and_offline() = runTest {
        primeOfflineCopy()
        server.enqueue(json("read_response.json"))
        repo.markRead(103, true)
        repo.localSeries(12)!!.let {
            assertEquals(listOf(101L, 102L, 103L), it.chapters.filter { c -> c.read }.map { c -> c.id })
            assertEquals("the server's count", 1, it.unread)
        }

        server.shutdown()
        repo.markRead(104, true)
        val local = repo.localSeries(12)!!
        assertTrue(local.chapters.all { it.read })
        assertEquals(0, local.unread)
        assertEquals("what the offline view shows", offlineSeries(12), local)
        assertNull(repo.localSeries(99))
    }

    @Test fun a_fetch_syncs_the_read_flag_of_prefetched_chapters() = runTest {
        pageCache.writeMeta(PageCache.Meta(103, seriesId = 12, pageCount = 1, complete = true, read = true))
        server.enqueue(json("series_detail.json")) // 103 unread on the server
        repo.series(12)
        assertFalse(pageCache.meta(103)!!.read)
    }

    @Test fun the_chapter_open_in_the_reader_is_never_evicted() = runTest {
        pageCache.writeMeta(PageCache.Meta(103, seriesId = 12, pageCount = 1, complete = true))
        pageCache.writePage(103, 0, "p".toByteArray())
        pageCache.writeMeta(PageCache.Meta(104, seriesId = 12, pageCount = 1, complete = true))
        pageCache.writePage(104, 0, "q".toByteArray())

        repo.pages(103) // open in the reader
        repo.trimCache(capMb = 0)
        assertTrue(pageCache.isComplete(103))
        assertFalse(pageCache.isComplete(104))

        repo.closeChapter(103)
        repo.trimCache(capMb = 0)
        assertFalse(pageCache.isComplete(103))
    }

    @Test fun clearing_the_cache_spares_the_open_chapter() = runTest {
        pageCache.writeMeta(PageCache.Meta(103, seriesId = 12, pageCount = 1, complete = true))
        pageCache.writePage(103, 0, "p".toByteArray())
        pageCache.writeMeta(PageCache.Meta(104, seriesId = 12, pageCount = 1, complete = true))
        pageCache.writePage(104, 0, "q".toByteArray())

        repo.pages(103) // open in the reader
        repo.clearCache()
        assertTrue(pageCache.isComplete(103))
        assertFalse(pageCache.isComplete(104))
        assertEquals(pageCache.totalBytes(), repo.cacheBytes())

        repo.closeChapter(103)
        repo.clearCache()
        assertEquals(0, repo.cacheBytes())
    }

    @Test fun flush_at_start_only_with_marks_queued() = runTest {
        repo.flushIfQueued()
        assertTrue(scheduled.isEmpty())
        assertEquals(0, repo.queuedMarks())

        queue.enqueue(103, true)
        repo.flushIfQueued()
        assertEquals(listOf("flush"), scheduled)
        assertEquals(1, repo.queuedMarks())
    }
}
