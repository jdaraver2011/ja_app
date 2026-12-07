package com.example.ja

import android.net.Uri

sealed interface PlaybackSource {
    data class Native(
        val url: String,
        val headers: Map<String, String> = emptyMap(),
        val mimeType: String? = null
    ) : PlaybackSource
    data class Embed(val url: String, val allowedHost: String) : PlaybackSource
    /** Resolves a licensed Filmubox JSON response to a direct HLS rendition in the player. */
    data class Filmubox(val apiUrl: String) : PlaybackSource
}

data class PlaybackRequest(
    val media: TitleItem,
    val season: Int = 0,
    val episode: Int = 0,
    // Retained for compatibility with callers that still pass IMDb metadata.
    // Registered sources use the numeric TMDB ID instead.
    val imdbId: String? = null,
    val titleDetails: TmdbTitleDetails? = null
)

data class PlaybackChoice(val id: String, val label: String, val source: PlaybackSource)

interface PlaybackProvider {
    val id: String
    val label: String
    fun resolve(request: PlaybackRequest): PlaybackSource?
}

/** Preferred source 1. Uses TMDB IDs directly. */
class AuthorizedEmbedProvider : PlaybackProvider {
    override val id = "vidsrc"
    override val label = "VidSrc (.sh)"
    override fun resolve(request: PlaybackRequest): PlaybackSource? {
        if (!request.valid()) return null
        val path = if (request.media.type == "movie") {
            "/embed/movie/${request.media.id}"
        } else {
            "/embed/tv/${request.media.id}/${request.season}/${request.episode}"
        }
        val url = Uri.Builder().scheme("https").authority("vidsrc.sh")
            .encodedPath(path).build().toString()
        return checkedSource(url, "vidsrc.sh")
    }
}

/** Preferred source 2. Uses TMDB IDs directly. */
class VidFastEmbedProvider : PlaybackProvider {
    override val id = "vidfast-vc"
    override val label = "VidFast (.vc)"
    override fun resolve(request: PlaybackRequest): PlaybackSource? {
        if (!request.valid()) return null
        val path = if (request.media.type == "movie") "/movie/${request.media.id}"
        else "/tv/${request.media.id}/${request.season}/${request.episode}"
        val url = Uri.Builder().scheme("https").authority("vidfast.vc")
            .encodedPath(path)
            .appendQueryParameter("autoPlay", "true")
            .appendQueryParameter("theme", "E5A43B")
            .appendQueryParameter("hideServer", "false")
            .apply { if (request.media.type == "tv") {
                appendQueryParameter("autoNext", "false")
                appendQueryParameter("nextButton", "false")
            } }
            .build().toString()
        return checkedSource(url, "vidfast.vc")
    }
}

/** Preferred source 3. VidRock's documented TMDB embed routes run in GeckoView. */
class VidRockEmbedProvider : PlaybackProvider {
    override val id = "vidrock"
    override val label = "VidRock"
    override fun resolve(request: PlaybackRequest): PlaybackSource? {
        if (!request.valid() || (request.media.type == "tv" && request.season < 1)) return null
        val path = if (request.media.type == "movie") "/movie/${request.media.id}"
        else "/tv/${request.media.id}/${request.season}/${request.episode}"
        val url = Uri.Builder().scheme("https").authority("vidrock.net")
            .encodedPath(path).build().toString()
        return checkedSource(url, "vidrock.net")
    }
}

/** Preferred source 8. CineJoy takes a numeric TMDB movie or television ID. */
class CineJoyEmbedProvider : PlaybackProvider {
    override val id = "cinejoy"
    override val label = "CineJoy"
    override fun resolve(request: PlaybackRequest): PlaybackSource? {
        if (!request.valid()) return null
        val path = if (request.media.type == "movie") {
            "/watch/movie/${request.media.id}"
        } else {
            // CineJoy episode URLs require a real season and episode number.
            if (request.season < 1) return null
            "/watch/tv/${request.media.id}/${request.season}/${request.episode}"
        }
        val url = Uri.Builder().scheme("https").authority("cinejoy.pk")
            .encodedPath(path).build().toString()
        return checkedSource(url, "cinejoy.pk")
    }
}

/** Preferred source 6. Full Movy title/episode page; not a documented embed API. */
class MovyProvider : PlaybackProvider {
    override val id = "movy"
    override val label = "Movy"
    override fun resolve(request: PlaybackRequest): PlaybackSource? {
        val url = JaAdditionalTmdbUrls.movy(
            request.media.type, request.media.id, request.season, request.episode
        ) ?: return null
        return checkedSource(url, "www.movy.sx")
    }
}

