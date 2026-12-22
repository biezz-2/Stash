package com.stash.core.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Persistent Stash <-> YouTube Music playlist link for continuous two-way sync.
 * One Stash playlist links to at most one YTM playlist and vice versa.
 * [lastSyncedVideoIds] is the last agreed state (comma-joined videoIds) used to
 * detect which side changed; empty means never synced.
 */
@Entity(
    tableName = "ytm_playlist_links",
    foreignKeys = [ForeignKey(
        entity = PlaylistEntity::class, parentColumns = ["id"],
        childColumns = ["stash_playlist_id"], onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index(value = ["ytm_playlist_id"], unique = true)],
)
data class YtmPlaylistLinkEntity(
    @PrimaryKey @ColumnInfo(name = "stash_playlist_id") val stashPlaylistId: Long,
    @ColumnInfo(name = "ytm_playlist_id") val ytmPlaylistId: String,
    @ColumnInfo(name = "enabled", defaultValue = "1") val enabled: Boolean = true,
    /** STASH_WINS, YTM_WINS, or MERGE (union; removals only from the side that removed since last sync). */
    @ColumnInfo(name = "mode", defaultValue = "'MERGE'") val mode: String = "MERGE",
    @ColumnInfo(name = "last_synced_video_ids", defaultValue = "''") val lastSyncedVideoIds: String = "",
    @ColumnInfo(name = "last_synced_at", defaultValue = "0") val lastSyncedAt: Long = 0,
    @ColumnInfo(name = "last_error") val lastError: String? = null,
)
