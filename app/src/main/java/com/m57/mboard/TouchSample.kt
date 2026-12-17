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
    }

    fun normalizedDistanceSquared(intended: Char): Double? = distanceSquared(x, y, intended)

    internal fun centeredDistanceSquared(intended: Char): Double? {
        val pressed = geometry.boundsFor(key) ?: return null
        return distanceSquared(pressed.centerX, pressed.centerY, intended)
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

    /** Equal-length or prefix-aligned 1-character substitution within [typed.indices]. */
    private fun substitutionWeight(
        typed: String,
        candidate: String,
    ): Double {
        var changed = -1
        for (i in typed.indices) {
            if (typed[i].equals(candidate[i], ignoreCase = true)) continue
            if (changed >= 0) return 0.0
            changed = i
        }
        if (changed < 0) return 0.0
        val touch = samples.getOrNull(changed) ?: return 0.0
        if (!touch.key.equals(typed[changed], ignoreCase = true)) return 0.0
        val target = candidate[changed]
        val actual = touch.normalizedDistanceSquared(target) ?: return 0.0
        val centered = touch.centeredDistanceSquared(target) ?: return 0.0
        return ((centered - actual) * 0.5).coerceIn(-0.75, 0.75)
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
            val gain = (centered - actual) * 0.35
            if (gain > best) best = gain
        }
        return best.coerceIn(0.0, 0.45)
    }
}