/** Preferred source 4. Filmubox returns candidate HLS URLs from its API. */
class FilmuboxProvider : PlaybackProvider {
    override val id = "filmubox"
    override val label = "Filmubox (HLS)"
    override fun resolve(request: PlaybackRequest): PlaybackSource? {
        val url = JaFilmuboxUrl.build(
            request.media.type, request.media.id, request.season, request.episode
        ) ?: return null
        return PlaybackSource.Filmubox(url)
    }
}

/** Preferred source 5. SweetFox provides a title page; Gecko handles the page and JA may hand compatible media to ExoPlayer. */
class SweetFoxProvider : PlaybackProvider {
    override val id = "sweetfox"
    override val label = "SweetFox"
    override fun resolve(request: PlaybackRequest): PlaybackSource? {
        val url = JaAdditionalTmdbUrls.sweetFox(
            request.media.type, request.media.id, request.season, request.episode
        ) ?: return null
        return checkedSource(url, "sweetfox.st")
    }
}

/** Preferred source 7. Full 7Movies watch page using numeric TMDB IDs. */
class SevenMoviesProvider : PlaybackProvider {
    override val id = "7movies"
    override val label = "7Movies"
    override fun resolve(request: PlaybackRequest): PlaybackSource? {
        val url = JaAdditionalTmdbUrls.sevenMovies(
            request.media.type, request.media.id, request.season, request.episode
        ) ?: return null
        return checkedSource(url, "7movies.ac")
    }
}

class CnoProvider : PlaybackProvider {
    override val id = "cno"
    override val label = "CNO"
    override fun resolve(request: PlaybackRequest): PlaybackSource? {
        if (!request.valid()) return null
        val path = if (request.media.type == "movie") "/movie/${request.media.id}" else {
            val slug = java.text.Normalizer.normalize(request.media.title, java.text.Normalizer.Form.NFD)
                .replace(Regex("\\p{M}+"), "").lowercase(java.util.Locale.ROOT)
                .replace(Regex("[^a-z0-9]+"), "-").trim('-')
            if (slug.isEmpty()) return null
            "/watch/show/${request.media.id}-$slug/${request.season}/${request.episode}"
        }
        return checkedSource("https://cno.to$path", "cno.to")
    }
}

class PopcornMoviesProvider : PlaybackProvider {
    override val id = "popcornmovies"
    override val label = "PopcornMovies"
    override fun resolve(request: PlaybackRequest): PlaybackSource? {
        if (!request.valid()) return null
        val url = Uri.Builder().scheme("https").authority("popcornmovies.st")
            .encodedPath("/watch/${request.media.type}/${request.media.id}")
            .apply {
                if (request.media.type == "tv") {
                    appendQueryParameter("s", request.season.toString())
                    appendQueryParameter("e", request.episode.toString())
                }
            }.build().toString()
        return checkedSource(url, "popcornmovies.st")
    }
}

class VidApiProvider : PlaybackProvider {
    override val id = "vidapi"
    override val label = "VidAPI"
    override fun resolve(request: PlaybackRequest): PlaybackSource? {
        if (!request.valid()) return null
        val path = if (request.media.type == "movie") "/embed/movie/${request.media.id}"
            else "/embed/tv/${request.media.id}/${request.season}/${request.episode}"
        return checkedSource("https://vaplayer.ru$path", "vaplayer.ru")
    }
}

private fun PlaybackRequest.valid(): Boolean =
    media.id > 0 && media.type in setOf("movie", "tv") &&
        (media.type == "movie" || (season >= 0 && episode > 0))

private fun checkedSource(url: String, host: String): PlaybackSource? {
    val parsed = try { Uri.parse(url) } catch (_: Exception) { return null }
    if (parsed.scheme != "https" || !parsed.host.equals(host, ignoreCase = true)) return null
    return PlaybackSource.Embed(url, host)
}

/**
 * Registered providers in default preference order. TV seasons may
 * promote their locally learned working provider after this list is built.
 */
class PlaybackRegistry(
    private val providers: List<PlaybackProvider> = listOf(
        VidFastEmbedProvider(),
        FilmuboxProvider(),
        CineJoyEmbedProvider(),
        VidRockEmbedProvider(),
        MovyProvider(),
        SevenMoviesProvider(),
        SweetFoxProvider(),
        AuthorizedEmbedProvider(),
        CnoProvider(),
        PopcornMoviesProvider(),
        VidApiProvider()
    )
) {
    fun choices(request: PlaybackRequest): List<PlaybackChoice> =
        providers.mapNotNull { adapter ->
            adapter.resolve(request)?.let { PlaybackChoice(adapter.id, adapter.label, it) }
        }.distinctBy {
            when (val source = it.source) {
                is PlaybackSource.Native -> source.url
                is PlaybackSource.Embed -> source.url
                is PlaybackSource.Filmubox -> source.apiUrl
            }
        }

    fun resolve(request: PlaybackRequest): PlaybackSource? = choices(request).firstOrNull()?.source
}
