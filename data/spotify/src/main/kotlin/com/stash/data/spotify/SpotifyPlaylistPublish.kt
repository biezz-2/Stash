package com.stash.data.spotify

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** A song to publish to Spotify: its words, and its Spotify URI when Stash already knows it. */
data class SpotifyPublishSong(
    val artist: String,
    val title: String,
    val album: String? = null,
    val durationMs: Long? = null,
    val isrc: String? = null,
    val spotifyUri: String? = null,
)

sealed interface SpotifyPublishResult {
    data class Created(
        val playlistUri: String,
        val added: Int,
        val notFound: List<SpotifyPublishSong>,
        val notAdded: Int = 0,
    ) : SpotifyPublishResult {
        val url: String get() = "https://open.spotify.com/playlist/" + playlistUri.removePrefix("spotify:playlist:")
    }
    data object NotSignedIn : SpotifyPublishResult
    data class NothingMatched(val notFound: List<SpotifyPublishSong>) : SpotifyPublishResult
    data class Failed(val message: String) : SpotifyPublishResult
}

/**
 * Share > Add to Spotify, mirroring YouTubeMusicPlaylistExport: a private
 * playlist of the same name in the signed-in Spotify account, songs in
 * order. Known Spotify URIs are used as-is; other songs are matched via
 * [SpotifyLibrary.searchTracksGraphQL] and scored locally. Unmatched songs
 * are reported back, never guessed (generic titles need a strict artist
 * gate, the #924 lesson).
 */
@Singleton
class SpotifyPlaylistPublish @Inject constructor(
    private val library: SpotifyLibrary,
) {
    suspend fun publish(
        name: String,
        songs: List<SpotifyPublishSong>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): SpotifyPublishResult {
        val matches = match(songs, onProgress)
        val notFound = songs.filterIndexed { i, _ -> matches[i] == null }
        val uris = matches.filterNotNull().distinct().take(MAX_PLAYLIST_SIZE)
        if (uris.isEmpty()) return SpotifyPublishResult.NothingMatched(notFound)

        val playlistUri = when (val r = library.createPlaylist(name.trim().ifEmpty { "Stash playlist" })) {
            is SpotifyCreatePlaylistResult.Created -> r.playlistUri
            SpotifyCreatePlaylistResult.AuthFailed -> return SpotifyPublishResult.NotSignedIn
            is SpotifyCreatePlaylistResult.Failed -> return SpotifyPublishResult.Failed(r.message)
            is SpotifyCreatePlaylistResult.RateLimited ->
                return SpotifyPublishResult.Failed("rate limited, retry after ${r.retryAfterSeconds ?: "?"}s")
        }
        var notAdded = 0
        for (chunk in uris.chunked(CHUNK)) {
            if (library.addTracksToPlaylist(playlistUri, chunk) !is SpotifyLibraryWriteResult.Success) {
                notAdded += chunk.size
            }
        }
        return SpotifyPublishResult.Created(playlistUri, uris.size - notAdded, notFound, notAdded)
    }

    private suspend fun match(
        songs: List<SpotifyPublishSong>,
        onProgress: (Int, Int) -> Unit,
    ): List<String?> = coroutineScope {
        val gate = Semaphore(PARALLEL)
        val done = AtomicInteger(0)
        songs.map { song ->
            async {
                val uri = song.spotifyUri?.takeIf { it.startsWith("spotify:track:") }
                    ?: if (song.artist.isBlank() || song.title.isBlank()) null
                    else gate.withPermit { search(song) }
                onProgress(done.incrementAndGet(), songs.size)
                uri
            }
        }.awaitAll()
    }

    private suspend fun search(song: SpotifyPublishSong): String? = try {
        val query = if (song.isrc != null) "isrc:${song.isrc}"
            else "track:${song.title} artist:${song.artist}"
        val candidates = library.searchTracksGraphQL(query, limit = 10)
        bestCandidate(song, candidates)?.let { "spotify:track:${it.id}" }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    companion object {
        internal const val CHUNK = 100
        internal const val MAX_PLAYLIST_SIZE = 10_000
        private const val PARALLEL = 4
        internal const val ACCEPT_SCORE = 0.75
        internal const val MARGIN = 0.05

        /** Scores candidates; null when none clears the gate with margin. */
        internal fun bestCandidate(
            song: SpotifyPublishSong,
            candidates: List<SpotifyTrackCandidate>,
        ): SpotifyTrackCandidate? {
            if (song.isrc != null) {
                candidates.firstOrNull { it.isrc?.equals(song.isrc, ignoreCase = true) == true }
                    ?.let { return it }
            }
            val scored = candidates.map { it to score(song, it) }.sortedByDescending { it.second }
            val best = scored.firstOrNull() ?: return null
            if (best.second < ACCEPT_SCORE) return null
            val runnerUp = scored.getOrNull(1)?.second ?: 0.0
            if (best.second - runnerUp < MARGIN) return null
            return best.first
        }

        internal fun score(song: SpotifyPublishSong, c: SpotifyTrackCandidate): Double {
            val title = similarity(song.title, c.name)
            val artist = c.artists.maxOfOrNull { similarity(song.artist, it) } ?: 0.0
            // Generic/short titles: artist must match strongly (#924).
            val generic = song.title.trim().split(Regex("\\s+")).size <= 2
            if (generic && artist < 0.65) return 0.0
            var s = title * 0.45 + artist * 0.40
            song.durationMs?.let { d ->
                if (c.durationMs > 0) {
                    val diff = abs(d - c.durationMs)
                    s += when {
                        diff <= 2_000 -> 0.15
                        diff <= 5_000 -> 0.08
                        diff > 15_000 -> -0.15
                        else -> 0.0
                    }
                }
            }
            song.album?.takeIf { it.isNotBlank() }?.let { album ->
                s += if (similarity(album, c.albumName) >= 0.8) 0.05 else -0.10
            }
            return s
        }

        internal fun similarity(a: String, b: String): Double {
            val x = normalize(a); val y = normalize(b)
            if (x.isEmpty() || y.isEmpty()) return 0.0
            if (x == y) return 1.0
            val xs = x.split(' ').toSet(); val ys = y.split(' ').toSet()
            val jaccard = xs.intersect(ys).size.toDouble() / xs.union(ys).size
            return if (x.contains(y) || y.contains(x)) maxOf(jaccard, 0.85) else jaccard
        }

        private fun normalize(s: String): String =
            s.lowercase().replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
    }
}
