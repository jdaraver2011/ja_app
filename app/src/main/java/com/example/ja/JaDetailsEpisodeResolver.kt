package com.example.ja

import java.time.LocalDate

/** Resolves the initial details season and Play target from the same watch state. */
internal object JaDetailsEpisodeResolver {
    data class Target(val season: Int, val episode: Pair<Int, Int>?)

    suspend fun resolve(
        id: Int, seasons: List<Int>, requested: Pair<Int, Int>?, history: List<WatchItem>,
        watched: Set<String>, delayUnreleased: Boolean, loadEpisodes: suspend (Int) -> List<EpisodeItem>
    ): Target? {
        val available = seasons.filter { it > 0 }.distinct().sorted()
        if (available.isEmpty()) return null
        fun isWatched(s: Int, e: Int) = WatchedStore.key(id, "tv", s, e) in watched
        fun valid(pair: Pair<Int, Int>) = pair.first in available && pair.second > 0 &&
            !isWatched(pair.first, pair.second)
        val rows = history.filter { it.mediaId == id && it.mediaType == "tv" &&
            it.season in available && it.episode > 0 }.sortedByDescending { it.updatedAt }
        val resume = requested?.takeIf(::valid) ?: rows.firstOrNull {
            it.positionMs > 0 && !isWatched(it.season, it.episode)
        }?.let { it.season to it.episode }
        val prefix = "tv:$id:"
        val marked = watched.asSequence().filter { it.startsWith(prefix) }.mapNotNull { key ->
            val parts = key.removePrefix(prefix).split(':')
            if (parts.size != 2) null else {
                val s = parts[0].toIntOrNull()
                val e = parts[1].toIntOrNull()
                if (s != null && e != null && s in available && e > 0) s to e else null
            }
        }.toList()
        val lastCompleted = rows.firstOrNull { isWatched(it.season, it.episode) }
            ?.let { it.season to it.episode }
            ?: marked.maxWithOrNull(compareBy<Pair<Int, Int>> { it.first }.thenBy { it.second })
        val anchor = resume ?: lastCompleted
        val today = LocalDate.now()
        for (s in available.filter { it >= (anchor?.first ?: available.first()) }) {
            val episodes = loadEpisodes(s).filter { it.episode > 0 &&
                JaEpisodeReleaseRules.visible(it.airDate, today, delayUnreleased) }
            if (resume != null && s == resume.first && episodes.any { it.episode == resume.second }) {
                return Target(s, resume)
            }
            val after = lastCompleted?.takeIf { it.first == s }?.second ?: 0
            val next = JaWatchRules.nextAfter(episodes.map { it.episode }.toIntArray(),
                episodes.map { isWatched(s, it.episode) }.toBooleanArray(), after)
            if (next > 0) return Target(s, s to next)
        }
        return Target(anchor?.first ?: available.first(), null)
    }
}
