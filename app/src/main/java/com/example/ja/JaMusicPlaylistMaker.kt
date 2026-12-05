package com.example.ja

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Builds a Deezer-playable discovery playlist from artists explicitly saved in JA Music. */
internal object JaMusicPlaylistMaker {
    data class Result(val tracks: List<JaMusicCatalog.Track>, val seedArtists: Int, val similarArtists: Int)

    private data class Candidate(
        val track: JaMusicCatalog.Track,
        val seedLinks: MutableSet<String> = linkedSetOf(),
        var directSeed: Boolean = false,
        var bestTopRank: Int = Int.MAX_VALUE
    )

    suspend fun generate(
        library: JaMusicLibrary,
        settings: JaMusicLibrary.SmartPlaylistSettings
    ): Result = withContext(Dispatchers.IO) {
        val allSavedArtists = library.saved().asSequence()
            .filter { it.kind == "artist" && it.id.matches(Regex("[1-9][0-9]{0,18}")) }
            .distinctBy { it.id }
            .toList()
        val selectedIds = settings.selectedSeedArtistIds.toSet()
        val savedArtists = (if (selectedIds.isEmpty()) allSavedArtists else allSavedArtists.filter { it.id in selectedIds })
            .take(settings.seedArtistCount.coerceIn(1, 8))
        require(savedArtists.isNotEmpty()) { "Save at least one Deezer artist before generating discoveries." }
        require(settings.includeSavedArtistTracks || settings.includeSimilarArtistTracks) {
            "Turn on saved-artist tracks or similar-artist tracks in Playlist Settings."
        }
        val requestLimit = Semaphore(3)

        val relatedBySeed = coroutineScope {
            savedArtists.map { seed -> async(Dispatchers.IO) {
                seed.id to if (settings.similarArtistCount > 0) {
                    requestLimit.withPermit { runCatching {
                        JaMusicCatalog.page("artist/${seed.id}/related?limit=50", "artist").cards
                            .asSequence().filter { it.id.matches(Regex("[1-9][0-9]{0,18}")) && it.id != seed.id }
                            .distinctBy { it.id }.take(settings.similarArtistCount.coerceIn(0, 5)).toList()
                    }.getOrDefault(emptyList()) }
                } else emptyList()
            } }.awaitAll().toMap()
        }

        val artistSeeds = linkedMapOf<String, MutableSet<String>>()
        savedArtists.forEach { seed -> artistSeeds.getOrPut(seed.id) { linkedSetOf() }.add(seed.id) }
        relatedBySeed.forEach { (seedId, related) -> related.forEach { artist ->
            artistSeeds.getOrPut(artist.id) { linkedSetOf() }.add(seedId)
        } }

        val candidates = linkedMapOf<String, Candidate>()
        val artistEntries = artistSeeds.entries.toList()
        coroutineScope {
            artistEntries.map { (artistId, linkedSeeds) -> async(Dispatchers.IO) {
                val isSavedArtist = savedArtists.any { it.id == artistId }
                if ((isSavedArtist && !settings.includeSavedArtistTracks) || (!isSavedArtist && !settings.includeSimilarArtistTracks)) return@async
                val tracks = requestLimit.withPermit {
                    runCatching { JaMusicCatalog.page("artist/$artistId/top?limit=50", "track").tracks }.getOrDefault(emptyList())
                }
                synchronized(candidates) {
                    tracks.forEachIndexed { rank, track ->
                        if (track.id.isBlank()) return@forEachIndexed
                        val candidate = candidates.getOrPut(track.id) { Candidate(track) }
                        candidate.seedLinks.addAll(linkedSeeds)
                        candidate.directSeed = candidate.directSeed || isSavedArtist
                        candidate.bestTopRank = minOf(candidate.bestTopRank, rank)
                    }
                }
            } }.awaitAll()
        }

        val likedIds = library.liked().mapTo(hashSetOf()) { it.id }
        val ranked = candidates.values.asSequence()
            .filterNot { it.track.id in likedIds }
            .sortedWith(compareByDescending<Candidate> {
                (if (it.directSeed) 100 else 60) + it.seedLinks.size * 35 - it.bestTopRank.coerceAtMost(49)
            }.thenBy { it.track.id })
            .toList()

        val selected = mutableListOf<JaMusicCatalog.Track>()
        val countsByArtist = mutableMapOf<String, Int>()
        val seenIds = mutableSetOf<String>()
        for (candidate in ranked) {
            if (selected.size >= settings.playlistSize.coerceIn(10, 50)) break
            val artistId = candidate.track.artistId.ifBlank { "track:${candidate.track.id}" }
            if (countsByArtist.getOrDefault(artistId, 0) >= settings.maxTracksPerArtist.coerceIn(1, 5)) continue
            if (!seenIds.add(candidate.track.id)) continue
            selected += candidate.track
            countsByArtist[artistId] = countsByArtist.getOrDefault(artistId, 0) + 1
        }
        Result(selected, savedArtists.size, artistSeeds.size - savedArtists.size)
    }
}
