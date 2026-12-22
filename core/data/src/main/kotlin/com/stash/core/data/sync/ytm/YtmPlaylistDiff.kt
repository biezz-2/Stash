package com.stash.core.data.sync.ytm

/** One occurrence of a video in a YouTube Music playlist. Removal needs [setVideoId], not just [videoId]. */
data class YtmPlaylistItem(val videoId: String, val setVideoId: String? = null)

/**
 * Pure two-way diff between the desired Stash order (videoIds) and the current
 * YTM playlist occurrences. Multiset-aware: duplicates are kept by count.
 * Adds append in desired order; removes carry the exact occurrence to delete.
 * Reorder is intentionally out of scope (no ACTION_MOVE verified).
 */
object YtmPlaylistDiff {
    data class Plan(val toAdd: List<String>, val toRemove: List<YtmPlaylistItem>) {
        val isEmpty get() = toAdd.isEmpty() && toRemove.isEmpty()
    }

    fun plan(desiredVideoIds: List<String>, current: List<YtmPlaylistItem>): Plan {
        val want = desiredVideoIds.groupingBy { it }.eachCount().toMutableMap()
        val keep = mutableListOf<YtmPlaylistItem>()
        val remove = mutableListOf<YtmPlaylistItem>()
        for (item in current) {
            val left = want[item.videoId] ?: 0
            if (left > 0) { want[item.videoId] = left - 1; keep += item } else remove += item
        }
        // Preserve desired order for additions, respecting counts already kept.
        val deficit = want.filterValues { it > 0 }.toMutableMap()
        val add = mutableListOf<String>()
        for (id in desiredVideoIds) {
            val left = deficit[id] ?: 0
            if (left > 0) { add += id; deficit[id] = left - 1 }
        }
        // Items without setVideoId cannot be removed via edit_playlist; surface them, never guess.
        return Plan(add, remove)
    }

    /** Removes that can actually be sent; the rest need a re-read that captures setVideoId. */
    fun removable(plan: Plan): List<YtmPlaylistItem> = plan.toRemove.filter { !it.setVideoId.isNullOrBlank() }
    fun unremovable(plan: Plan): List<YtmPlaylistItem> = plan.toRemove.filter { it.setVideoId.isNullOrBlank() }
}
