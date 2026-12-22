package com.stash.core.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.stash.core.data.db.entity.YtmPlaylistLinkEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface YtmPlaylistLinkDao {
    @Query("SELECT * FROM ytm_playlist_links WHERE enabled = 1")
    suspend fun enabledLinks(): List<YtmPlaylistLinkEntity>

    @Query("SELECT * FROM ytm_playlist_links WHERE stash_playlist_id = :id")
    fun observe(id: Long): Flow<YtmPlaylistLinkEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(link: YtmPlaylistLinkEntity)

    @Query("DELETE FROM ytm_playlist_links WHERE stash_playlist_id = :id")
    suspend fun delete(id: Long)

    @Query("UPDATE ytm_playlist_links SET last_synced_video_ids = :ids, last_synced_at = :at, last_error = NULL WHERE stash_playlist_id = :id")
    suspend fun markSynced(id: Long, ids: String, at: Long)

    @Query("UPDATE ytm_playlist_links SET last_error = :error WHERE stash_playlist_id = :id")
    suspend fun markError(id: Long, error: String)
}
