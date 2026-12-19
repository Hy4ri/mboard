package com.m57.mboard

class TouchSample(
    val key: Char,
    val x: Float,
    val y: Float,
    val geometry: Geometry,
) {
    data class Bounds(
        val centerX: Float,
        val centerY: Float,
        val width: Float,
        val height: Float,
    )

    class Geometry(
        bounds: Map<Char, Bounds>,
    ) {
        private val bounds = bounds.toMap()

        internal fun boundsFor(key: Char): Bounds? = bounds[key.lowercaseChar()]

        internal fun keys(): Set<Char> = bounds.keys
    }

    fun normalizedDistanceSquared(intended: Char): Double? = distanceSquared(x, y, intended)

    internal fun centeredDistanceSquared(intended: Char): Double? {
        val pressed = geometry.boundsFor(key) ?: return null
        return distanceSquared(pressed.centerX, pressed.centerY, intended)
    }

    /** Other letter keys this tap leaned closer to than its own key center, closest first. */
    internal fun nearNeighbors(maxDistSq: Double = 0.65): List<Char> {
        val self = key.lowercaseChar()
        val hits = ArrayList<Pair<Char, Double>>(4)
        for (candidate in geometry.keys()) {
            if (candidate == self || !candidate.isLetter()) continue
            val centered = centeredDistanceSquared(candidate) ?: continue
            if (centered > 2.25) continue
            val actual = normalizedDistanceSquared(candidate) ?: continue
            if (actual < centered - 0.15 && actual <= maxDistSq) {
                hits.add(candidate to actual)
            }
        }
        if (hits.isEmpty()) return emptyList()
        hits.sortBy { it.second }
        return hits.take(3).map { it.first }
    }

    private fun distanceSquared(
        x: Float,
        y: Float,
        intended: Char,
    ): Double? {
        val target = geometry.boundsFor(intended) ?: return null
        if (!x.isFinite() || !y.isFinite() || !target.centerX.isFinite() || !target.centerY.isFinite() ||
            !target.width.isFinite() || !target.height.isFinite() || target.width <= 0f || target.height <= 0f
        ) {
            return null
        }
        val dx = (x - target.centerX).toDouble() / target.width
        val dy = (y - target.centerY).toDouble() / target.height
        return dx * dx + dy * dy
    }
}

/** A bounded adjustment around the existing edit prior, neutral at the rendered key center. */
internal class TouchCorrectionEvidence(
    private val samples: List<TouchSample?>,
) : WordSuggestions.CorrectionEvidence {
    override fun logWeight(
        typed: String,
        candidate: String,
    ): Double {
        if (typed.isEmpty() || candidate.isEmpty()) return 0.0
        if (candidate.length >= typed.length) {
            return substitutionWeight(typed, candidate)
        }
        if (typed.length == candidate.length + 1) {
            return strayInsertionWeight(typed, candidate)
        }
        return 0.0
    }

    /** Equal-length or prefix-aligned 1- or 2-character substitution within [typed.indices]. */
    private fun substitutionWeight(
        typed: String,
        candidate: String,
    ): Double {
        var first = -1
        var second = -1
        for (i in typed.indices) {
            if (typed[i].equals(candidate[i], ignoreCase = true)) continue
            if (first < 0) {
                first = i
            } else if (second < 0) {
                second = i
            } else {
                return 0.0
            }
        }
        if (first < 0) return 0.0
        if (second < 0) {
            val delta = singleCharDelta(typed, candidate, first) ?: return 0.0
            return (delta * 0.85).coerceIn(-1.0, 1.25)
        }
        // Adjacent transposition has its own channel prior; don't double-score it as two substitutions.
        if (second == first + 1 &&
            typed[first].equals(candidate[second], ignoreCase = true) &&
            typed[second].equals(candidate[first], ignoreCase = true)
        ) {
            return 0.0
        }
        // Prefix completions longer than typed only use 1-char fuzzy substitution.
        if (candidate.length != typed.length) return 0.0
        val d1 = singleCharDelta(typed, candidate, first) ?: return 0.0
        val d2 = singleCharDelta(typed, candidate, second) ?: return 0.0
        // Require both differing taps to lean toward their candidate letters so a single lean cannot
        // subsidize an unrelated second difference (e.g. Arabic ى/ي folding in 1-edit candidates).
        if (d1 <= 0.15 || d2 <= 0.15) return 0.0
        val w1 = (d1 * 0.75).coerceIn(-0.85, 0.95)
        val w2 = (d2 * 0.75).coerceIn(-0.85, 0.95)
        return (w1 + w2).coerceIn(-1.2, 1.6)
    }

    private fun singleCharDelta(
        typed: String,
        candidate: String,
        index: Int,
    ): Double? {
        val touch = samples.getOrNull(index) ?: return null
        if (!touch.key.equals(typed[index], ignoreCase = true)) return null
        val target = candidate[index]
        val actual = touch.normalizedDistanceSquared(target) ?: return null
        val centered = touch.centeredDistanceSquared(target) ?: return null
        return centered - actual
    }

    /** Single stray-key insertion where deleting index k yields [candidate] and tap k leaned toward a neighbor. */
    private fun strayInsertionWeight(
        typed: String,
        candidate: String,
    ): Double {
        var k = 0
        while (k < candidate.length && typed[k].equals(candidate[k], ignoreCase = true)) k++
        for (i in k until candidate.length) {
            if (!typed[i + 1].equals(candidate[i], ignoreCase = true)) return 0.0
        }
        val touch = samples.getOrNull(k) ?: return 0.0
        if (!touch.key.equals(typed[k], ignoreCase = true)) return 0.0
        var best = 0.0
        val neighbors = listOfNotNull(typed.getOrNull(k - 1), typed.getOrNull(k + 1))
        for (neighbor in neighbors) {
            if (neighbor.equals(typed[k], ignoreCase = true)) continue
            val centered = touch.centeredDistanceSquared(neighbor) ?: continue
            if (centered > 2.25) continue
            val actual = touch.normalizedDistanceSquared(neighbor) ?: continue
            val gain = (centered - actual) * 0.5
            if (gain > best) best = gain
        }
        return best.coerceIn(0.0, 0.60)
    }

    override fun spaceProximityWeight(
        typed: String,
        splitIndex: Int,
    ): Double {
        val ch = typed.getOrNull(splitIndex) ?: return 0.0
        val touch = samples.getOrNull(splitIndex) ?: return 0.0
        if (!touch.key.equals(ch, ignoreCase = true)) return 0.0
        val pressed = touch.geometry.boundsFor(ch) ?: return 0.0
        val space = touch.geometry.boundsFor(' ') ?: return 0.0
        // Only keys sitting directly above the spacebar can plausibly be a missed-space slip.
        if (pressed.centerY >= space.centerY) return 0.0
        val spaceHalfW = space.width * 0.5f + pressed.width * 0.5f
        if (kotlin.math.abs(pressed.centerX - space.centerX) > spaceHalfW) return 0.0
        val centered = touch.centeredDistanceSquared(' ') ?: return 0.0
        val actual = touch.normalizedDistanceSquared(' ') ?: return 0.0
        return ((centered - actual) * 0.65).coerceIn(0.0, 0.85)
    }

    override fun nearNeighbors(index: Int): List<Char> = samples.getOrNull(index)?.nearNeighbors().orEmpty()
}
