package io.lldab.mrmphone.ui.series

import io.lldab.mrmphone.data.Series

/** Title with case, punctuation and spacing ignored (mrm's `likely_duplicates` key). */
internal fun titleKey(title: String): String =
    title.lowercase().filter { it.isLetterOrDigit() }

private fun words(title: String): Set<String> =
    title.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length > 2 }.toSet()

/**
 * Library series that can be merged into one with [title] on [sources]: not
 * itself and on none of the same sites (the server refuses those). The same
 * story under another site's spelling comes first, then the most title words
 * in common, then alphabetical.
 */
internal fun mergeCandidates(
    selfId: Long,
    title: String,
    sources: List<String>,
    library: List<Series>,
): List<Series> {
    val key = titleKey(title)
    val mine = words(title)
    return library
        .filter { it.id != selfId && it.allSources.none { s -> s in sources } }
        .sortedWith(
            compareByDescending<Series> { titleKey(it.title) == key }
                .thenByDescending { (words(it.title) intersect mine).size }
                .thenBy { it.title.lowercase() },
        )
}
