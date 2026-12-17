package com.m57.bench

import com.m57.mboard.NeuralReranker
import java.io.File

/** Standalone warmed desktop inference probe, not Android main-thread timing. */
fun main(args: Array<String>) {
    val assets = File(args.firstOrNull() ?: "../app/src/main/assets")
    for (language in listOf("en", "ar", "jo", "es")) {
        val file = File(assets, "rerank_$language.bin")
        val openStart = System.nanoTime()
        val model = NeuralReranker.readMapped(file)
        val openMs = (System.nanoTime() - openStart) / 1e6
        val contexts =
            when (language) {
                "en" -> listOf(listOf("I", "want"), listOf("in", "the"), listOf("have", "a"), emptyList())
                "es" -> listOf(listOf("cómo", "está"), listOf("en", "la"), listOf("no", "es"), emptyList())
                else -> listOf(listOf("أنا", "لا"), listOf("من", "هذا"), listOf("بدي", "اروح"), emptyList())
            }
        // 64 known candidates, two projections per lookup. Production prediction makes at most
        // two projections (context sources + common fallback); completion makes one.
        val candidates = model.sampleCandidates(64)
        var checksum = 0.0
        val times = LongArray(20000)
        repeat(30000) { iteration ->
            val start = System.nanoTime()
            repeat(2) {
                val score = model.scorer(contexts[iteration % contexts.size])
                val logits = candidates.associateWith(score)
                val known = logits.values.filterNotNull()
                val mean = known.average()
                val sorted = candidates.sortedByDescending { (logits[it] ?: mean) - mean }
                checksum += logits[sorted.first()] ?: 0.0
            }
            if (iteration >= 10000) times[iteration - 10000] = System.nanoTime() - start
        }
        times.sort()
        println(
            "$language open_ms=$openMs calls=${times.size} p50_ms=${times[times.size / 2] / 1e6} p95_ms=${times[times.size * 95 / 100] / 1e6} p99_ms=${times[times.size * 99 / 100] / 1e6} checksum=$checksum",
        )
    }
}
