package com.stash.data.ytmusic

/**
 * Payload builder for removing occurrences from a YTM playlist.
 *
 * Verified against ytmusicapi's remove_playlist_items and the menu
 * playlistEditEndpoint embedded in browse responses: each action is
 * {action: ACTION_REMOVE_VIDEO, setVideoId, removedVideoId} sent to
 * browse/edit_playlist with {playlistId (no VL prefix), actions}.
 * setVideoId identifies the occurrence; videoId alone cannot remove.
 *
 * Integration: add InnerTubeClient.removeFromPlaylist(playlistId, items)
 * mirroring addToPlaylist (InnerTubeClient.kt:660), using this builder and
 * checking status == STATUS_SUCCEEDED. Parser must capture setVideoId from
 * each row's menu playlistEditEndpoint actions[0] (currently discarded).
 */
object InnerTubePlaylistRemove {
    data class Item(val videoId: String, val setVideoId: String)

    fun actionsJson(items: List<Item>): String =
        items.joinToString(",", "[", "]") {
            """{"action":"ACTION_REMOVE_VIDEO","setVideoId":"${it.setVideoId}","removedVideoId":"${it.videoId}"}"""
        }

    private val ID = Regex("[A-Za-z0-9_-]+")

    fun requireRemovable(items: List<Item>) {
        require(items.all { ID.matches(it.videoId) && ID.matches(it.setVideoId) }) {
            "ACTION_REMOVE_VIDEO needs a valid setVideoId per occurrence"
        }
    }
}
