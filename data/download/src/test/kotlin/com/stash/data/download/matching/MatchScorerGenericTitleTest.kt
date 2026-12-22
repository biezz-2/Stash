package com.stash.data.download.matching

import com.stash.core.data.sync.TrackMatcher
import com.stash.data.download.ytdlp.YtDlpSearchResult
import com.stash.data.ytmusic.model.MusicVideoType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #924 regression: generic one-word titles must not match the wrong artist. */
class MatchScorerGenericTitleTest {
    private val scorer = MatchScorer(TrackMatcher())

    private fun candidate(id: String, title: String, artist: String, views: Long, album: String? = null) =
        YtDlpSearchResult(
            id = id, title = title, uploader = artist, uploaderId = "", channel = artist,
            duration = 200.0, viewCount = views,
            webpageUrl = "https://www.youtube.com/watch?v=$id", url = "", likeCount = null,
            description = "", thumbnail = null, album = album,
            musicVideoType = MusicVideoType.ATV, explicit = null,
        )

    @Test
    fun `Don't by wrong popular Topic artist is rejected, correct artist wins`() {
        val wrong = candidate("wrong", "Don't", "Ed Sheeran - Topic", 900_000_000)
        val right = candidate("right", "Don't", "Azumi Takahashi - Topic", 50_000)
        val scored = scorer.scoreResults("Don't", "Azumi Takahashi", 200_000, listOf(wrong, right),
            targetAlbum = "Persona 3 Reload: Episode Aigis")
        assertTrue(scored.first { it.videoId == "wrong" }.matchScore < MatchScorer.REJECT_THRESHOLD)
        assertEquals("right", scorer.bestMatch(scored, "Don't")?.videoId)
    }

    @Test
    fun `generic title with only wrong artist yields no best match`() {
        val scored = scorer.scoreResults("Home", "Azumi Takahashi", 200_000,
            listOf(candidate("x", "Home", "Someone Else - Topic", 500_000_000)))
        assertNull(scorer.bestMatch(scored, "Home"))
    }

    @Test
    fun `ambiguous title needs margin over runner-up`() {
        val a = candidate("a", "Stay", "Azumi Takahashi - Topic", 100_000)
        val b = candidate("b", "Stay", "Azumi Takahashi - Topic", 99_000)
        val scored = scorer.scoreResults("Stay", "Azumi Takahashi", 200_000, listOf(a, b))
        assertNull(scorer.bestMatch(scored, "Stay"))
    }

    @Test
    fun `album mismatch penalises generic title candidate`() {
        val scored = scorer.scoreResults("Don't", "Azumi Takahashi", 200_000,
            listOf(candidate("y", "Don't", "Azumi Takahashi - Topic", 50_000, album = "Totally Different Record")),
            targetAlbum = "Persona 3 Reload: Episode Aigis")
        val matching = scorer.scoreResults("Don't", "Azumi Takahashi", 200_000,
            listOf(candidate("z", "Don't", "Azumi Takahashi - Topic", 50_000, album = "Persona 3 Reload: Episode Aigis")),
            targetAlbum = "Persona 3 Reload: Episode Aigis")
        assertTrue(matching.first().matchScore - scored.first().matchScore >= 0.25f)
    }
}
