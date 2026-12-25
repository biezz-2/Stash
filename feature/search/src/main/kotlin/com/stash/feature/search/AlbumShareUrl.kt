package com.stash.feature.search

import com.stash.data.ytmusic.model.AlbumSource

/**
 * Builds a shareable https URL for an album or playlist on its source service,
 * or returns null when [id] is blank.
 */
internal fun albumShareUrl(source: AlbumSource, id: String): String? {
    val cleanId = id.trim()
    if (cleanId.isEmpty()) return null
    return when (source) {
        AlbumSource.YOUTUBE -> "https://music.youtube.com/browse/$cleanId"
        AlbumSource.YOUTUBE_PLAYLIST -> "https://music.youtube.com/playlist?list=${cleanId.removePrefix("VL")}"
        AlbumSource.QOBUZ -> "https://open.qobuz.com/album/$cleanId"
        AlbumSource.QOBUZ_PLAYLIST -> "https://open.qobuz.com/playlist/$cleanId"
        AlbumSource.TIDAL -> "https://tidal.com/browse/album/$cleanId"
    }
}
