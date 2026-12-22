package com.stash.data.download.perf

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class YtPerfTest {

    @Test
    fun `stream cache respects expire param and safety margin`() {
        var now = 1_000_000_000_000L
        val cache = StreamUrlCache(nowMs = { now })
        val expireSec = now / 1000 + 3600
        cache.put("vid1", "https://rr.googlevideo.com/videoplayback?expire=$expireSec&itag=251",
            StreamLane.YTDLP, "opus")
        assertEquals("opus", cache.getForDownload("vid1")?.codec)
        now += 3600_000 - 30_000 // masuk margin 60 dtk
        assertNull(cache.get("vid1"))
    }

    @Test
    fun `innertube lane never served for download`() {
        val cache = StreamUrlCache(nowMs = { 0L })
        cache.put("vid2", "https://x.googlevideo.com/v?expire=9999999999", StreamLane.INNERTUBE)
        assertNull(cache.getForDownload("vid2"))
        assertTrue(cache.get("vid2") != null)
    }

    @Test
    fun `stream cache evicts LRU beyond capacity`() {
        val cache = StreamUrlCache(maxEntries = 2, nowMs = { 0L })
        repeat(3) { cache.put("v$it", "https://x/v?expire=9999999999", StreamLane.YTDLP) }
        assertEquals(2, cache.size())
        assertNull(cache.get("v0"))
    }

    @Test
    fun `retry classification`() {
        assertEquals(YtFailure.RATE_LIMITED, YtRetryPolicy.classify("HTTP Error 429: Too Many Requests"))
        assertEquals(YtFailure.RATE_LIMITED, YtRetryPolicy.classify("Sign in to confirm you're not a bot"))
        assertEquals(YtFailure.FORMAT_GATED, YtRetryPolicy.classify("Requested format is not available"))
        assertEquals(YtFailure.PERMANENT, YtRetryPolicy.classify("Video unavailable"))
        assertEquals(YtFailure.TRANSIENT, YtRetryPolicy.classify("Connection timed out"))
        assertEquals(1, YtRetryPolicy.maxAttempts(YtFailure.PERMANENT))
    }

    @Test
    fun `backoff bounded and rate limited starts longer`() {
        val rnd = Random(7)
        repeat(50) {
            assertTrue(YtRetryPolicy.backoffMs(YtFailure.TRANSIENT, 3, rnd) <= 30_000)
            assertTrue(YtRetryPolicy.backoffMs(YtFailure.RATE_LIMITED, 1, rnd) >= 15_000)
        }
    }

    @Test
    fun `resolve batch dedups, preserves order, isolates failure`() = runBlocking {
        val calls = AtomicInteger(0)
        val items = listOf("a", "b", "a", "boom", "b")
        val out = resolveBatch(items, parallelism = 2, keyOf = { it }) { item ->
            calls.incrementAndGet()
            if (item == "boom") throw IllegalStateException("x")
            item.uppercase()
        }
        assertEquals(listOf("A", "B", "A", null, "B"), out)
        assertEquals(3, calls.get())
    }

    @Test
    fun `search cache negative ttl shorter`() {
        var now = 0L
        val cache = SearchResultCache<String>(ttlMs = 600_000, negativeTtlMs = 120_000, nowMs = { now })
        cache.put("  Artist   Title ", null)
        assertEquals(true to null, cache.get("artist title"))
        now = 121_000
        assertEquals(false to null, cache.get("artist title"))
    }
}
