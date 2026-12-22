package com.stash.core.data.sync.ytm

import com.stash.core.data.db.dao.YtmPlaylistLinkDao
import com.stash.core.data.db.entity.YtmPlaylistLinkEntity

/** Remote YTM operations, implemented over InnerTubeClient; faked in tests. */
interface YtmRemotePlaylist {
    suspend fun items(ytmPlaylistId: String): List<YtmPlaylistItem>?
    suspend fun add(ytmPlaylistId: String, videoIds: List<String>): Boolean
    suspend fun remove(ytmPlaylistId: String, items: List<YtmPlaylistItem>): Boolean
}

/** Local Stash playlist contents as videoIds, implemented over PlaylistDao/track matching. */
interface StashPlaylistVideos {
    suspend fun videoIds(stashPlaylistId: Long): List<String>
    /** Apply YTM-side additions/removals locally (MERGE/YTM_WINS). */
    suspend fun applyRemote(stashPlaylistId: Long, addVideoIds: List<String>, removeVideoIds: List<String>)
}

sealed interface YtmSyncOutcome {
    data class Synced(val addedToYtm: Int, val removedFromYtm: Int, val appliedLocally: Int) : YtmSyncOutcome
    data class Failed(val reason: String) : YtmSyncOutcome
}

/**
 * Continuous two-way sync for one linked playlist.
 * MERGE semantics: compare both sides against last agreed state; additions from
 * either side propagate, removals propagate only if the other side did not
 * re-add since. STASH_WINS/YTM_WINS mirror one side exactly.
 * Never deletes remotely when the remote read is partial/null.
 */
class YtmTwoWaySync(
    private val links: YtmPlaylistLinkDao,
    private val remote: YtmRemotePlaylist,
    private val local: StashPlaylistVideos,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    suspend fun sync(link: YtmPlaylistLinkEntity): YtmSyncOutcome {
        val current = remote.items(link.ytmPlaylistId)
            ?: return fail(link, "remote read failed; no writes attempted")
        val stashIds = local.videoIds(link.stashPlaylistId)
        val last = link.lastSyncedVideoIds.split(",").filter { it.isNotBlank() }

        val desiredForYtm: List<String>
        var appliedLocally = 0
        when (link.mode) {
            "STASH_WINS" -> desiredForYtm = stashIds
            "YTM_WINS" -> {
                desiredForYtm = current.map { it.videoId }
                local.applyRemote(link.stashPlaylistId, desiredForYtm, stashIds - desiredForYtm.toSet())
                appliedLocally = desiredForYtm.size
            }
            else -> { // MERGE
                val removedInStash = last.toSet() - stashIds.toSet()
                val removedInYtm = last.toSet() - current.map { it.videoId }.toSet()
                val union = (stashIds + current.map { it.videoId }).distinct()
                    .filter { it !in removedInStash && it !in removedInYtm }
                desiredForYtm = union
                val addLocal = union - stashIds.toSet()
                val removeLocal = stashIds.filter { it in removedInYtm }
                if (addLocal.isNotEmpty() || removeLocal.isNotEmpty()) {
                    local.applyRemote(link.stashPlaylistId, addLocal, removeLocal)
                    appliedLocally = addLocal.size + removeLocal.size
                }
            }
        }

        val plan = YtmPlaylistDiff.plan(desiredForYtm, current)
        val removable = YtmPlaylistDiff.removable(plan)
        if (YtmPlaylistDiff.unremovable(plan).isNotEmpty()) {
            return fail(link, "remote items missing setVideoId; re-read with menu parsing before removing")
        }
        for (chunk in plan.toAdd.chunked(50)) {
            if (!remote.add(link.ytmPlaylistId, chunk)) return fail(link, "add refused")
        }
        for (chunk in removable.chunked(50)) {
            if (!remote.remove(link.ytmPlaylistId, chunk)) return fail(link, "remove refused")
        }
        links.markSynced(link.stashPlaylistId, desiredForYtm.joinToString(","), nowMs())
        return YtmSyncOutcome.Synced(plan.toAdd.size, removable.size, appliedLocally)
    }

    suspend fun syncAll(): List<YtmSyncOutcome> = links.enabledLinks().map { sync(it) }

    private suspend fun fail(link: YtmPlaylistLinkEntity, reason: String): YtmSyncOutcome {
        links.markError(link.stashPlaylistId, reason)
        return YtmSyncOutcome.Failed(reason)
    }
}
