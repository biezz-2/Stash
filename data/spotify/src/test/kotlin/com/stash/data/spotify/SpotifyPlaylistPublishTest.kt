package com.stash.data.spotify

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fake [SpotifyLibrary]: only the publish surface is exercised. */
private class FakeLibrary(
    var candidates: List<SpotifyTrackCandidate> = emptyList(),
    var createResult: SpotifyCreatePlaylistResult =
        SpotifyCreatePlaylistResult.Created("spotify:playlist:PL1"),
    var addResult: SpotifyLibraryWriteResult = SpotifyLibraryWriteResult.Success,
) : SpotifyLibrary {
    val addedChunks = mutableListOf<List<String>>()
    override val rateLimitedAnswers: Int = 0
    override suspend fun createPlaylist(name: String, description: String) = createResult
    override suspend fun addTracksToPlaylist(playlistUri: String, uris: List<String>): SpotifyLibraryWriteResult {
        addedChunks += uris
        return addResult
    }
    override suspend fun removeTracksFromPlaylist(playlistUri: String, uris: List<String>) =
        SpotifyLibraryWriteResult.Success
    override suspend fun searchTracksGraphQL(query: String, limit: Int) = candidates
    override suspend fun addToLibrary(uris: List<String>) = SpotifyLibraryWriteResult.Success
    override suspend fun removeFromLibrary(uris: List<String>) = SpotifyLibraryWriteResult.Success
    // Unused read surface: fail loudly if publish ever touches it.
    override suspend fun getUserPlaylists(limit: Int, offset: Int, folderUri: String?) = error("unused")
    override suspend fun getSavedAlbumsPage(limit: Int, offset: Int, order: String?) = error("unused")
    override suspend fun getAlbumTracks(albumId: String) = error("unused")
    override suspend fun getPlaylistTracks(playlistId: String) = error("unused")
    override suspend fun getLikedSongs(limit: Int, offset: Int) = error("unused")
    override suspend fun getDailyMixes() = error("unused")
    override suspend fun getYearlyMixes() = error("unused")
    override suspend fun getArtistVisuals(name: String) = error("unused")
}

class SpotifyPlaylistPublishTest {

    private fun candidate(id: String, name: String, artist: String, durationMs: Long = 200_000) =
        SpotifyTrackCandidate(id, name, listOf(artist), "Album", durationMs, null, false)

    @Test
    fun `known URI is published without search`() = runTest {
        val fake = FakeLibrary()
        val result = SpotifyPlaylistPublish(fake).publish(
            "Mix",
            listOf(SpotifyPublishSong("A", "T", spotifyUri = "spotify:track:known")),
        )
        assertTrue(result is SpotifyPublishResult.Created)
        assertEquals(listOf(listOf("spotify:track:known")), fake.addedChunks)
    }

    @Test
    fun `generic title with wrong artist is not guessed`() {
        val song = SpotifyPublishSong("Azumi Takahashi", "Don't", durationMs = 200_000)
        val wrong = candidate("x", "Don't", "Famous Artist")
        assertNull(SpotifyPlaylistPublish.bestCandidate(song, listOf(wrong)))
    }

    @Test
    fun `exact match beats popular wrong artist`() {
        val song = SpotifyPublishSong("Azumi Takahashi", "Don't", durationMs = 200_000)
        val best = SpotifyPlaylistPublish.bestCandidate(
            song,
            listOf(candidate("wrong", "Don't", "Famous Artist"), candidate("right", "Don't", "Azumi Takahashi")),
        )
        assertEquals("right", best?.id)
    }

    @Test
    fun `ISRC match wins outright`() {
        val song = SpotifyPublishSong("A", "T", isrc = "USRC12345678")
        val c = candidate("y", "Different Title", "Someone").copy(isrc = "usrc12345678")
        assertEquals("y", SpotifyPlaylistPublish.bestCandidate(song, listOf(c))?.id)
    }

    @Test
    fun `nothing matched makes no playlist`() = runTest {
        val fake = FakeLibrary(candidates = emptyList())
        val result = SpotifyPlaylistPublish(fake).publish("Mix", listOf(SpotifyPublishSong("A", "T")))
        assertTrue(result is SpotifyPublishResult.NothingMatched)
        assertTrue(fake.addedChunks.isEmpty())
    }

    @Test
    fun `auth failure surfaces as not signed in`() = runTest {
        val fake = FakeLibrary(createResult = SpotifyCreatePlaylistResult.AuthFailed)
        val result = SpotifyPlaylistPublish(fake).publish(
            "Mix",
            listOf(SpotifyPublishSong("A", "T", spotifyUri = "spotify:track:k")),
        )
        assertEquals(SpotifyPublishResult.NotSignedIn, result)
    }

    @Test
    fun `adds are chunked at 100`() = runTest {
        val fake = FakeLibrary()
        val songs = (1..250).map { SpotifyPublishSong("A", "T$it", spotifyUri = "spotify:track:$it") }
        val result = SpotifyPlaylistPublish(fake).publish("Big", songs)
        assertTrue(result is SpotifyPublishResult.Created)
        assertEquals(listOf(100, 100, 50), fake.addedChunks.map { it.size })
    }
}
