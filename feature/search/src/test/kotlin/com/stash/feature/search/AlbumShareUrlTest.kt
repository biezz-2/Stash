package com.stash.feature.search

import com.stash.data.ytmusic.model.AlbumSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AlbumShareUrlTest {

    @Test
    fun `returns null for blank id`() {
        assertNull(albumShareUrl(AlbumSource.YOUTUBE, ""))
        assertNull(albumShareUrl(AlbumSource.YOUTUBE, "   "))
    }

    @Test
    fun `builds youtube music album link`() {
        assertEquals(
            "https://music.youtube.com/browse/MPREb_12345",
            albumShareUrl(AlbumSource.YOUTUBE, "MPREb_12345"),
        )
    }

    @Test
    fun `builds youtube music playlist link and strips VL prefix`() {
        assertEquals(
            "https://music.youtube.com/playlist?list=PLabc123",
            albumShareUrl(AlbumSource.YOUTUBE_PLAYLIST, "VLPLabc123"),
        )
        assertEquals(
            "https://music.youtube.com/playlist?list=PLabc123",
            albumShareUrl(AlbumSource.YOUTUBE_PLAYLIST, "PLabc123"),
        )
    }

    @Test
    fun `builds qobuz album and playlist links`() {
        assertEquals(
            "https://open.qobuz.com/album/abc123",
            albumShareUrl(AlbumSource.QOBUZ, "abc123"),
        )
        assertEquals(
            "https://open.qobuz.com/playlist/456",
            albumShareUrl(AlbumSource.QOBUZ_PLAYLIST, "456"),
        )
    }

    @Test
    fun `builds tidal album link`() {
        assertEquals(
            "https://tidal.com/browse/album/7890",
            albumShareUrl(AlbumSource.TIDAL, "7890"),
        )
    }
}
