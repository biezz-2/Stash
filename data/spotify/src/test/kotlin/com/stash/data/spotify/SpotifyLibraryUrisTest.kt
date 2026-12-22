package com.stash.data.spotify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpotifyLibraryUrisTest {
    private val id = "4uLU6hMCjMI75M1A2tKUQC" // 22-char base62

    @Test fun `bare album id becomes album uri`() {
        assertEquals("spotify:album:$id", SpotifyLibraryUris.album(id))
    }
    @Test fun `full artist uri passes through`() {
        assertEquals("spotify:artist:$id", SpotifyLibraryUris.artist("spotify:artist:$id"))
    }
    @Test fun `wrong entity type rejected`() {
        assertNull(SpotifyLibraryUris.album("spotify:track:$id"))
        assertNull(SpotifyLibraryUris.artist("spotify:album:$id"))
    }
    @Test fun `url and blank rejected`() {
        assertNull(SpotifyLibraryUris.album("https://open.spotify.com/album/$id"))
        assertNull(SpotifyLibraryUris.artist(""))
        assertNull(SpotifyLibraryUris.album("short"))
    }
}
