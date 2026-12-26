package com.example.ja

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@androidx.compose.runtime.Immutable
data class TitleItem(val id: Int, val title: String, val overview: String, val poster: String?, val backdrop: String?, val type: String, val rating: Double = 0.0, val watched: Boolean = false) {
    val posterUrl get() = poster?.let { "https://image.tmdb.org/t/p/w500$it" }
    val backdropUrl get() = backdrop?.let { "https://image.tmdb.org/t/p/w780$it" }
}

data class EpisodeItem(val season: Int, val episode: Int, val name: String, val airDate: String? = null, val stillPath: String? = null) {
    val stillUrl get() = stillPath?.let { "https://image.tmdb.org/t/p/w500$it" }
}

@Entity(tableName = "watch_items", primaryKeys = ["mediaId", "mediaType", "season", "episode"])
data class WatchItem(val mediaId: Int, val mediaType: String, val season: Int = 0, val episode: Int = 0, val title: String, val poster: String?, val favorite: Boolean = false, val positionMs: Long = 0, val updatedAt: Long = System.currentTimeMillis())

@Dao interface WatchDao {
    @Query("SELECT * FROM watch_items ORDER BY updatedAt DESC") suspend fun all(): List<WatchItem>
    @Query("SELECT * FROM watch_items ORDER BY updatedAt DESC") fun observeAll(): Flow<List<WatchItem>>
    @Query("DELETE FROM watch_items") suspend fun clearAll()
    @Query("UPDATE watch_items SET positionMs=:position, updatedAt=:updated WHERE mediaId=:id AND mediaType=:type AND season=:season AND episode=:episode")
    suspend fun updateProgress(id: Int, type: String, season: Int, episode: Int, position: Long, updated: Long)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun save(item: WatchItem)
    @Query("SELECT * FROM watch_items WHERE mediaId=:id AND mediaType=:type AND season=:season AND episode=:episode LIMIT 1") suspend fun find(id: Int, type: String, season: Int, episode: Int): WatchItem?
}

@Database(entities = [WatchItem::class], version = 1, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun dao(): WatchDao
}

internal fun detailPlayEpisode(id: Int, episodes: List<EpisodeItem>, watched: Set<String>,
    preferred: Pair<Int, Int>?): EpisodeItem? {
    val preferredNumber = preferred?.takeIf { target -> episodes.any { it.season == target.first } }?.second ?: -1
    val number = JaWatchRules.preferredOrNext(preferredNumber, episodes.map { it.episode }.toIntArray(),
        episodes.map { WatchedStore.key(id, "tv", it.season, it.episode) in watched }.toBooleanArray())
    return episodes.firstOrNull { it.episode == number }
}

internal fun nextUnwatchedEpisode(id: Int, episodes: List<EpisodeItem>, watched: Set<String>): EpisodeItem? {
    val next = JaWatchRules.nextUnwatched(episodes.map { it.episode }.toIntArray(),
        episodes.map { WatchedStore.key(id, "tv", it.season, it.episode) in watched }.toBooleanArray())
    return episodes.firstOrNull { it.episode == next }
}
