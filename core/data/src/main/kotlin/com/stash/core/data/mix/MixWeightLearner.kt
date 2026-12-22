package com.stash.core.data.mix

import kotlin.math.exp

/**
 * Learns the mix-scoring weights per listener from their own feedback,
 * replacing the hand-tuned constants in [MixGenerator] (0.40 affinity /
 * 0.35 tag / 0.10 completion) once enough feedback exists.
 *
 * Logistic regression over the same five signals the scorer already
 * computes. Pure and local: no new dependency, no network, deterministic
 * for a given sample list.
 *
 * Safety properties (from audit):
 * - **Time-split samples.** Every [Sample] carries the moment its features
 *   were snapshotted and the moment the listen/skip label happened.
 *   Samples whose snapshot is not strictly before the label are dropped:
 *   completion (60 d) and skip-penalty (14 d) are computed from the same
 *   events as the label, so a same-event snapshot leaks the answer and
 *   inflates those weights to the clamp.
 * - **L2 prior toward [DEFAULT]**, not toward zero, plus a training-only
 *   intercept that absorbs the base listen rate. Collinear signals
 *   (affinity/tag/completion all derive from the same plays) therefore
 *   stay near the hand-tuned recipe instead of saturating.
 * - **Minimum evidence:** at least [MIN_SAMPLES] samples, at least
 *   [MIN_MINORITY] of each class (skips included), spanning at least
 *   [MIN_SPAN_MS]. Below that, [DEFAULT] is returned unchanged.
 * - **Daily versioned cache.** [resolve] reuses a same-day cache entry of
 *   the current [VERSION] so weights cannot change between mix refreshes
 *   within a day (which would break refresh idempotence); a stale or
 *   old-version entry is recomputed once, by the caller (worker), never
 *   on the generate() path.
 * - **Flag off by default.** [DEFAULT_ENABLED] is false; with the flag
 *   off [resolve] always returns [DEFAULT] and persists nothing, which
 *   is also the kill-switch: no migration needed to revert.
 * - Recipe intent is preserved: [effectiveAffinityWeight] adds the
 *   per-recipe `affinityBias` on top of the learned weight instead of
 *   replacing it. `fitV2` and jitter stay outside the learner.
 */
object MixWeightLearner {

    data class Weights(
        val affinity: Float,
        val tag: Float,
        val completion: Float,
        val loved: Float,
        val skipPenalty: Float,
    )

    /**
     * One scored candidate and what the listener did with it.
     *
     * [featureSnapshotAtMs] must be when the five features were computed
     * *before* the play; [labelEventAtMs] is when the listen/skip
     * outcome was observed. Samples violating snapshot < label are
     * treated as leaked and ignored by [learn].
     */
    data class Sample(
        val affinity: Float,
        val tagCosine: Float,
        val completion: Float,
        val loved: Boolean,
        /** Already signed: 0 or negative, as the scorer subtracts it. */
        val skipPenalty: Float,
        /** True when listened through, false when skipped. */
        val listened: Boolean,
        val featureSnapshotAtMs: Long,
        val labelEventAtMs: Long,
    )

    /** Persisted daily cache entry; store as-is, compare [version]/[epochDay]. */
    data class CachedWeights(
        val version: Int,
        val epochDay: Long,
        val weights: Weights,
        val sampleCount: Int,
    )

    /** [cacheToPersist] is non-null only when weights were recomputed. */
    data class Resolution(
        val weights: Weights,
        val cacheToPersist: CachedWeights?,
    )

    val DEFAULT = Weights(0.40f, 0.35f, 0.10f, 0.5f, 1.0f)

    /** Bump when the sample contract or training changes; old caches die. */
    const val VERSION = 2

    /** Feature flag default: learned weights are opt-in. */
    const val DEFAULT_ENABLED = false

    const val MIN_SAMPLES = 200
    const val MIN_MINORITY = 30
    const val MIN_SPAN_MS = 14L * 24 * 60 * 60 * 1000
    const val DEFAULT_L2 = 0.5

    private const val EPOCHS = 300
    private const val LEARNING_RATE = 0.5
    private const val CLAMP_MIN = 0.0
    private const val CLAMP_MAX = 2.0

