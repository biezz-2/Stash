package com.stash.feature.library.share

import com.stash.core.common.extensions.pluralize
import com.stash.core.data.repository.MusicRepository
import com.stash.data.spotify.SpotifyPlaylistPublish
import com.stash.data.spotify.SpotifyPublishResult
import com.stash.data.spotify.SpotifyPublishSong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Mirror of [YouTubeExportUiState] for Share > Add to Spotify. */
data class SpotifyExportUiState(
    val available: Boolean = false,
    val working: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val message: String? = null,
    val isError: Boolean = false,
    val playlistUrl: String? = null,
    val notFound: List<String> = emptyList(),
)

/**
 * Publishes under way, per playlist, in memory only — same lifetime and
 * progress contract as [PlaylistYouTubeExports]. The share sheet adds an
 * "Add to Spotify" row beside "Add to YouTube Music", bound to
 * PlaylistExportViewModel.spotifyState/addToSpotify.
 *
 * NOTE: MusicRepository song fields used below (artist/title/album/
 * durationMs/isrc/spotifyUri) must be checked against the entity on
 * apply; YouTubeExportSong mapping in PlaylistYouTubeExports is the
 * reference for what exists today.
 */
@Singleton
class PlaylistSpotifyExports internal constructor(
    private val spotify: SpotifyPlaylistPublish,
    private val musicRepository: MusicRepository,
    private val scope: CoroutineScope,
) {
    @Inject constructor(spotify: SpotifyPlaylistPublish, musicRepository: MusicRepository) :
        this(spotify, musicRepository, CoroutineScope(SupervisorJob() + Dispatchers.Default))

    private val runs = MutableStateFlow<Map<Long, SpotifyExportUiState>>(emptyMap())

    fun of(playlistId: Long): Flow<SpotifyExportUiState?> =
        runs.map { it[playlistId] }.distinctUntilChanged()

    fun start(playlistId: Long, playlistName: String) {
        var begins = false
        runs.update { all ->
            begins = all[playlistId]?.working != true
            if (begins) all + (playlistId to SpotifyExportUiState(available = true, working = true)) else all
        }
        if (!begins) return
        scope.launch {
            val result = try {
                val songs = musicRepository.getSongsByPlaylist(playlistId).first()
                    .map {
                        SpotifyPublishSong(
                            artist = it.artist,
                            title = it.title,
                            album = it.album,
                            durationMs = it.durationMs.takeIf { d -> d > 0 },
                            isrc = it.isrc,
                            spotifyUri = it.spotifyId?.let { id -> "spotify:track:$id" },
                        )
                    }
                if (songs.isEmpty()) null
                else spotify.publish(playlistName, songs) { done, total -> progress(playlistId, done, total) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SpotifyPublishResult.Failed(e.javaClass.simpleName)
            }
            runs.update { it + (playlistId to stateFor(result)) }
        }
    }

    private fun progress(playlistId: Long, done: Int, total: Int) = runs.update { all ->
        all[playlistId]?.takeIf { it.working }?.let { all + (playlistId to it.copy(done = done, total = total)) } ?: all
    }

    private fun stateFor(result: SpotifyPublishResult?): SpotifyExportUiState {
        val base = SpotifyExportUiState(available = true)
        return when (result) {
            null -> base.copy(message = "This playlist has no songs to add.", isError = true)
            is SpotifyPublishResult.Created -> {
                val refused = if (result.notAdded > 0) " Spotify didn't take ${pluralize(result.notAdded, "other song")}." else ""
                base.copy(
                    message = "Added ${pluralize(result.added, "song")} to a private playlist on Spotify.$refused",
                    playlistUrl = result.url,
                    notFound = result.notFound.map(::line),
                )
            }
            SpotifyPublishResult.NotSignedIn ->
                SpotifyExportUiState(message = "Sign in to Spotify in Stash's settings to add playlists there.", isError = true)
            is SpotifyPublishResult.NothingMatched -> base.copy(
                message = "None of these songs were found on Spotify, so no playlist was made.",
                isError = true,
                notFound = result.notFound.map(::line),
            )
            is SpotifyPublishResult.Failed -> base.copy(
                message = "Spotify didn't make the playlist. Try again later.",
                isError = true,
            )
        }
    }

    private fun line(song: SpotifyPublishSong) =
        if (song.artist.isBlank()) song.title else "${song.artist} - ${song.title}"
}
