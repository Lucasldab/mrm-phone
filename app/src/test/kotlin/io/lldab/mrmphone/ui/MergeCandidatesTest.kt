package io.lldab.mrmphone.ui

import io.lldab.mrmphone.data.Series
import io.lldab.mrmphone.ui.series.mergeCandidates
import org.junit.Assert.assertEquals
import org.junit.Test

class MergeCandidatesTest {
    private fun s(id: Long, title: String, source: String, sources: List<String> = emptyList()) =
        Series(id, title, source, "reading", unread = 0, total = 0, cover = "", sources = sources)

    @Test fun same_story_first_then_shared_words_and_never_the_same_site() {
        val lib = listOf(
            s(1, "Return of the Mount Hua Sect", "mangack"),
            s(2, "Apple Farm", "asura"),
            s(3, "Return Of The Mount-Hua Sect", "asura"),
            s(4, "Mount Hua Chronicles", "mangadex"),
            s(5, "Something on mangack", "mangack"),
            s(6, "Linked already", "mangadex", sources = listOf("mangadex", "mangack")),
        )
        val got = mergeCandidates(1, "Return of the Mount Hua Sect", listOf("mangack"), lib)
        assertEquals(listOf(3L, 4L, 2L), got.map { it.id })
    }
}
