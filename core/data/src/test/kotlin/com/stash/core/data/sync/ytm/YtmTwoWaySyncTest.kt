package com.stash.core.data.sync.ytm

import com.stash.core.data.db.dao.YtmPlaylistLinkDao
import com.stash.core.data.db.entity.YtmPlaylistLinkEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class YtmTwoWaySyncTest {
    private class FakeDao : YtmPlaylistLinkDao {
        var link: YtmPlaylistLinkEntity? = null
        override suspend fun enabledLinks() = listOfNotNull(link)
        override fun observe(id: Long): Flow<YtmPlaylistLinkEntity?> = flowOf(link)
        override suspend fun upsert(link: YtmPlaylistLinkEntity) { this.link = link }
        override suspend fun delete(id: Long) { link = null }
        override suspend fun markSynced(id: Long, ids: String, at: Long) {
            link = link?.copy(lastSyncedVideoIds = ids, lastSyncedAt = at, lastError = null)
        }
        override suspend fun markError(id: Long, error: String) { link = link?.copy(lastError = error) }
    }

    private class FakeRemote(var items: MutableList<YtmPlaylistItem>) : YtmRemotePlaylist {
        override suspend fun items(id: String) = items.toList()
        override suspend fun add(id: String, videoIds: List<String>): Boolean {
            items += videoIds.map { YtmPlaylistItem(it, "set-$it") }; return true
        }
        override suspend fun remove(id: String, items: List<YtmPlaylistItem>): Boolean {
            this.items.removeAll { cur -> items.any { it.setVideoId == cur.setVideoId } }; return true
        }
    }

    private class FakeLocal(var ids: MutableList<String>) : StashPlaylistVideos {
        override suspend fun videoIds(id: Long) = ids.toList()
        override suspend fun applyRemote(id: Long, add: List<String>, remove: List<String>) {
            ids.removeAll(remove.toSet()); ids += add.filter { it !in ids }
        }
    }

    @Test fun `diff keeps duplicates by count and removes exact occurrence`() {
        val plan = YtmPlaylistDiff.plan(
            listOf("a", "a", "b"),
            listOf(YtmPlaylistItem("a", "s1"), YtmPlaylistItem("a", "s2"), YtmPlaylistItem("a", "s3"), YtmPlaylistItem("c", "s4")),
        )
        assertEquals(listOf("b"), plan.toAdd)
        assertEquals(listOf("s3", "s4"), plan.toRemove.map { it.setVideoId })
    }

    @Test fun `merge propagates additions both ways and removals`() = runBlocking {
        val dao = FakeDao().apply {
            link = YtmPlaylistLinkEntity(1, "PLx", mode = "MERGE", lastSyncedVideoIds = "a,b,c")
        }
        // Stash removed c, added d. YTM removed b, added e.
        val remote = FakeRemote(mutableListOf(YtmPlaylistItem("a", "sa"), YtmPlaylistItem("c", "sc"), YtmPlaylistItem("e", "se")))
        val local = FakeLocal(mutableListOf("a", "b", "d"))
        val outcome = YtmTwoWaySync(dao, remote, local) { 42L }.sync(dao.link!!)
        assertTrue(outcome is YtmSyncOutcome.Synced)
        assertEquals(setOf("a", "d", "e"), remote.items.map { it.videoId }.toSet())
        assertEquals(setOf("a", "d", "e"), local.ids.toSet())
        assertEquals(42L, dao.link!!.lastSyncedAt)
    }

    @Test fun `missing setVideoId blocks removal instead of guessing`() = runBlocking {
        val dao = FakeDao().apply { link = YtmPlaylistLinkEntity(1, "PLx", mode = "STASH_WINS") }
        val remote = FakeRemote(mutableListOf(YtmPlaylistItem("x", null)))
        val outcome = YtmTwoWaySync(dao, remote, FakeLocal(mutableListOf())).sync(dao.link!!)
        assertTrue(outcome is YtmSyncOutcome.Failed)
        assertEquals(1, remote.items.size)
    }

    @Test fun `remote read failure writes nothing`() = runBlocking {
        val dao = FakeDao().apply { link = YtmPlaylistLinkEntity(1, "PLx") }
        val remote = object : YtmRemotePlaylist {
            override suspend fun items(id: String) = null
            override suspend fun add(id: String, v: List<String>) = error("must not write")
            override suspend fun remove(id: String, i: List<YtmPlaylistItem>) = error("must not write")
        }
        val outcome = YtmTwoWaySync(dao, remote, FakeLocal(mutableListOf("a"))).sync(dao.link!!)
        assertTrue(outcome is YtmSyncOutcome.Failed)
    }
}