    /** Recipe bias (heavy rotation / rediscovery) rides on top, as today. */
    fun effectiveAffinityWeight(learned: Weights, recipeAffinityBias: Float): Float =
        learned.affinity + recipeAffinityBias * 0.3f

    /**
     * Entry point for the daily worker. With [enabled] false this is a
     * no-op returning [DEFAULT]. A fresh same-day cache of the current
     * [VERSION] is reused verbatim; anything else is recomputed from
     * [samples] and returned in [Resolution.cacheToPersist] for the
     * caller to store.
     */
    fun resolve(
        enabled: Boolean = DEFAULT_ENABLED,
        cached: CachedWeights?,
        todayEpochDay: Long,
        samples: List<Sample>,
    ): Resolution {
        if (!enabled) return Resolution(DEFAULT, null)
        if (cached != null && cached.version == VERSION && cached.epochDay == todayEpochDay) {
            return Resolution(cached.weights, null)
        }
        val usable = usableSamples(samples)
        val weights = learn(samples)
        return Resolution(
            weights,
            CachedWeights(VERSION, todayEpochDay, weights, usable.size),
        )
    }

    /** Samples that pass the time-split and sanity checks, canonically ordered. */
    fun usableSamples(samples: List<Sample>): List<Sample> =
        samples.filter { it.isUsable() }
            .sortedWith(
                compareBy<Sample> { it.labelEventAtMs }
                    .thenBy { it.featureSnapshotAtMs }
                    .thenBy { it.affinity }
                    .thenBy { it.tagCosine }
                    .thenBy { it.completion }
                    .thenBy { it.skipPenalty }
                    .thenBy { it.loved }
                    .thenBy { it.listened }
            )

    private fun Sample.isUsable(): Boolean =
        featureSnapshotAtMs < labelEventAtMs &&
            affinity.isFinite() && tagCosine.isFinite() &&
            completion.isFinite() && skipPenalty.isFinite() &&
            skipPenalty <= 0f

    /** Numerically stable for large |z| (separable feedback). */
    private fun sigmoid(z: Double): Double =
        if (z >= 0) 1.0 / (1.0 + exp(-z)) else exp(z) / (1.0 + exp(z))

    fun learn(samples: List<Sample>, l2: Double = DEFAULT_L2): Weights {
        val usable = usableSamples(samples)
        if (usable.size < MIN_SAMPLES) return DEFAULT
        val positives = usable.count { it.listened }
        val minority = minOf(positives, usable.size - positives)
        if (minority < MIN_MINORITY) return DEFAULT
        val span = usable.last().labelEventAtMs - usable.first().labelEventAtMs
        if (span < MIN_SPAN_MS) return DEFAULT

        val prior = doubleArrayOf(
            DEFAULT.affinity.toDouble(), DEFAULT.tag.toDouble(),
            DEFAULT.completion.toDouble(), DEFAULT.loved.toDouble(),
            DEFAULT.skipPenalty.toDouble(),
        )
        val w = prior.copyOf()
        var intercept = 0.0
        val features = usable.map {
            doubleArrayOf(
                it.affinity.toDouble(), it.tagCosine.toDouble(),
                it.completion.toDouble(), if (it.loved) 1.0 else 0.0,
                it.skipPenalty.toDouble(),
            )
        }
        repeat(EPOCHS) {
            val grad = DoubleArray(w.size)
            var gradIntercept = 0.0
            for (i in usable.indices) {
                val f = features[i]
                var z = intercept
                for (j in w.indices) z += w[j] * f[j]
                val p = sigmoid(z)
                val err = p - if (usable[i].listened) 1.0 else 0.0
                for (j in w.indices) grad[j] += err * f[j]
                gradIntercept += err
            }
            val n = usable.size.toDouble()
            for (j in w.indices) {
                // L2 toward the hand-tuned prior, not toward zero.
                val g = grad[j] / n + l2 * (w[j] - prior[j])
                w[j] = (w[j] - LEARNING_RATE * g).coerceIn(CLAMP_MIN, CLAMP_MAX)
            }
            intercept -= LEARNING_RATE * (gradIntercept / n + l2 * intercept)
        }
        return Weights(w[0].toFloat(), w[1].toFloat(), w[2].toFloat(), w[3].toFloat(), w[4].toFloat())
    }
}
