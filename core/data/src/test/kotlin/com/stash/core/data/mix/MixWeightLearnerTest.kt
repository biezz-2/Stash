package com.stash.core.data.mix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class MixWeightLearnerTest {

    private val dayMs = 24L * 60 * 60 * 1000

    /** Snapshot strictly before label; labels spread over [spanDays]. */
    private fun sample(
        affinity: Float,
        listened: Boolean,
        index: Int = 0,
        spanDays: Long = 30,
        leaked: Boolean = false,
    ): MixWeightLearner.Sample {
        val labelAt = 1_700_000_000_000L + index * spanDays * dayMs / 400
        return MixWeightLearner.Sample(
            affinity = affinity, tagCosine = 0.5f, completion = 0.5f,
            loved = false, skipPenalty = 0f, listened = listened,
            featureSnapshotAtMs = if (leaked) labelAt else labelAt - dayMs,
            labelEventAtMs = labelAt,
        )
    }

    private fun predictiveSamples(count: Int = 400) = List(count) { i ->
        val high = i % 2 == 0
        sample(if (high) 0.95f else 0.05f, listened = high, index = i)
    }

    @Test
    fun `thin history falls back to defaults`() {
        val samples = List(50) { sample(0.9f, listened = it % 2 == 0, index = it) }
        assertEquals(MixWeightLearner.DEFAULT, MixWeightLearner.learn(samples))
    }

    @Test
    fun `one-sided feedback falls back to defaults`() {
        val samples = List(500) { sample(0.9f, listened = true, index = it) }
        assertEquals(MixWeightLearner.DEFAULT, MixWeightLearner.learn(samples))
    }

    @Test
    fun `fewer than 30 skips falls back to defaults`() {
        // 400 samples but only 20 skips: minority below MIN_MINORITY.
        val samples = List(400) { i -> sample(0.9f, listened = i >= 20, index = i) }
        assertEquals(MixWeightLearner.DEFAULT, MixWeightLearner.learn(samples))
    }

    @Test
    fun `history shorter than minimum span falls back to defaults`() {
        val samples = List(400) { i ->
            val high = i % 2 == 0
            sample(if (high) 0.95f else 0.05f, listened = high, index = i, spanDays = 3)
        }
        assertEquals(MixWeightLearner.DEFAULT, MixWeightLearner.learn(samples))
    }

    @Test
    fun `leaked samples are dropped by the time split`() {
        // Every sample snapshots at/after its label: nothing usable.
        val leaked = List(400) { i ->
            val high = i % 2 == 0
            sample(if (high) 0.95f else 0.05f, listened = high, index = i, leaked = true)
        }
        assertTrue(MixWeightLearner.usableSamples(leaked).isEmpty())
        assertEquals(MixWeightLearner.DEFAULT, MixWeightLearner.learn(leaked))
    }

    @Test
    fun `leaked samples do not change learned weights`() {
        val clean = predictiveSamples()
        val poisoned = clean + List(400) { i ->
            // Perfectly (and impossibly) predictive leaked rows.
            sample(if (i % 2 == 0) 1f else 0f, listened = i % 2 == 0, index = i, leaked = true)
        }
        assertEquals(MixWeightLearner.learn(clean), MixWeightLearner.learn(poisoned))
    }

    @Test
    fun `affinity that predicts listening earns more weight`() {
        val learned = MixWeightLearner.learn(predictiveSamples())
        assertTrue(learned.affinity > MixWeightLearner.DEFAULT.affinity)
    }

    @Test
    fun `stronger L2 stays closer to defaults`() {
        val samples = predictiveSamples()
        fun distance(w: MixWeightLearner.Weights) =
            abs(w.affinity - MixWeightLearner.DEFAULT.affinity) +
                abs(w.tag - MixWeightLearner.DEFAULT.tag) +
                abs(w.completion - MixWeightLearner.DEFAULT.completion) +
                abs(w.loved - MixWeightLearner.DEFAULT.loved) +
                abs(w.skipPenalty - MixWeightLearner.DEFAULT.skipPenalty)
        val loose = MixWeightLearner.learn(samples, l2 = 0.0)
        val tight = MixWeightLearner.learn(samples, l2 = 1.0)
        assertTrue(distance(tight) < distance(loose))
    }

    @Test
    fun `weights stay clamped`() {
        val samples = List(1000) { i ->
            val high = i % 2 == 0
            sample(if (high) 1f else 0f, listened = high, index = i)
        }
        val learned = MixWeightLearner.learn(samples)
        assertTrue(learned.affinity in 0f..2f)
        assertTrue(learned.tag in 0f..2f)
        assertTrue(learned.completion in 0f..2f)
        assertTrue(learned.loved in 0f..2f)
        assertTrue(learned.skipPenalty in 0f..2f)
    }

    @Test
    fun `learning is deterministic regardless of input order`() {
        val samples = predictiveSamples()
        assertEquals(
            MixWeightLearner.learn(samples),
            MixWeightLearner.learn(samples.reversed()),
        )
    }

    @Test
    fun `flag defaults off and resolve returns defaults`() {
        assertEquals(false, MixWeightLearner.DEFAULT_ENABLED)
        val resolution = MixWeightLearner.resolve(
            cached = null, todayEpochDay = 20_000, samples = predictiveSamples(),
        )
        assertEquals(MixWeightLearner.DEFAULT, resolution.weights)
        assertNull(resolution.cacheToPersist)
    }

    @Test
    fun `same-day versioned cache is reused without recompute`() {
        val cached = MixWeightLearner.CachedWeights(
            version = MixWeightLearner.VERSION, epochDay = 20_000,
            weights = MixWeightLearner.Weights(0.9f, 0.1f, 0.1f, 0.5f, 1f),
            sampleCount = 400,
        )
        val resolution = MixWeightLearner.resolve(
            enabled = true, cached = cached, todayEpochDay = 20_000,
            samples = predictiveSamples(),
        )
        assertEquals(cached.weights, resolution.weights)
        assertNull(resolution.cacheToPersist)
    }

    @Test
    fun `stale or old-version cache is recomputed and versioned`() {
        val samples = predictiveSamples()
        for (cached in listOf(
            MixWeightLearner.CachedWeights(
                MixWeightLearner.VERSION, 19_999, MixWeightLearner.DEFAULT, 400,
            ),
            MixWeightLearner.CachedWeights(
                MixWeightLearner.VERSION - 1, 20_000, MixWeightLearner.DEFAULT, 400,
            ),
            null,
        )) {
            val resolution = MixWeightLearner.resolve(
                enabled = true, cached = cached, todayEpochDay = 20_000, samples = samples,
            )
            assertEquals(MixWeightLearner.learn(samples), resolution.weights)
            assertNotNull(resolution.cacheToPersist)
            assertEquals(MixWeightLearner.VERSION, resolution.cacheToPersist!!.version)
            assertEquals(20_000L, resolution.cacheToPersist!!.epochDay)
            assertEquals(400, resolution.cacheToPersist!!.sampleCount)
        }
    }

    @Test
    fun `recipe affinity bias still applies on top of learned weights`() {
        val learned = MixWeightLearner.learn(predictiveSamples())
        val heavy = MixWeightLearner.effectiveAffinityWeight(learned, 1f)
        val rediscovery = MixWeightLearner.effectiveAffinityWeight(learned, -1f)
        assertEquals(learned.affinity + 0.3f, heavy, 0.0001f)
        assertEquals(learned.affinity - 0.3f, rediscovery, 0.0001f)
        assertTrue(heavy > rediscovery)
    }
}
