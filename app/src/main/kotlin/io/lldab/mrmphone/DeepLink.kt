package io.lldab.mrmphone

/** Where an ntfy tap (or any mrmphone:// link) should land. */
sealed interface DeepLink {
    data object Library : DeepLink
    data class Series(val id: Long) : DeepLink

    companion object {
        /** mrmphone://series/{id} and mrmphone://library; anything else is null. */
        fun parse(uri: String?): DeepLink? {
            if (uri == null) return null
            val t = uri.trim()
            val prefix = listOf("mrmphone://", "${BuildConfig.DEEP_LINK_SCHEME}://").firstOrNull { t.startsWith(it) }
                ?: return null
            val rest = t.removePrefix(prefix)
            val parts = rest.substringBefore('?').substringBefore('#').trim('/').split('/')
            return when {
                parts.size == 1 && parts[0] == "library" -> Library
                parts.size == 2 && parts[0] == "series" -> parts[1].toLongOrNull()?.takeIf { it > 0 }?.let { Series(it) }
                else -> null
            }
        }
    }
}
