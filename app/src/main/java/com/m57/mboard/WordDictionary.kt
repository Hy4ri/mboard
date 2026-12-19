package com.m57.mboard

import java.io.Reader
import java.util.Locale

/** Pure Kotlin, read-only word completion and correction dictionary. */
class WordDictionary private constructor(
    private val entries: List<Entry>,
    private val shortPrefixes: Map<String, List<Entry>>,
    private val language: Language,
    val commonWords: List<String>,
    private val exact: Map<String, Entry>,
    private val spellings: Map<String, List<Spelling>>,
    private val originals: Map<String, Long>,
    private val dialectSpellings: Set<String>,
    private val dialectAliases: Map<String, List<Spelling>> = emptyMap(),
    private val knownForms: KnownWordForms = KnownWordForms.EMPTY,
) {
    data class Candidate(
        val word: String,
        val score: Double,
    )

    /** Two words a run-together input may mean; [stray] when a key above the space bar sat between them. */
    class SplitReading(
        val left: String,
        val right: String,
        val stray: Boolean,
    )

    private data class Entry(
        val normalized: String,
        val original: String,
        val frequency: Long,
        val isDialectOnly: Boolean = false,
        /** A listed misspelling (ذالك): known, so never "corrected" into, but never offered either. */
        val hidden: Boolean = false,
    )

    private class Spelling(
        val original: String,
        val frequency: Long,
    )

    val size: Int get() = entries.size

    /** Sum of all listed frequencies, the denominator of a word's share. */
    val totalFrequency: Long = entries.sumOf { it.frequency }.coerceAtLeast(1L)

    /** Highest single-entry frequency in this dictionary, used to prune impossible prefix overrides early. */
    private val maxEntryFrequency: Long = entries.maxOfOrNull { it.frequency } ?: 0L

    fun frequency(word: String): Long {
        val normalized = normalize(word, language) ?: return 0L
        return exact[normalized]?.frequency ?: 0L
    }

    /** The listed written form and frequency of exactly this word (after spelling normalization), or null. */
    fun exactEntry(word: String): Candidate? {
        val normalized = normalize(word, language) ?: return null
        val entry = exact[normalized]?.takeUnless { it.hidden } ?: return null
        return Candidate(entry.original, entry.frequency.toDouble())
    }

    /** Exact-prefix completions; score equals frequency. */
    fun completions(
        prefix: String,
        limit: Int,
        dialect: Boolean,
    ): List<Candidate> = complete(prefix, limit, dialect, includeAliases = true)

    /** Canonical-only lookup remains available to the spelling guards: aliases are display choices. */
    private fun complete(
        prefix: String,
        limit: Int,
        dialect: Boolean,
        includeAliases: Boolean,
    ): List<Candidate> {
        if (prefix.isEmpty() || prefix.length > 64 || limit <= 0) return emptyList()
        val normalizedPrefix = normalize(prefix, language) ?: return emptyList()
        if (normalizedPrefix.isEmpty()) return emptyList()

        if (normalizedPrefix.length <= 3) {
            shortPrefixes[normalizedPrefix]?.let { cachedEntries ->
                if (!includeAliases || !dialect || dialectAliases.isEmpty()) {
                    val result = ArrayList<Candidate>(limit)
                    for (entry in cachedEntries) {
                        if (!dialect && entry.isDialectOnly) continue
                        result.add(Candidate(entry.original, entry.frequency.toDouble()))
                        if (result.size == limit) break
                    }
                    return result
                }
                val best = ArrayList<Candidate>(limit)
                val seenWords = HashSet<String>()
                for (entry in cachedEntries) {
                    val aliases = dialectAliases[entry.normalized]
                    if (aliases != null) {
                        for (alias in aliases) {
                            if (seenWords.add(alias.original)) {
                                insertBestCandidate(
                                    best,
                                    Candidate(alias.original, alias.frequency.toDouble()),
                                    limit,
                                    preferNewOnTie = true,
                                )
                            }
                        }
                    }
                    if (seenWords.add(entry.original)) {
                        insertBestCandidate(
                            best,
                            Candidate(entry.original, entry.frequency.toDouble()),
                            limit,
                            preferNewOnTie = false,
                        )
                    }
                }
                return best
            }
        }

        var low = 0
        var high = entries.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (entries[mid].normalized < normalizedPrefix) low = mid + 1 else high = mid
        }

        val best = ArrayList<Candidate>(limit)
        val seenWords = if (includeAliases && dialect && dialectAliases.isNotEmpty()) HashSet<String>() else null
        var index = low
        var scanned = 0
        while (index < entries.size && scanned < MAX_PREFIX_SCAN) {
            val entry = entries[index++]
            scanned++
            if (!entry.normalized.startsWith(normalizedPrefix)) break
            if ((!dialect && entry.isDialectOnly) || entry.hidden) continue

            if (seenWords != null) {
                val aliases = dialectAliases[entry.normalized]
                if (aliases != null) {
                    for (alias in aliases) {
                        if (seenWords.add(alias.original)) {
                            insertBestCandidate(
                                best,
                                Candidate(alias.original, alias.frequency.toDouble()),
                                limit,
                                preferNewOnTie = true,
                            )
                        }
                    }
                }
                if (seenWords.add(entry.original)) {
                    insertBestCandidate(
                        best,
                        Candidate(entry.original, entry.frequency.toDouble()),
                        limit,
                        preferNewOnTie = false,
                    )
                }
            } else {
                insertBestCandidate(best, Candidate(entry.original, entry.frequency.toDouble()), limit)
            }
        }
        return best
    }

    /**
     * Arabic completions behind an attached conjunction or preposition: وبالبي → وبالبيت, للمدر → للمدرسة.
     * Score is the bare word's frequency; the clitic form is rarer, so callers should discount it.
     */
    fun cliticCompletions(
        prefix: String,
        limit: Int,
        dialect: Boolean,
    ): List<Candidate> {
        if (language.script != Script.ARABIC || prefix.length < 3 || prefix.length > 64) return emptyList()
        val best = ArrayList<Candidate>(limit)
        val seen = HashSet<String>()
        for ((clitic, stemStart) in ARABIC_CLITIC_PREFIXES) {
            if (!prefix.startsWith(clitic)) continue
            // ل + ال is written لل: complete the ال-word and write it back with one alef dropped.
            val stem = stemStart + prefix.substring(clitic.length)
            if (stem.length < 2 + stemStart.length) continue
            for (c in completions(stem, limit, dialect)) {
                val word = clitic + c.word.substring(stemStart.length)
                if (seen.add(word)) insertBestCandidate(best, Candidate(word, c.score), limit)
            }
        }
        return best
    }

    /**
     * Typo-tolerant Arabic completions behind an attached conjunction or preposition (e.g. وخياىر → وخيار).
     * Suggestion-only seam; never called by correction/autocorrect.
     * Evaluates at most the two longest eligible clitic matches, requiring at least 3 substantive typed stem letters.
     */
    fun cliticFuzzyCompletions(
        prefix: String,
        limit: Int,
        dialect: Boolean,
    ): List<Candidate> {
        if (language.script != Script.ARABIC || prefix.length < 4 || prefix.length > 32 || limit <= 0) {
            return emptyList()
        }

        val effectiveLimit = minOf(limit, 4)
        val candidateMap = HashMap<String, Double>()
        var branchesEvaluated = 0

        for ((clitic, stemStart) in ARABIC_CLITIC_PREFIXES) {
            if (!prefix.startsWith(clitic)) continue
            val typedStemAfterClitic = prefix.substring(clitic.length)
            if (typedStemAfterClitic.length < 3) continue

            val stem = stemStart + typedStemAfterClitic
            val stemCandidates = fuzzyCompletions(stem, effectiveLimit, dialect)

            for (c in stemCandidates) {
                if (stemStart.isNotEmpty() && !c.word.startsWith(stemStart)) continue
                val word = clitic + c.word.substring(stemStart.length)
                if (word == prefix || word.startsWith(prefix)) continue

                val existing = candidateMap[word]
                if (existing == null || c.score > existing) {
                    candidateMap[word] = c.score
                }
            }

            branchesEvaluated++
            if (branchesEvaluated >= 2) break
        }

        if (candidateMap.isEmpty()) return emptyList()

        return candidateMap.entries
            .sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key })
            .take(effectiveLimit)
            .map { Candidate(it.key, it.value) }
    }

    private data class FuzzyKey(
        val prefix: String,
        val limit: Int,
        val dialect: Boolean,
    )

    private val fuzzyCache =
        object : LinkedHashMap<FuzzyKey, List<Candidate>>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<FuzzyKey, List<Candidate>>?) = size > 128
        }

    /** Typo-tolerant prefix completions; score equals frequency * weight. */
    fun fuzzyCompletions(
        prefix: String,
        limit: Int,
        dialect: Boolean,
    ): List<Candidate> {
        if (prefix.length < 3 || prefix.length > 64 || limit <= 0) return emptyList()
        val key = FuzzyKey(prefix, limit, dialect)
        synchronized(fuzzyCache) {
            fuzzyCache[key]?.let { return it }
        }
        val computed = computeFuzzyCompletions(prefix, limit, dialect)
        val result = java.util.Collections.unmodifiableList(ArrayList(computed))
        synchronized(fuzzyCache) {
            fuzzyCache[key] = result
        }
        return result
    }

    private fun computeFuzzyCompletions(
        prefix: String,
        limit: Int,
        dialect: Boolean,
    ): List<Candidate> {
        val normalizedPrefix = normalize(prefix, language) ?: return emptyList()
        if (normalizedPrefix.length < 3) return emptyList()

        val variants = prefixVariants(normalizedPrefix)
        if (variants.isEmpty()) return emptyList()

        val candidateMap = HashMap<String, Double>()
        for ((variant, weight) in variants) {
            val topCompletions = completions(variant, limit = 2, dialect = dialect)
            for (comp in topCompletions) {
                val compNorm = normalize(comp.word, language) ?: continue
                if (compNorm.startsWith(normalizedPrefix)) continue
                val score = comp.score * weight
                val existing = candidateMap[comp.word]
                if (existing == null || score > existing) {
                    candidateMap[comp.word] = score
                }
            }
        }

        if (candidateMap.isEmpty()) return emptyList()
        val best = ArrayList<Candidate>(limit)
        for ((word, score) in candidateMap) {
            insertBestCandidate(best, Candidate(word, score), limit)
        }
        return best
    }

    /**
     * Lazy O(1) English phonetic skeleton index for strip-only recovery of vowel-garbled and
     * phonetic misspellings (e.g. fone -> phone, buitfull -> beautiful, cricit -> cricket).
     */
    private val phoneticIndex: Map<String, List<Entry>> by lazy {
        if (!language.englishPhonetics) return@lazy emptyMap()
        val map = HashMap<String, MutableList<Entry>>(16_384)
        for (entry in entries) {
            if (entry.hidden || entry.isDialectOnly || entry.frequency < PHONETIC_MIN_FREQ) continue
            val norm = entry.normalized
            if (norm.length < 4 || norm.any { it !in 'a'..'z' }) continue
            val key = phoneticKey(norm)
            if (key.length < 2) continue
            val bucket = map.getOrPut(key) { ArrayList(4) }
            insertBestEntry(bucket, entry, 4)
        }
        map
    }

    /** Strip-only phonetic matches sharing the English consonant skeleton; never used for auto-correction. */
    fun phoneticCompletions(
        word: String,
        limit: Int,
    ): List<Candidate> {
        if (!language.englishPhonetics || limit <= 0 || word.length !in 4..32) return emptyList()
        if (word.drop(1).any { it.isUpperCase() }) return emptyList()
        val normalized = normalize(word, language) ?: return emptyList()
        if (normalized.length !in 4..32 || normalized.any { it !in 'a'..'z' }) return emptyList()
        if (normalized in language.keepAsTyped || exact.containsKey(normalized)) return emptyList()
        val key = phoneticKey(normalized)
        if (key.length < 2) return emptyList()
        val bucket = phoneticIndex[key] ?: return emptyList()
        val out = ArrayList<Candidate>(minOf(limit, bucket.size))
        for (entry in bucket) {
            if (entry.normalized == normalized) continue
            // Bound length divergence so wildly different words sharing a short skeleton stay out.
            if (kotlin.math.abs(entry.normalized.length - normalized.length) > maxOf(3, normalized.length / 2)) continue
            out.add(Candidate(entry.original, entry.frequency.toDouble()))
            if (out.size >= limit) break
        }
        return out
    }

    /**
     * Suggestion-only candidates generated from common English orthographic rewrite rules.
     * Evaluated when exact and fuzzy prefix matches are absent. Not used for auto-correction.
     */
    fun ruleCompletions(
        word: String,
        rules: EnglishMisspellRules,
        limit: Int,
    ): List<Candidate> {
        if (language.script != Script.LATIN || limit <= 0) return emptyList()
        if (word.length !in 4..32) return emptyList()
        // Reject uppercase letters after the first character (allow sentence-initial caps if normalize handles)
        if (word.drop(1).any { it.isUpperCase() }) return emptyList()
        val normalized = normalize(word, language) ?: return emptyList()
        // Must be all lowercase-safe letters
        if (normalized.length !in 4..32 || normalized.any { !it.isLowerCase() || it !in language.alphabet }) return emptyList()
        if (normalized in language.keepAsTyped) return emptyList()
        if (exact.containsKey(normalized)) return emptyList()
        if (normalized in language.contractions || normalized in language.contractionHints) return emptyList()
        if (knownPlural(normalized) || unfinishedPrefix(normalized)) return emptyList()

        val candidates = rules.candidates(normalized)
        if (candidates.isEmpty()) return emptyList()

        val matched = ArrayList<Candidate>()
        for ((cand, cost) in candidates) {
            val entry = exact[cand] ?: continue
            if (entry.hidden) continue
            val score = entry.frequency * kotlin.math.exp(-cost)
            matched.add(Candidate(entry.original, score))
        }

        if (matched.isEmpty()) return emptyList()

        return matched
            .sortedWith(compareByDescending<Candidate> { it.score }.thenBy { it.word })
            .take(limit)
    }

    private data class DistantKey(
        val typed: String,
        val limit: Int,
        val dialect: Boolean,
        val minFrequency: Long,
        val includeFirstLetterNeighbors: Boolean,
    )

    private val distantCache =
        object : LinkedHashMap<DistantKey, List<Candidate>>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<DistantKey, List<Candidate>>?) = size > 128
        }

    /**
     * Last resort for a long word with two slips (definatly → definitely): words sharing the first letter
     * (or bounded phonetic/QWERTY first-letter neighbors when requested) whose start is within two edits
     * of [prefix]. Closer matches always beat more frequent ones.
     */
    fun distantCompletions(
        prefix: String,
        limit: Int,
        dialect: Boolean,
        minFrequency: Long = 0L,
        includeFirstLetterNeighbors: Boolean = false,
    ): List<Candidate> {
        val minLen = if (includeFirstLetterNeighbors) 4 else 5
        if (prefix.length < minLen || prefix.length > 32 || limit <= 0) return emptyList()
        val typed = normalize(prefix, language) ?: return emptyList()
        if (typed.length < minLen) return emptyList()
        val key = DistantKey(typed, limit, dialect, minFrequency, includeFirstLetterNeighbors)
        synchronized(distantCache) {
            distantCache[key]?.let { return it }
        }
        val firstChar = typed[0]
        val buckets =
            if (includeFirstLetterNeighbors && language.firstLetterConfusions.isNotEmpty()) {
                val neighbors = language.firstLetterConfusions[firstChar].orEmpty().take(3)
                buildList(1 + neighbors.size) {
                    add(firstChar.toString())
                    for (n in neighbors) add(n.toString())
                }
            } else {
                listOf(firstChar.toString())
            }
        val byDistance = Array(MAX_DISTANCE) { ArrayList<Candidate>(limit) }
        val bufSize = typed.length + MAX_DISTANCE + 2
        val buf0 = IntArray(bufSize)
        val buf1 = IntArray(bufSize)
        val buf2 = IntArray(bufSize)
        val useAsciiMask = language.script == Script.LATIN
        var typedMask = 0
        if (useAsciiMask) {
            for (i in 0 until typed.length) {
                val c = typed[i]
                if (c in 'a'..'z') {
                    typedMask = typedMask or (1 shl (c - 'a'))
                } else if (c == 'ñ') {
                    typedMask = typedMask or (1 shl 26)
                }
            }
        }
        for (bucketIdx in buckets.indices) {
            val first = buckets[bucketIdx]
            val isNeighborBucket = bucketIdx > 0
            val bucketMinFreq = if (isNeighborBucket) maxOf(minFrequency, 1_000L) else minFrequency
            var index = entries.binarySearchBy(first) { it.normalized }.let { if (it < 0) -it - 1 else it }
            while (index < entries.size) {
                val entry = entries[index++]
                if (!entry.normalized.startsWith(first)) break
                if ((!dialect && entry.isDialectOnly) || entry.hidden || entry.frequency < bucketMinFreq) continue
                val dist1Full = byDistance[0].size == limit
                if (dist1Full && entry.frequency.toDouble() <= byDistance[0][limit - 1].score) continue
                val maxDist =
                    if (dist1Full || (byDistance[1].size == limit && entry.frequency.toDouble() <= byDistance[1][limit - 1].score)) {
                        1
                    } else {
                        MAX_DISTANCE
                    }
                if (entry.normalized.length < typed.length - maxDist) continue
                if (useAsciiMask) {
                    val m = minOf(entry.normalized.length, typed.length + maxDist)
                    var wordMask = 0
                    for (k in 0 until m) {
                        val c = entry.normalized[k]
                        if (c in 'a'..'z') {
                            wordMask = wordMask or (1 shl (c - 'a'))
                        } else if (c == 'ñ') {
                            wordMask = wordMask or (1 shl 26)
                        }
                    }
                    if (Integer.bitCount(typedMask and wordMask.inv()) > maxDist) continue
                }
                val distance = prefixDistance(typed, entry.normalized, maxDist, buf0, buf1, buf2)
                if (distance in 1..maxDist) {
                    insertBestCandidate(byDistance[distance - 1], Candidate(entry.original, entry.frequency.toDouble()), limit)
                }
            }
        }
        val result = java.util.Collections.unmodifiableList(byDistance.flatMap { it }.take(limit))
        synchronized(distantCache) {
            distantCache[key] = result
        }
        return result
    }

    /** Fewest edits (with adjacent swaps) turning [typed] into some start of [word]; above [cap] is cap + 1. */
    private fun prefixDistance(
        typed: String,
        word: String,
        cap: Int,
        buf0: IntArray,
        buf1: IntArray,
        buf2: IntArray,
    ): Int {
        val m = minOf(word.length, typed.length + cap)
        var before = buf0
        var previous = buf1
        var current = buf2
        val initHi = minOf(m, cap)
        for (j in 0..initHi) previous[j] = j
        if (initHi + 1 <= m) previous[initHi + 1] = cap + 1
        for (i in 1..typed.length) {
            val lo = maxOf(1, i - cap)
            val hi = minOf(m, i + cap)
            if (lo == 1) {
                current[0] = i
            } else {
                current[lo - 1] = cap + 1
            }
            if (hi == i + cap && hi <= m) previous[hi] = cap + 1
            var rowBest = if (lo == 1) i else cap + 1
            val ti = typed[i - 1]
            for (j in lo..hi) {
                val cost = if (ti == word[j - 1]) 0 else 1
                var value = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
                if (i > 1 && j > 1 && ti == word[j - 2] && typed[i - 2] == word[j - 1]) {
                    value = minOf(value, before[j - 2] + 1)
                }
                current[j] = value
                if (value < rowBest) rowBest = value
            }
            if (rowBest > cap) return cap + 1
            val spare = before
            before = previous
            previous = current
            current = spare
        }
        val endLo = maxOf(0, typed.length - cap)
        val endHi = minOf(m, typed.length + cap)
        var best = cap + 1
        for (j in endLo..endHi) {
            val v = previous[j]
            if (v < best) best = v
        }
        return best
    }

    private fun prefixVariants(prefix: String): List<Pair<String, Double>> {
        val n = prefix.length
        val out = ArrayList<Pair<String, Double>>(n * 6)
        val buf = CharArray(n + 1)
        prefix.toCharArray(buf, 0, 0, n)

        // Transposition: 0.95
        for (i in 0 until n - 1) {
            val a = buf[i]
            val b = buf[i + 1]
            if (a != b) {
                buf[i] = b
                buf[i + 1] = a
                out += String(buf, 0, n) to 0.95
                buf[i] = a
                buf[i + 1] = b
            }
        }

        if (language.script == Script.LATIN) {
            // Adjacent substitution: 0.8 (plus low-cost paired letters such as n <-> ñ)
            for (i in 0 until n) {
                val orig = buf[i]
                val paired = language.letterPairs[orig]
                for (c in language.alphabet) {
                    if (c != orig && (language.adjacent(orig, c) || c == paired)) {
                        buf[i] = c
                        val weight = if (c == paired && !language.adjacent(orig, c)) 0.85 else language.typoWeight(orig, c)
                        out += String(buf, 0, n) to weight
                    }
                }
                buf[i] = orig
            }
            // Double a letter: 0.9
            for (i in 0 until n) {
                prefix.toCharArray(buf, 0, 0, i + 1)
                buf[i + 1] = prefix[i]
                if (i + 1 < n) prefix.toCharArray(buf, i + 2, i + 1, n)
                out += String(buf, 0, n + 1) to 0.9
            }
            // Undouble a letter: 0.9
            for (i in 0 until n - 1) {
                if (prefix[i] == prefix[i + 1]) {
                    if (i > 0) prefix.toCharArray(buf, 0, 0, i)
                    prefix.toCharArray(buf, i, i + 1, n)
                    out += String(buf, 0, n - 1) to 0.9
                }
            }
            missingAndExtraLetters(prefix, buf, out)
        } else {
            // Arabic: adjacent substitution: 0.8 (excluding dialect-sensitive pairs)
            for (i in 0 until n) {
                val orig = buf[i]
                for (c in language.alphabet) {
                    if (c != orig && language.adjacent(orig, c) && !isDialectSensitive(orig, c)) {
                        buf[i] = c
                        out += String(buf, 0, n) to language.typoWeight(orig, c)
                    }
                }
                buf[i] = orig
            }
            missingAndExtraLetters(prefix, buf, out)
        }
        return out
    }

    /**
     * A skipped or stray letter is the commonest slip in a long word, and every later keystroke keeps the
     * exact prefix dead: "unfortunatl" needs the missing e, "beautiiful" the extra i dropped.
     */
    private fun missingAndExtraLetters(
        prefix: String,
        buf: CharArray,
        out: MutableList<Pair<String, Double>>,
    ) {
        val n = prefix.length
        if (n < 4) return
        // The first letter is rarely the slip, and keeping it bounds the candidate set.
        for (i in 1 until n) {
            prefix.toCharArray(buf, 0, 0, i)
            if (i + 1 < n) prefix.toCharArray(buf, i, i + 1, n)
            // Weight deletions by keyboard proximity in Latin so non-adjacent slips (wjere -> where,
            // theu -> they, takez -> takes, needz -> needs) are not outvoted by deleting the misclicked key,
            // while preserving interior extra-letter spelling slips in longer words (voutcher, comphrehensive).
            val weight =
                if (language.script == Script.LATIN) {
                    val stray =
                        (prefix[i - 1] == prefix[i] || language.adjacent(prefix[i - 1], prefix[i])) ||
                            (i + 1 < n && (prefix[i + 1] == prefix[i] || language.adjacent(prefix[i + 1], prefix[i])))
                    when {
                        stray -> 0.7
                        i < n - 1 && n >= 6 -> 0.65
                        else -> continue
                    }
                } else {
                    0.7
                }
            out += String(buf, 0, n - 1) to weight
        }
        for (i in 1..n) {
            prefix.toCharArray(buf, 0, 0, i)
            if (i < n) prefix.toCharArray(buf, i + 1, i, n)
            for (c in language.alphabet) {
                buf[i] = c
                out += String(buf, 0, n + 1) to 0.7
            }
        }
    }

    private val correctionOptionsCache =
        object : LinkedHashMap<String, List<Candidate>>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Candidate>>?) = size > 128
        }

    /** Full Latin dictionary words one plausible keyboard edit away; unfinished completions are excluded. */
    fun correctionOptions(word: String): List<Candidate> {
        if (language.script != Script.LATIN || word.length !in 3..32) return emptyList()
        synchronized(correctionOptionsCache) {
            correctionOptionsCache[word]?.let { return it }
        }
        val computed = computeCorrectionOptions(word)
        synchronized(correctionOptionsCache) {
            correctionOptionsCache[word] = computed
        }
        return computed
    }

    /** Equal-length Latin edit variants (transpositions + adjacent/paired substitutions) for prefix-override checks. */
    private fun equalLengthVariants(prefix: String): List<Pair<String, Double>> {
        val n = prefix.length
        val out = ArrayList<Pair<String, Double>>(n * 5)
        val buf = CharArray(n)
        prefix.toCharArray(buf, 0, 0, n)

        for (i in 0 until n - 1) {
            val a = buf[i]
            val b = buf[i + 1]
            if (a != b) {
                buf[i] = b
                buf[i + 1] = a
                out += String(buf, 0, n) to 0.95
                buf[i] = a
                buf[i + 1] = b
            }
        }
        for (i in 0 until n) {
            val orig = buf[i]
            val paired = language.letterPairs[orig]
            for (c in language.alphabet) {
                if (c != orig && (language.adjacent(orig, c) || c == paired)) {
                    buf[i] = c
                    val weight = if (c == paired && !language.adjacent(orig, c)) 0.85 else language.typoWeight(orig, c)
                    out += String(buf, 0, n) to weight
                }
            }
            buf[i] = orig
        }
        return out
    }

    private fun computeCorrectionOptions(word: String): List<Candidate> {
        val normalized = normalize(word, language) ?: return emptyList()
        if (word.any { !it.isLetter() } || word.drop(1).any { it.isUpperCase() }) return emptyList()
        if (normalized in language.keepAsTyped || normalized in language.contractions || exact.containsKey(normalized)) return emptyList()
        val pluralStemFreq = knownPluralStemFreq(normalized)
        val pluralOverrideMinFreq =
            if (pluralStemFreq != null) maxOf(PLURAL_OVERRIDE_MIN_FREQ, pluralStemFreq * PLURAL_OVERRIDE_RATIO) else 0L
        val prefixCompletions =
            if (normalized.length >= 4) {
                complete(normalized, limit = 8, dialect = false, includeAliases = false).filter {
                    it.word.length > normalized.length && (it.score >= 300.0 || it.word in language.supplementalWords)
                }
            } else {
                emptyList()
            }
        if (prefixCompletions.any { it.word in language.supplementalWords }) return emptyList()
        val prefixMass = if (prefixCompletions.isNotEmpty()) prefixCompletions.sumOf { it.score } else 0.0
        val prefixOverrideMinFreq =
            if (prefixMass > 0.0) maxOf(PREFIX_OVERRIDE_MIN_FREQ, (prefixMass * PREFIX_OVERRIDE_RATIO).toLong()) else 0L
        val overrideMinFreq = maxOf(prefixOverrideMinFreq, pluralOverrideMinFreq)
        if (overrideMinFreq > maxEntryFrequency) return emptyList()

        val scores = HashMap<String, Candidate>()

        fun considerEntry(
            entry: Entry,
            weight: Double,
            variantLength: Int,
        ): Boolean {
            if (entry.hidden || entry.normalized == normalized) return false
            if (overrideMinFreq > 0L &&
                (variantLength != normalized.length || entry.frequency < overrideMinFreq)
            ) {
                return false
            }
            val score = entry.frequency * weight
            if (score < 300.0 || midWord(normalized, entry)) return false
            val old = scores[entry.original]
            if (old == null || score > old.score) scores[entry.original] = Candidate(entry.original, score)
            return true
        }

        val variants = if (overrideMinFreq > 0L) equalLengthVariants(normalized) else prefixVariants(normalized)
        for ((variant, weight) in variants) {
            val entry = exact[variant]
            val added = entry != null && considerEntry(entry, weight, variant.length)
            // Only fall back to a homograph contraction (e.g. ita -> its blocked by italian/italy, rescue it's)
            // when the uncontracted entry itself was blocked by midWord, so clear words like were/its never tie.
            if (!added && entry != null && variant.length == normalized.length) {
                val hint = language.contractionHints[variant]
                if (hint != null) {
                    exact[hint.lowercase(Locale.ROOT)]?.let { considerEntry(it, weight, variant.length) }
                }
            }
        }
        // High-frequency 4-letter words missing one interior letter (tht -> that, fom -> from, wth -> with).
        if (normalized.length == 3) {
            val minInteriorFreq = maxOf(INTERIOR_OMISSION_MIN_FREQ, totalFrequency / 6_000L)
            val buf = CharArray(4)
            for (i in 1..2) {
                normalized.toCharArray(buf, 0, 0, i)
                normalized.toCharArray(buf, i + 1, i, 3)
                for (c in language.alphabet) {
                    buf[i] = c
                    val entry = exact[String(buf, 0, 4)] ?: continue
                    if (entry.hidden || entry.frequency < minInteriorFreq || midWord(normalized, entry)) continue
                    val score = entry.frequency * INTERIOR_OMISSION_WEIGHT
                    val old = scores[entry.original]
                    if (old == null || score > old.score) scores[entry.original] = Candidate(entry.original, score)
                }
            }
        }
        return java.util.Collections.unmodifiableList(scores.values.sortedByDescending { it.score }.take(12))
    }

    /**
     * Rare/obscure Latin words that are 1 QWERTY-adjacent substitution away from an overwhelmingly common
     * word (hou -> you, ans -> and, ger -> get, ti -> to). Used only when physical tap evidence leans
     * strongly onto the neighbor key.
     */
    internal fun rareWordAdjacentOptions(word: String): List<Candidate> {
        if (language.script != Script.LATIN || word.length !in 2..32) return emptyList()
        if (word.any { !it.isLetter() } || word.drop(1).any { it.isUpperCase() }) return emptyList()
        val normalized = normalize(word, language) ?: return emptyList()
        if (normalized in language.keepAsTyped || normalized in language.contractions || normalized in language.confusions) {
            return emptyList()
        }
        val typedFreq = exact[normalized]?.frequency ?: 0L
        val maxTyped = if (normalized.length == 2) RARE_TWO_LETTER_MAX_FREQ else RARE_REAL_WORD_MAX_FREQ
        if (normalized.length >= 3 && typedFreq !in 1L..maxTyped) return emptyList()
        if (normalized.length == 2 && typedFreq > maxTyped) return emptyList()
        val minTargetFreq = if (normalized.length == 2) RARE_TWO_LETTER_TARGET_MIN_FREQ else RARE_REAL_WORD_TARGET_MIN_FREQ
        val minRatio = if (normalized.length == 2) RARE_TWO_LETTER_RATIO else RARE_REAL_WORD_RATIO
        val requiredFreq = maxOf(minTargetFreq, maxOf(typedFreq, 1L) * minRatio)

        val scores = HashMap<String, Candidate>()
        val buf = normalized.toCharArray()
        for (i in buf.indices) {
            val orig = buf[i]
            val paired = language.letterPairs[orig]
            for (c in language.alphabet) {
                if (c == orig || (!language.adjacent(orig, c) && c != paired)) continue
                buf[i] = c
                val entry = exact[String(buf)] ?: continue
                if (entry.hidden || entry.frequency < requiredFreq) continue
                val weight = if (c == paired && !language.adjacent(orig, c)) 0.85 else language.typoWeight(orig, c)
                val score = entry.frequency * weight
                val old = scores[entry.original]
                if (old == null || score > old.score) scores[entry.original] = Candidate(entry.original, score)
            }
            buf[i] = orig
        }
        return scores.values.sortedByDescending { it.score }.take(6)
    }

    /**
     * True when an unknown Latin word is 1 plausible keyboard slip (adjacent sub, transposition, or
     * double/undouble) from a top common word, so passive learning on Space will not immunize typos
     * like yiu/yiur/nkt/thry unless explicitly confirmed by tapping the strip or confirming an undo.
     */
    fun hasLikelyTypoTarget(word: String): Boolean {
        if (language.script != Script.LATIN || word.length !in 3..32) return false
        if (word.any { !it.isLetter() } || word.drop(1).any { it.isUpperCase() }) return false
        val normalized = normalize(word, language) ?: return false
        if (normalized in language.keepAsTyped || normalized in language.contractions || exact.containsKey(normalized)) {
            return false
        }
        val pluralStemFreq = knownPluralStemFreq(normalized)
        val minFreq =
            if (pluralStemFreq != null) {
                maxOf(PLURAL_OVERRIDE_MIN_FREQ, pluralStemFreq * PLURAL_OVERRIDE_RATIO)
            } else {
                maxOf(LIKELY_TYPO_TARGET_MIN_FREQ, totalFrequency / 14_000L)
            }
        if (minFreq > maxEntryFrequency) return false

        fun hits(candidate: String): Boolean {
            val entry = exact[candidate]
            if (entry != null && !entry.hidden && entry.frequency >= minFreq) return true
            val contracted = language.contractions[candidate] ?: language.contractionHints[candidate] ?: return false
            val contractedEntry = exact[contracted.lowercase(Locale.ROOT)] ?: return false
            return !contractedEntry.hidden && contractedEntry.frequency >= minFreq
        }

        val n = normalized.length
        val buf = CharArray(n + 1)
        normalized.toCharArray(buf, 0, 0, n)
        for (i in 0 until n - 1) {
            val a = buf[i]
            val b = buf[i + 1]
            if (a != b) {
                buf[i] = b
                buf[i + 1] = a
                if (hits(String(buf, 0, n))) return true
                buf[i] = a
                buf[i + 1] = b
            }
        }
        for (i in 0 until n) {
            val orig = buf[i]
            val paired = language.letterPairs[orig]
            for (c in language.alphabet) {
                if (c != orig && (language.adjacent(orig, c) || c == paired)) {
                    buf[i] = c
                    if (hits(String(buf, 0, n))) return true
                }
            }
            buf[i] = orig
        }
        for (i in 0 until n) {
            normalized.toCharArray(buf, 0, 0, i + 1)
            buf[i + 1] = normalized[i]
            if (i + 1 < n) normalized.toCharArray(buf, i + 2, i + 1, n)
            if (hits(String(buf, 0, n + 1))) return true
        }
        if (n >= 4) {
            for (i in 0 until n) {
                val stray =
                    (i > 0 && (normalized[i - 1] == normalized[i] || language.adjacent(normalized[i - 1], normalized[i]))) ||
                        (i + 1 < n && (normalized[i + 1] == normalized[i] || language.adjacent(normalized[i + 1], normalized[i])))
                if (!stray) continue
                if (i > 0) normalized.toCharArray(buf, 0, 0, i)
                if (i + 1 < n) normalized.toCharArray(buf, i, i + 1, n)
                if (hits(String(buf, 0, n - 1))) return true
            }
        }
        return false
    }

    /** Normalized next-letter frequency shares after [prefix] for subtle tap-time key gravity. */
    fun nextLetterWeights(
        prefix: String,
        dialect: Boolean,
    ): Map<Char, Float> {
        if (prefix.isEmpty() || prefix.length > 24) return emptyMap()
        val normalizedPrefix = normalize(prefix, language) ?: return emptyMap()
        if (normalizedPrefix.isEmpty()) return emptyMap()
        val nextIndex = normalizedPrefix.length
        val counts = HashMap<Char, Long>(16)
        var total = 0L

        if (normalizedPrefix.length <= 3) {
            val cached = shortPrefixes[normalizedPrefix] ?: return emptyMap()
            for (entry in cached) {
                if ((!dialect && entry.isDialectOnly) || entry.hidden) continue
                if (entry.normalized.length <= nextIndex) continue
                val next = entry.normalized[nextIndex]
                counts[next] = (counts[next] ?: 0L) + entry.frequency
                total += entry.frequency
            }
        } else {
            var low = 0
            var high = entries.size
            while (low < high) {
                val mid = (low + high) ushr 1
                if (entries[mid].normalized < normalizedPrefix) low = mid + 1 else high = mid
            }
            var index = low
            var scanned = 0
            while (index < entries.size && scanned < 64) {
                val entry = entries[index++]
                scanned++
                if (!entry.normalized.startsWith(normalizedPrefix)) break
                if ((!dialect && entry.isDialectOnly) || entry.hidden) continue
                if (entry.normalized.length <= nextIndex) continue
                val next = entry.normalized[nextIndex]
                counts[next] = (counts[next] ?: 0L) + entry.frequency
                total += entry.frequency
            }
        }
        if (total < NEXT_LETTER_MIN_MASS || counts.isEmpty()) return emptyMap()
        val out = HashMap<Char, Float>(counts.size * 2)
        val denom = total.toFloat()
        for ((ch, freq) in counts) {
            out[ch] = freq.toFloat() / denom
        }
        return out
    }

    internal enum class EditTier {
        EXACT_CONTRACTION,
        ONE_EDIT_ADJACENT,
        ONE_EDIT_DISTANT,
        TWO_EDIT_RESTRICTED,
    }

    internal data class CorrectionReading(
        val word: String,
        val channelWeight: Double,
        val tier: EditTier = EditTier.ONE_EDIT_ADJACENT,
    )

    /** Surface spelling variants sharing a folded Latin key (e.g. esta -> está) for strip-only context scoring. */
    fun spellingVariants(word: String): List<String> {
        if (!language.foldDiacritics || word.isEmpty()) return emptyList()
        val lower = word.lowercase(Locale.ROOT)
        val normalized = normalize(word, language) ?: return emptyList()
        val group = spellings[normalized] ?: return emptyList()
        if (group.size <= 1 && group.firstOrNull()?.original == lower) return emptyList()
        return group.mapNotNull { variant -> variant.original.takeIf { it != lower } }
    }

    /**
     * Conservative accent restoration for Latin diacritic-folding languages (e.g. tambien -> también).
     * Never strips a deliberately typed accent and never auto-replaces explicit minimal pairs or
     * words where the unaccented form is genuinely competitive (esta/está, mas/más, hablo/habló).
     */
    private fun latinAccentReading(word: String): String? {
        if (!language.foldDiacritics || word.length !in 2..32) return null
        if (word.any { !it.isLetter() } || word.drop(1).any { it.isUpperCase() }) return null
        val lower = word.lowercase(Locale.ROOT)
        if (lower in language.keepAsTyped || lower in language.confusions) return null
        if (lower.any { it in LATIN_DIACRITICS }) return null
        val normalized = normalize(word, language) ?: return null
        val group = spellings[normalized] ?: return null
        val top = group.first()
        if (top.original == lower) return null
        val typedFreq = originals[lower] ?: 0L
        val rival = group.firstOrNull { it !== top && it.original != lower }?.frequency ?: 0L
        return if (top.frequency >= 300L && top.frequency >= 12 * typedFreq && top.frequency >= 3 * rival) {
            top.original
        } else {
            null
        }
    }

    /** Keep lexical eligibility here; the contextual engine makes the automatic-edit decision. */
    internal fun latinReadings(word: String): List<CorrectionReading> {
        val lower = word.lowercase(Locale.ROOT)
        language.contractions[lower]?.let {
            return listOf(CorrectionReading(it, 1.0, EditTier.EXACT_CONTRACTION))
        }
        latinAccentReading(word)?.let {
            return listOf(CorrectionReading(it, 1.0, EditTier.EXACT_CONTRACTION))
        }
        val options = correctionOptions(word)
        if (options.isNotEmpty()) {
            return options.map {
                CorrectionReading(it.word, (it.score / maxOf(frequency(it.word), 1L)).coerceIn(1e-6, 1.0), EditTier.ONE_EDIT_ADJACENT)
            }
        }
        return latinDistantReadings(word)
    }

    internal fun latinDistantReadings(word: String): List<CorrectionReading> {
        if (language.script != Script.LATIN || word.length !in 3..32) return emptyList()
        if (word.any { !it.isLetter() } || word.drop(1).any { it.isUpperCase() }) return emptyList()
        val lower = word.lowercase(Locale.ROOT)
        if (lower in language.keepAsTyped) return emptyList()
        val normalized = normalize(word, language) ?: return emptyList()
        if (exact.containsKey(normalized) || knownPlural(normalized) || unfinishedPrefix(normalized)) return emptyList()

        val oneEdit = HashMap<String, Pair<Double, Double>>() // word -> (score, weight)

        fun consider(
            candidate: String,
            weight: Double,
        ) {
            if (candidate.length < 3) return
            if (lower.length == 3 && weight < 0.9) return
            val entry = exact[candidate] ?: return
            if (entry.hidden || midWord(normalized, entry)) return
            val score = entry.frequency * weight
            val prev = oneEdit[entry.original]
            if (prev == null || score > prev.first) oneEdit[entry.original] = score to weight
        }

        val n = lower.length
        for (i in 0 until n - 1) {
            consider(lower.substring(0, i) + lower[i + 1] + lower[i] + lower.substring(i + 2), 1.0)
        }
        for (i in 0 until n) {
            val orig = lower[i]
            val paired = language.letterPairs[orig]
            for (c in language.alphabet) {
                if (c != orig) {
                    val weight =
                        when {
                            language.adjacent(orig, c) -> 0.9
                            c == paired -> 0.85
                            orig in VOWELS && c in VOWELS -> 0.4
                            else -> 0.15
                        }
                    consider(lower.substring(0, i) + c + lower.substring(i + 1), weight)
                }
            }
        }
        for (i in 0 until n) {
            val stray =
                (i > 0 && (lower[i - 1] == lower[i] || language.adjacent(lower[i - 1], lower[i]))) ||
                    (i + 1 < n && (lower[i + 1] == lower[i] || language.adjacent(lower[i + 1], lower[i])))
            if (stray) {
                consider(lower.substring(0, i) + lower.substring(i + 1), 0.7)
            }
        }
        for (i in 0..n) {
            val prev = if (i > 0) lower[i - 1] else null
            for (d in language.alphabet) {
                val weight =
                    when {
                        prev != null && d == prev -> 0.9
                        d in "aeiouh" -> 0.5
                        else -> 0.3
                    }
                consider(lower.substring(0, i) + d + lower.substring(i), weight)
            }
        }
        if (oneEdit.isNotEmpty()) {
            return oneEdit.entries
                .sortedByDescending { it.value.first }
                .take(6)
                .map { (w, pair) -> CorrectionReading(w, pair.second.coerceIn(1e-6, 1.0), EditTier.ONE_EDIT_DISTANT) }
        }
        if (lower.length < 5) return emptyList()

        val twoEdit = HashMap<String, Pair<Double, Double>>()
        val buf = CharArray(lower.length + 3)
        val first = HashMap<String, Double>(lower.length * 8)
        forEachRestrictedEdit(lower, buf) { mid, w1 ->
            val prev = first[mid]
            if (prev == null || w1 > prev) first[mid] = w1
        }
        for ((mid, w1) in first) {
            forEachRestrictedEdit(mid, buf) { cand, w2 ->
                if (cand.length < 4) return@forEachRestrictedEdit
                val entry = exact[cand] ?: return@forEachRestrictedEdit
                if (entry.hidden || midWord(normalized, entry)) return@forEachRestrictedEdit
                val weight = w1 * w2 * 0.2
                val score = entry.frequency * weight
                val prev = twoEdit[entry.original]
                if (prev == null || score > prev.first) twoEdit[entry.original] = score to weight
            }
        }
        return twoEdit.entries
            .sortedByDescending { it.value.first }
            .take(6)
            .map { (w, pair) -> CorrectionReading(w, pair.second.coerceIn(1e-6, 1.0), EditTier.TWO_EDIT_RESTRICTED) }
    }

    /**
     * The dictionary spelling the typed word should become, or null when it should stay as typed.
     * English: contractions, 1-edit / 2-edit corrections.
     * Arabic: loose variants, clitic-decomp guards, tanween as noon, 1-edit adjacent/transposition.
     */
    fun correction(word: String): String? {
        if (word.isEmpty() || word.length > 32) return null
        synchronized(cache) { if (cache.containsKey(word)) return cache[word] }
        val result = if (language.script == Script.LATIN) latinCorrection(word) else arabicCorrection(word)
        synchronized(cache) { cache[word] = result }
        return result
    }

    /** Suggest-only fix for KNOWN rare words, else null. */
    fun likelyIntended(word: String): String? {
        if (language.script == Script.ARABIC) return arabicIntended(word)
        if (word.length < 3 || word.length > 32) return null
        if (word.drop(1).any { it.isUpperCase() }) return null
        val lower = word.lowercase(Locale.ROOT)
        val typedEntry = exact[lower] ?: return null
        val typedFreq = typedEntry.frequency
        if (typedFreq !in 1L..999L) return null
        val minRatio = if (word.length == 3) 500L else 300L
        val minTargetFreq = if (word.length == 3) 100_000L else 0L

        var bestTarget: Entry? = null
        var bestFreq = 0L

        fun check(cand: String) {
            val entry = exact[cand] ?: return
            if (entry.frequency >= minTargetFreq && entry.frequency >= minRatio * typedFreq && entry.frequency > bestFreq) {
                if (word.length == 3 && midWord(lower, entry)) return
                bestFreq = entry.frequency
                bestTarget = entry
            }
        }

        // Safe edit set: transposition, QWERTY-adjacent substitution, double, undouble
        val n = lower.length
        for (i in 0 until n - 1) {
            check(lower.substring(0, i) + lower[i + 1] + lower[i] + lower.substring(i + 2))
        }
        for (i in 0 until n) {
            val orig = lower[i]
            for (c in language.alphabet) {
                if (c != orig && language.adjacent(orig, c)) {
                    check(lower.substring(0, i) + c + lower.substring(i + 1))
                }
            }
        }
        if (n >= 4) {
            for (i in 0 until n) {
                check(lower.substring(0, i) + lower[i] + lower.substring(i))
            }
            for (i in 0 until n - 1) {
                if (lower[i] == lower[i + 1]) {
                    check(lower.substring(0, i) + lower.substring(i + 1))
                }
            }
        }

        return bestTarget?.original
    }

    private val cache =
        object : LinkedHashMap<String, String?>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>?) = size > 128
        }

    private fun latinCorrection(word: String): String? {
        val lower = word.lowercase(Locale.ROOT)
        language.contractions[lower]?.let { return it }
        latinAccentReading(word)?.let { return it }
        if (word.length < 3 || word.length > 32) return null
        // A typed apostrophe is deliberate (he's, i've); the list has no apostrophe forms, so edits would mangle them.
        if (word.any { !it.isLetter() }) return null
        if (word.drop(1).any { it.isUpperCase() }) return null
        if (lower in language.keepAsTyped) return null
        val normalized = normalize(word, language) ?: return null
        if (exact.containsKey(normalized)) return null
        if (knownPlural(normalized) || unfinishedPrefix(normalized)) return null

        var bestEntry: Entry? = null
        var bestScore = 0.0

        fun consider(
            candidate: String,
            weight: Double,
        ) {
            if (candidate.length < 3) return
            if (lower.length == 3 && weight < 0.9) return
            val entry = exact[candidate] ?: return
            val score = entry.frequency * weight
            if (score > bestScore) {
                bestScore = score
                bestEntry = entry
            }
        }

        // 1-edit
        val n = lower.length
        // Transposition
        for (i in 0 until n - 1) {
            consider(lower.substring(0, i) + lower[i + 1] + lower[i] + lower.substring(i + 2), 1.0)
        }
        // Substitution
        for (i in 0 until n) {
            val orig = lower[i]
            val paired = language.letterPairs[orig]
            for (c in language.alphabet) {
                if (c != orig) {
                    val weight =
                        when {
                            language.adjacent(orig, c) -> 0.9
                            c == paired -> 0.85
                            orig in VOWELS && c in VOWELS -> 0.4
                            else -> 0.15
                        }
                    consider(lower.substring(0, i) + c + lower.substring(i + 1), weight)
                }
            }
        }
        // Deletion
        for (i in 0 until n) {
            val stray =
                (i > 0 && (lower[i - 1] == lower[i] || language.adjacent(lower[i - 1], lower[i]))) ||
                    (i + 1 < n && (lower[i + 1] == lower[i] || language.adjacent(lower[i + 1], lower[i])))
            if (stray) {
                consider(lower.substring(0, i) + lower.substring(i + 1), 0.7)
            }
        }
        // Insertion
        for (i in 0..n) {
            val prev = if (i > 0) lower[i - 1] else null
            for (d in language.alphabet) {
                val weight =
                    when {
                        prev != null && d == prev -> 0.9
                        d in "aeiouh" -> 0.5
                        else -> 0.3
                    }
                consider(lower.substring(0, i) + d + lower.substring(i), weight)
            }
        }

        // 2-edit bounded: deduplicate layer-1 intermediates by max weight and stream layer-2 without list/Pair churn.
        if (bestEntry == null && lower.length >= 5) {
            val buf = CharArray(lower.length + 3)
            val first = HashMap<String, Double>(lower.length * 8)
            forEachRestrictedEdit(lower, buf) { mid, w1 ->
                val prev = first[mid]
                if (prev == null || w1 > prev) first[mid] = w1
            }
            for ((mid, w1) in first) {
                forEachRestrictedEdit(mid, buf) { cand, w2 ->
                    if (cand.length < 4) return@forEachRestrictedEdit
                    val entry = exact[cand] ?: return@forEachRestrictedEdit
                    val score = entry.frequency * w1 * w2 * 0.2
                    if (score > bestScore) {
                        bestScore = score
                        bestEntry = entry
                    }
                }
            }
        }

        val best = bestEntry ?: return null
        return if (bestScore >= 300.0 && !midWord(normalized, best)) best.original else null
    }

    /**
     * Missing-space readings of [word]: two real words run together ("fixit"), or with one stray key between them
     * that sits above the space bar ("fixxit"). Empty when the whole is a normal word or a longer word is still being typed.
     */
    fun splitReadings(word: String): List<SplitReading> {
        if (language.script != Script.LATIN || word.length !in 4..24 || word.any { !it.isLetter() }) return emptyList()
        // Capitals after the first letter are artefacts (AAnd), not a missed space.
        if (word.drop(1).any { it.isUpperCase() }) return emptyList()
        val lower = word.lowercase(Locale.ROOT)
        if (lower in language.keepAsTyped || lower in language.contractions) return emptyList()
        val whole = exact[lower]?.frequency ?: 0L
        val out = LinkedHashMap<String, SplitReading>()

        fun half(text: String): Entry? {
            val entry = exact[text]?.takeUnless { it.hidden || it.isDialectOnly } ?: return null
            val floor =
                when (text.length) {
                    1 -> if (text in language.splitSingleWords) SPLIT_MIN_SINGLE else return null
                    2 -> if (text in language.splitShortWords) SPLIT_MIN_SHORT else return null
                    else -> SPLIT_MIN_HALF
                }
            return entry.takeIf { it.frequency >= floor }
        }

        fun consider(
            left: String,
            right: String,
            stray: Boolean,
        ) {
            // The right half must be a word of its own, not a single letter.
            if (right.length < 2) return
            val l = half(left) ?: return
            val r = half(right) ?: return
            val weaker = minOf(l.frequency, r.frequency)
            // A listed word stays a word unless it is far rarer than both parts (alot, thankyou).
            if (whole > 0 && whole * SPLIT_WHOLE_RATIO >= weaker) return
            out.putIfAbsent("${l.original} ${r.original}", SplitReading(l.original, r.original, stray))
        }
        for (i in 1 until lower.length) {
            consider(lower.substring(0, i), lower.substring(i), false)
            if (lower[i] in language.spaceNeighbours) consider(lower.substring(0, i), lower.substring(i + 1), true)
        }
        return out.values.toList()
    }

    /** Observed full words with a missing letter or one displaced letter: choices, not forced guesses. */
    fun manualAlternatives(word: String): List<Candidate> {
        if (language.script != Script.LATIN || word.length !in 4..12 || word.any { !it.isLetter() }) return emptyList()
        val lower = normalize(word, language) ?: return emptyList()
        if (lower in language.keepAsTyped || lower in language.contractions || exact.containsKey(lower)) return emptyList()
        synchronized(alternativeCache) { alternativeCache[lower]?.let { return it } }
        val candidates = HashMap<String, Candidate>()

        fun consider(spelling: String) {
            val entry = exact[spelling] ?: return
            if (entry.hidden || entry.frequency <= 1L) return
            candidates[entry.original] = Candidate(entry.original, entry.frequency.toDouble())
        }
        // Retain a three-letter stem. Insertion preserves every typed letter in order (sensr/sensor).
        for (i in 3..lower.length) {
            for (letter in language.alphabet) consider(lower.substring(0, i) + letter + lower.substring(i))
        }
        // Adjacent swaps are already ordinary one-edit readings. Recover a letter displaced farther
        // into the word (treis/tires) without opening an unrestricted two-edit dictionary search.
        if (lower.length >= 5) {
            for (from in 1 until lower.length) {
                val rest = lower.removeRange(from, from + 1)
                for (to in 1..rest.length) {
                    if (kotlin.math.abs(from - to) > 1) consider(rest.substring(0, to) + lower[from] + rest.substring(to))
                }
            }
        }
        val result = candidates.values.sortedByDescending { it.score }.take(6)
        synchronized(alternativeCache) { alternativeCache[lower] = result }
        return result
    }

    /** A common short/substituted reading cannot disprove a competitive missing/displaced-letter reading. */
    fun hasCompetingReading(
        word: String,
        candidate: String,
    ): Boolean {
        if (candidate.length < word.length) {
            if (manualAlternatives(word).any { it.word != candidate }) return true
            if (language.script == Script.LATIN && word.length >= 5 &&
                complete(word, 1, dialect = false, includeAliases = false).any { it.word.length > word.length }
            ) {
                return true
            }
            return false
        }
        if (candidate.length == word.length) {
            val candFreq = frequency(candidate)
            return manualAlternatives(word).any { alt ->
                alt.word != candidate &&
                    (
                        alt.word in language.supplementalWords ||
                            candFreq < COMPETING_ALT_OVERRIDE_MIN_FREQ ||
                            alt.score * COMPETING_ALT_RATIO >= candFreq
                    )
            }
        }
        return false
    }

    private val alternativeCache =
        object : LinkedHashMap<String, List<Candidate>>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Candidate>>?) = size > 128
        }

    /** A typed prefix of a more frequent other word is unfinished, not misspelt: "becau" must not become a guess. */
    private fun midWord(
        normalized: String,
        candidate: Entry,
    ): Boolean {
        // Words the typed text begins: one more frequent than the fix, or together a tenth of it (upd → update,
        // not ups; perman → permanent, not german). A typo rarely happens to start that many real words.
        val completions = complete(normalized, limit = 8, dialect = true, includeAliases = false).filter { it.word != candidate.original }
        return completions.any { it.score >= candidate.frequency } || completions.sumOf { it.score } * 10 >= candidate.frequency
    }

    /** An observed completion makes an unknown input a plausible unfinished word (shif, canc, sche).
     * Protect the whole decision: dropping one target can expose a worse alternative.
     */
    private fun unfinishedPrefix(normalized: String): Boolean =
        normalized.length >= 4 &&
            complete(normalized, limit = 8, dialect = false, includeAliases = false).any {
                it.word.length > normalized.length && (it.score >= 300.0 || it.word in language.supplementalWords)
            }

    /** Regular plural stem frequency if [normalized] looks like a regular plural of a listed word, else null. */
    private fun knownPluralStemFreq(normalized: String): Long? {
        if (normalized.length < 4 || !normalized.endsWith('s') || normalized.endsWith("ss")) return null
        exact[normalized.dropLast(1)]?.let { return it.frequency }
        if (normalized.endsWith("es")) exact[normalized.dropLast(2)]?.let { return it.frequency }
        if (language.foldDiacritics) {
            if (normalized.endsWith("ces")) exact[normalized.dropLast(3) + "z"]?.let { return it.frequency }
        } else {
            if (normalized.endsWith("ies")) exact[normalized.dropLast(3) + "y"]?.let { return it.frequency }
        }
        return null
    }

    /** A regular plural of a listed word (sprints, regressions, nodes): valid even when the list lacks it. */
    private fun knownPlural(normalized: String): Boolean = knownPluralStemFreq(normalized) != null

    private inline fun forEachRestrictedEdit(
        word: String,
        buf: CharArray,
        onEdit: (String, Double) -> Unit,
    ) {
        val n = word.length
        word.toCharArray(buf, 0, 0, n)
        // Transposition: 1.0
        for (i in 0 until n - 1) {
            val a = buf[i]
            val b = buf[i + 1]
            buf[i] = b
            buf[i + 1] = a
            onEdit(String(buf, 0, n), 1.0)
            buf[i] = a
            buf[i + 1] = b
        }
        // Vowel->vowel substitution (aeiouy): 0.7
        for (i in 0 until n) {
            val orig = buf[i]
            if (orig in VOWELS_Y) {
                for (v in VOWELS_Y) {
                    if (v != orig) {
                        buf[i] = v
                        onEdit(String(buf, 0, n), 0.7)
                    }
                }
                buf[i] = orig
            }
        }
        // Double a letter: 0.9
        for (i in 0 until n) {
            word.toCharArray(buf, 0, 0, i + 1)
            buf[i + 1] = word[i]
            if (i + 1 < n) word.toCharArray(buf, i + 2, i + 1, n)
            onEdit(String(buf, 0, n + 1), 0.9)
        }
        // Insert a vowel (aeiou): 0.6
        for (i in 0..n) {
            if (i > 0) word.toCharArray(buf, 0, 0, i)
            if (i < n) word.toCharArray(buf, i + 1, i, n)
            for (v in VOWELS) {
                buf[i] = v
                onEdit(String(buf, 0, n + 1), 0.6)
            }
        }
        // Undouble a letter: 0.9
        for (i in 0 until n - 1) {
            if (word[i] == word[i + 1]) {
                if (i > 0) word.toCharArray(buf, 0, 0, i)
                word.toCharArray(buf, i, i + 1, n)
                onEdit(String(buf, 0, n - 1), 0.9)
            }
        }
        // Delete a vowel: 0.6
        for (i in 0 until n) {
            if (word[i] in VOWELS) {
                if (i > 0) word.toCharArray(buf, 0, 0, i)
                if (i + 1 < n) word.toCharArray(buf, i, i + 1, n)
                onEdit(String(buf, 0, n - 1), 0.6)
            }
        }
    }

    /** Recognize source-validated written forms without adding them to completion/edit targets. */
    private fun knownArabicForm(word: String): Boolean {
        if (knownForms.isEmpty && language.keepAsTyped.isEmpty()) return false

        fun knownStem(form: String): Boolean =
            form in language.keepAsTyped || form in knownForms ||
                ARABIC_SURFACE_PREFIXES.any { prefix ->
                    form.startsWith(prefix) && form.length - prefix.length >= 2 &&
                        (form.substring(prefix.length) in knownForms || form.substring(prefix.length) in language.keepAsTyped)
                }
        if (knownStem(word)) return true
        for (suffix in ARABIC_ENCLITICS) {
            if (word.endsWith(suffix) && word.length - suffix.length >= 2) {
                val stem = word.dropLast(suffix.length)
                if (knownStem(stem)) return true
                if (stem.endsWith('ت') && knownStem(stem.dropLast(1) + 'ة')) return true
            }
        }
        return false
    }

    /**
     * Strip-only Arabic omission recovery for 3-letter unknown words (e.g. أكب -> أكسب, شعك -> شعرك).
     * Never used for auto-correction.
     */
    fun arabicOmissionCompletions(
        word: String,
        limit: Int,
        dialect: Boolean,
    ): List<Candidate> {
        if (language.script != Script.ARABIC || limit <= 0 || word.length != 3) return emptyList()
        if (word in dialectSpellings) return emptyList()
        val normalized = normalize(word, language) ?: return emptyList()
        if (normalized.length != 3 || exact.containsKey(normalized) || looksInflected(normalized)) return emptyList()
        val found = HashMap<String, Candidate>()
        val buf = CharArray(4)
        for (i in 1..3) {
            normalized.toCharArray(buf, 0, 0, i)
            if (i < 3) normalized.toCharArray(buf, i + 1, i, 3)
            for (c in language.alphabet) {
                buf[i] = c
                val cand = String(buf, 0, 4)
                val entry = exact[cand] ?: continue
                if (entry.hidden || (!dialect && entry.isDialectOnly) || entry.frequency < 2_000L) continue
                val prev = found[entry.original]
                if (prev == null || entry.frequency > prev.score) {
                    found[entry.original] = Candidate(entry.original, entry.frequency.toDouble())
                }
            }
        }
        return found.values.sortedByDescending { it.score }.take(limit)
    }

    /** Keep lexical eligibility here; the contextual + touch engine makes the automatic-edit decision. */
    internal fun arabicReadings(
        word: String,
        dialect: Boolean,
    ): List<CorrectionReading> {
        if (language.script != Script.ARABIC) return emptyList()
        if (word.any { it in '\u064B'..'\u065F' || it == '\u0670' || it == 'ـ' }) return emptyList()
        if (word.length < 2 || word.length > 32) return emptyList()
        // Curated dialect spellings are deliberate: هلأ is "now", not a misspelt هلا.
        if (word in dialectSpellings) return emptyList()
        language.misspellings[word]?.let {
            return listOf(CorrectionReading(it, 1.0, EditTier.EXACT_CONTRACTION))
        }
        if (knownArabicForm(word)) return emptyList()
        val normalized = normalize(word, language) ?: return emptyList()
        val typedFrequency = originals[word] ?: 0L

        lazySpelling(word, normalized, typedFrequency)?.let {
            return listOf(CorrectionReading(it, 1.0, EditTier.EXACT_CONTRACTION))
        }
        // Final hamza on a seat: شيئ → شيء, بطئ → بطء.
        if (word.length >= 3 && word.last() in "ئؤ") {
            val bare = word.dropLast(1) + 'ء'
            val bareFrequency = originals[bare] ?: 0L
            if (bareFrequency >= 1000L && bareFrequency >= 3 * typedFrequency) {
                return listOf(CorrectionReading(bare, 1.0, EditTier.EXACT_CONTRACTION))
            }
        }
        if (exact.containsKey(normalized)) return emptyList()
        // Laughter and held single letters (هههههه, ممممم) are deliberate.
        if (ELONGATION.replace(normalized, "$1").length < 3) return emptyList()
        val inflected = looksInflected(normalized)

        // Tanween typed as noon: شكرن → شكرا, جدن → جدا.
        if (!inflected && word.endsWith('ن') && word.length >= 3) {
            exact[normalized.dropLast(1) + 'ا']?.let {
                if (it.frequency >= 1000L) return listOf(CorrectionReading(it.original, 1.0, EditTier.EXACT_CONTRACTION))
            }
        }

        val elongated = ELONGATION.containsMatchIn(normalized)
        val candidates =
            arabicEdits(normalized).filter { (entry, _) ->
                !midWord(normalized, entry) && (dialect || !entry.isDialectOnly)
            }
        if (candidates.isEmpty()) return emptyList()

        val out = ArrayList<CorrectionReading>(minOf(6, candidates.size))
        for ((entry, score) in candidates) {
            val weight = (score / maxOf(entry.frequency, 1L)).coerceIn(1e-6, 1.0)
            if (inflected && (weight < 0.85 || score < 2_000.0)) continue
            val legacyEligible =
                !inflected &&
                    (
                        elongated ||
                            (normalized.length >= 4 && score >= 4_000.0) ||
                            (normalized.length == 3 && weight >= 0.85 && score >= 75_000.0)
                    )
            val tier = if (legacyEligible) EditTier.ONE_EDIT_ADJACENT else EditTier.ONE_EDIT_DISTANT
            out.add(CorrectionReading(entry.original, weight, tier))
            if (out.size >= 6) break
        }
        return out
    }

    private fun arabicCorrection(word: String): String? {
        if (word.any { it in '\u064B'..'\u065F' || it == '\u0670' || it == 'ـ' }) return null
        if (word.length < 2 || word.length > 32) return null
        // Curated dialect spellings are deliberate: هلأ is "now", not a misspelt هلا.
        if (word in dialectSpellings) return null
        language.misspellings[word]?.let { return it }
        if (knownArabicForm(word)) return null
        val normalized = normalize(word, language) ?: return null
        val typedFrequency = originals[word] ?: 0L

        lazySpelling(word, normalized, typedFrequency)?.let { return it }
        // Final hamza on a seat: شيئ → شيء, بطئ → بطء.
        if (word.length >= 3 && word.last() in "ئؤ") {
            val bare = word.dropLast(1) + 'ء'
            val bareFrequency = originals[bare] ?: 0L
            if (bareFrequency >= 1000L && bareFrequency >= 3 * typedFrequency) return bare
        }
        if (exact.containsKey(normalized)) return null
        // Laughter and held single letters (هههههه, ممممم) are deliberate.
        if (ELONGATION.replace(normalized, "$1").length < 3) return null
        if (looksInflected(normalized)) return null

        // Tanween typed as noon: شكرن → شكرا, جدن → جدا.
        if (word.endsWith('ن') && word.length >= 3) {
            exact[normalized.dropLast(1) + 'ا']?.let { if (it.frequency >= 1000L) return it.original }
        }

        val candidates = arabicEdits(normalized)
        val best = candidates.firstOrNull() ?: return null
        // Two plausible different words means a guess, so leave the choice to the suggestion strip.
        val runnerUp = candidates.getOrNull(1)
        if (runnerUp != null && runnerUp.second * 3 > best.second) return null
        val elongated = ELONGATION.containsMatchIn(normalized)
        if (!elongated && (normalized.length < 4 || best.second < 4_000.0)) return null
        return if (midWord(normalized, best.first)) null else best.first.original
    }

    /**
     * The common spelling of the same word when [word] only differs by a lazily typed letter:
     * bare alef for hamza (انا → أنا), final ه for ة (مدرسه → مدرسة), ى for ي (فى → في), ئ for ء (شيئ → شيء).
     * Letters the user typed deliberately (أ إ آ, or a known word ending in ي/ه) are kept.
     */
    private fun lazySpelling(
        word: String,
        normalized: String,
        typedFrequency: Long,
        strict: Boolean = true,
    ): String? {
        val group = spellings[looseKey(normalized)] ?: return null
        val top = group.first()
        if (top.original == word || top.original.length != word.length) return null
        // Spelling-only supplements supply manual choices, not evidence for automatic normalization.
        if (strict && top.original in language.supplementalWords && top.frequency == 1L) return null
        val rival = group.firstOrNull { it !== top && it.original != word }?.frequency ?: 0L
        var ratio = if (strict) 3L else 1L
        for (i in word.indices) {
            val typed = word[i]
            val wanted = top.original[i]
            if (typed == wanted) continue
            val last = i == word.lastIndex
            when {
                typed == 'ا' && wanted in "أإآ" -> {
                    // انه could be أنه or إنه: only fill a hamza that is clearly the usual one.
                    if (top.frequency < 2 * rival) return null
                    ratio = maxOf(ratio, 2L)
                }

                last && typed == 'ى' && wanted == 'ي' -> {
                    // لدى and لدي are different valid words, just as على and علي are.
                    if (strict && typedFrequency > 0) return null
                }

                // علي and الي are real words, not misspelt على and إلى.
                last && typed == 'ي' && wanted == 'ى' -> {
                    if (typedFrequency > 0) return null
                }

                // كتابه is "his book", not a misspelt كتابة; an ال- word cannot take that pronoun.
                last && typed == 'ه' && wanted == 'ة' -> {
                    val stem = normalized.dropLast(1)
                    if (strict && typedFrequency > 0 && !word.startsWith("ال") && exact.containsKey(stem)) ratio = maxOf(ratio, 20L)
                }

                last && typed == 'ة' && wanted == 'ه' -> {
                    Unit
                }

                last && typed in "ئؤ" && wanted == 'ء' -> {
                    Unit
                }

                else -> {
                    return null
                }
            }
        }
        return if (top.frequency >= ratio * typedFrequency) top.original else null
    }

    /** Suggest-only Arabic fix for an unknown word whose correction was not certain enough to apply. */
    private fun arabicIntended(word: String): String? {
        // Attested morphology prevents replacement, not a manually pickable alternate spelling.
        // قريه can be deliberate, while قرية must remain available without applying it on space.
        if (word.length < 3 || word.length > 32 || word in language.keepAsTyped) return null
        if (word.any { it in '\u064B'..'\u065F' || it == '\u0670' || it == 'ـ' }) return null
        val normalized = normalize(word, language) ?: return null
        // مدرسه stays as typed (it can mean "his teacher") but مدرسة is offered first.
        lazySpelling(word, normalized, originals[word] ?: 0L, strict = false)?.let { return it }
        if (exact.containsKey(normalized) || looksInflected(normalized)) return null
        val best = arabicEdits(normalized).firstOrNull() ?: return null

        return if (best.second >= 500.0) best.first.original else null
    }

    /** Known words one keyboard slip away from [normalized], best first, scored by frequency * edit weight. */
    private fun arabicEdits(normalized: String): List<Pair<Entry, Double>> {
        if (normalized.length < 3) return emptyList()
        val scores = HashMap<String, Pair<Entry, Double>>()

        fun consider(
            cand: String,
            weight: Double,
        ) {
            if (cand.length < 2 || cand == normalized) return
            val entry = exact[cand] ?: return
            if (entry.hidden) return
            val score = entry.frequency * weight
            val old = scores[entry.normalized]
            if (old == null || score > old.second) scores[entry.normalized] = entry to score
        }

        val n = normalized.length
        // Held keys: حلوووو → حلو, تماام → تمام.
        if (ELONGATION.containsMatchIn(normalized)) {
            consider(ELONGATION.replace(normalized, "$1"), 1.0)
            consider(ELONGATION.replace(normalized, "$1$1"), 0.8)
        }
        for (i in 0 until n - 1) {
            consider(normalized.substring(0, i) + normalized[i + 1] + normalized[i] + normalized.substring(i + 2), 1.0)
            if (normalized[i] == normalized[i + 1]) consider(normalized.removeRange(i, i + 1), 0.9)
        }
        for (i in 0 until n) {
            val orig = normalized[i]
            // A final ة/ت swap is usually a different word (noun vs verb), not a slip.
            val last = i == n - 1
            for (c in language.alphabet) {
                if (c != orig && language.adjacent(orig, c) && !isDialectSensitive(orig, c) && !(last && orig in "ةت" && c in "ةت")) {
                    consider(normalized.substring(0, i) + c + normalized.substring(i + 1), 0.85)
                }
            }
            // A stray neighbouring key pressed with the intended one.
            val stray = (i > 0 && language.adjacent(normalized[i - 1], orig)) || (i + 1 < n && language.adjacent(normalized[i + 1], orig))
            if (stray && n >= 4) consider(normalized.removeRange(i, i + 1), 0.6)
        }
        // A missed letter inside a longer word: حبيي → حبيبي.
        if (n >= 4) {
            for (i in 1 until n) {
                for (c in language.alphabet) consider(normalized.substring(0, i) + c + normalized.substring(i), 0.5)
            }
        }
        return scores.values.sortedByDescending { it.second }
    }

    /**
     * A valid but unlisted form of a known word: clitics (وبسيارته), conjugations (تقبض beside يقبض)
     * or inflection suffixes (ضروريا beside ضروري). Most Arabic words are such forms, so they stay as typed.
     */
    private fun looksInflected(normalized: String): Boolean {
        if (isCliticDecomposable(normalized)) return true
        // Levantine demonstrative clitic هال- + noun: هالقمر, بهالسهوله, لهالدرجه.
        for (prefix in LEVANTINE_DEMONSTRATIVE_PREFIXES) {
            if (normalized.startsWith(prefix) && normalized.length - prefix.length >= 2) {
                val stem = normalized.substring(prefix.length)
                if (exact.containsKey("ال$stem") || exact.containsKey(stem)) return true
            }
        }
        // Colloquial negation wraps a known form: مافيش / مابديش retain the final ش.
        if (normalized.startsWith("ما") && normalized.endsWith('ش') && normalized.length >= 5) {
            val withoutSuffix = normalized.dropLast(1)
            if (exact.containsKey(withoutSuffix) || exact.containsKey(withoutSuffix.drop(2))) return true
        }
        val verb = if (normalized.startsWith('س') && normalized.length >= 4) normalized.drop(1) else normalized
        if (verb.length >= 3 && verb[0] in VERB_PREFIXES) {
            val rest = verb.substring(1)
            if (VERB_PREFIXES.any { it != verb[0] && exact.containsKey(it + rest) }) return true
        }
        for (suffix in ARABIC_SUFFIXES) {
            if (normalized.length - suffix.length >= 2 && normalized.endsWith(suffix)) {
                val stem = normalized.dropLast(suffix.length)
                if (exact.containsKey(stem) || exact.containsKey(stem + 'ة')) return true
                if (stem.endsWith('ت') && exact.containsKey(stem.dropLast(1) + 'ة')) return true
            }
        }
        return false
    }

    private fun isCliticDecomposable(normalizedWord: String): Boolean {
        // Contracted prepositions retain the article: عالبيت / للبيت both contain البيت.
        // Share the same mapping as completion so a suggested clitic form is not stripped on space.
        for ((prefix, replacement) in ARABIC_CLITIC_PREFIXES) {
            if (normalizedWord.startsWith(prefix) && normalizedWord.length - prefix.length >= 2) {
                if (exact.containsKey(replacement + normalizedWord.substring(prefix.length))) return true
            }
        }
        // Enclitic only; a doubled final ي/و (حبيي) is a slip, not a pronoun.
        for (e in ARABIC_ENCLITICS) {
            if (normalizedWord.endsWith(e) && normalizedWord.length - e.length >= 2) {
                val stem = normalizedWord.substring(0, normalizedWord.length - e.length)
                if (e.length == 1 && e[0] in "يو" && stem.last() == e[0]) continue
                if (exact.containsKey(stem)) return true
                if (stem.endsWith('ت') && exact.containsKey(stem.dropLast(1) + 'ة')) return true
            }
        }

        // Proclitic only
        for (p in ARABIC_PROCLITICS) {
            if (normalizedWord.startsWith(p) && normalizedWord.length - p.length >= 2) {
                val stem = normalizedWord.substring(p.length)
                if (exact.containsKey(stem)) return true
            }
        }

        // Proclitic + enclitic
        for (p in ARABIC_PROCLITICS) {
            if (normalizedWord.startsWith(p)) {
                val rem = normalizedWord.substring(p.length)
                for (e in ARABIC_ENCLITICS) {
                    if (rem.endsWith(e) && rem.length - e.length >= 2) {
                        val stem = rem.substring(0, rem.length - e.length)
                        if (exact.containsKey(stem)) return true
                        if (stem.endsWith('ت') && exact.containsKey(stem.dropLast(1) + 'ة')) return true
                    }
                }
            }
        }

        return false
    }

    companion object {
        private const val MAX_PREFIX_SCAN = 400
        private const val MAX_DISTANCE = 2
        private const val PHONETIC_MIN_FREQ = 500L

        /**
         * Compact, data-independent English phonetic consonant skeleton (Metaphone-inspired).
         * Collapses doubled letters, normalizes ph->f, c/k/q->k (soft c->s), sh/ti/ci/si->X,
         * silent leading kn/wr/gn/ps, and drops non-initial vowels.
         */
        internal fun phoneticKey(word: String): String {
            val n = word.length
            if (n == 0) return ""
            val sb = StringBuilder(n)
            var i = 0
            // Silent leading clusters
            if (n >= 2) {
                when {
                    (word[0] == 'k' && word[1] == 'n') ||
                        (word[0] == 'g' && word[1] == 'n') ||
                        (word[0] == 'p' && (word[1] == 's' || word[1] == 'n')) ||
                        (word[0] == 'w' && word[1] == 'r') -> i = 1
                }
            }
            var lastOut = '\u0000'

            fun emit(c: Char) {
                if (c != lastOut) {
                    sb.append(c)
                    lastOut = c
                }
            }
            while (i < n) {
                val c = word[i]
                val next = if (i + 1 < n) word[i + 1] else '\u0000'
                val next2 = if (i + 2 < n) word[i + 2] else '\u0000'
                when (c) {
                    'a', 'e', 'i', 'o', 'u' -> {
                        if (i == 0) emit('A')
                        i++
                    }

                    'y' -> {
                        if (i == 0) emit('Y')
                        i++
                    }

                    'h' -> {
                        if (i == 0) emit('H')
                        i++
                    }

                    'p' -> {
                        if (next == 'h') {
                            emit('F')
                            i += 2
                        } else {
                            emit('P')
                            i++
                        }
                    }

                    'f' -> {
                        emit('F')
                        i++
                    }

                    'c' -> {
                        when {
                            next == 'h' -> {
                                emit('X')
                                i += 2
                            }

                            next == 'i' && (next2 == 'a' || next2 == 'o' || next2 == 'e') -> {
                                emit('X')
                                i += 2
                            }

                            next == 'e' || next == 'i' || next == 'y' -> {
                                emit('S')
                                i++
                            }

                            next == 'k' -> {
                                emit('K')
                                i += 2
                            }

                            else -> {
                                emit('K')
                                i++
                            }
                        }
                    }

                    'k', 'q' -> {
                        emit('K')
                        i++
                    }

                    's' -> {
                        when {
                            next == 'h' -> {
                                emit('X')
                                i += 2
                            }

                            next == 'i' && (next2 == 'o' || next2 == 'a') -> {
                                emit('X')
                                i += 2
                            }

                            next == 'c' && (next2 == 'e' || next2 == 'i' || next2 == 'y') -> {
                                emit('S')
                                i += 2
                            }

                            else -> {
                                emit('S')
                                i++
                            }
                        }
                    }

                    't' -> {
                        when {
                            next == 'h' -> {
                                emit('0')
                                i += 2
                            }

                            next == 'i' && (next2 == 'o' || next2 == 'a') -> {
                                emit('X')
                                i += 2
                            }

                            else -> {
                                emit('T')
                                i++
                            }
                        }
                    }

                    'g' -> {
                        when {
                            next == 'h' -> {
                                // gh after vowel is usually silent (though/night), else g/f
                                if (i == 0) emit('G')
                                i += 2
                            }

                            next == 'e' || next == 'i' || next == 'y' -> {
                                emit('J')
                                i++
                            }

                            else -> {
                                emit('G')
                                i++
                            }
                        }
                    }

                    'j' -> {
                        emit('J')
                        i++
                    }

                    'z' -> {
                        emit('S')
                        i++
                    }

                    'x' -> {
                        emit('K')
                        emit('S')
                        i++
                    }

                    'w' -> {
                        if (next == 'h') {
                            emit('W')
                            i += 2
                        } else if (i == 0 || next in "aeiouy") {
                            emit('W')
                            i++
                        } else {
                            i++
                        }
                    }

                    else -> {
                        if (c in 'a'..'z') emit(c.uppercaseChar())
                        i++
                    }
                }
            }
            return sb.toString()
        }

        private const val SPLIT_MIN_HALF = 3000L
        private const val SPLIT_MIN_SHORT = 100_000L
        private const val SPLIT_MIN_SINGLE = 1_000_000L
        private const val SPLIT_WHOLE_RATIO = 50L
        private const val PREFIX_OVERRIDE_MIN_FREQ = 100_000L
        private const val PREFIX_OVERRIDE_RATIO = 120.0
        private const val PLURAL_OVERRIDE_MIN_FREQ = 200_000L
        private const val PLURAL_OVERRIDE_RATIO = 250L
        private const val INTERIOR_OMISSION_MIN_FREQ = 100_000L
        private const val INTERIOR_OMISSION_WEIGHT = 0.25
        private const val COMPETING_ALT_OVERRIDE_MIN_FREQ = 100_000L
        private const val COMPETING_ALT_RATIO = 100.0
        private const val LIKELY_TYPO_TARGET_MIN_FREQ = 50_000L
        private const val NEXT_LETTER_MIN_MASS = 1_000L
        private const val RARE_REAL_WORD_MAX_FREQ = 1_500L
        private const val RARE_REAL_WORD_TARGET_MIN_FREQ = 50_000L
        private const val RARE_REAL_WORD_RATIO = 200L
        private const val RARE_TWO_LETTER_MAX_FREQ = 4_000L
        private const val RARE_TWO_LETTER_TARGET_MIN_FREQ = 500_000L
        private const val RARE_TWO_LETTER_RATIO = 500L
        private val VOWELS = setOf('a', 'e', 'i', 'o', 'u')
        private val VOWELS_Y = setOf('a', 'e', 'i', 'o', 'u', 'y')

        private val ARABIC_PROCLITICS =
            listOf(
                "وال",
                "بال",
                "فال",
                "كال",
                "لل",
                "ال",
                "و",
                "ف",
                "ب",
                "ل",
                "ك",
            )

        private val ARABIC_SURFACE_PREFIXES = ARABIC_PROCLITICS + listOf("وعال", "فعال", "عال", "وع", "فع", "ع")

        private val ARABIC_ENCLITICS =
            listOf(
                "هما",
                "كما",
                "لي",
                "لك",
                "كم",
                "كن",
                "هم",
                "هن",
                "نا",
                "ني",
                "ها",
                "ه",
                "ك",
                "ي",
                "و",
            )

        /** Levantine demonstrative clitic prefixes (هالـ = هذا الـ). */
        private val LEVANTINE_DEMONSTRATIVE_PREFIXES = listOf("وهال", "فهال", "بهال", "لهال", "هال")

        /** Clitic prefix as typed, and what the bare word starts with in its place. */
        private val ARABIC_CLITIC_PREFIXES =
            listOf(
                "وعال" to "ال",
                "فعال" to "ال",
                "عال" to "ال",
                "وع" to "",
                "فع" to "",
                "ع" to "",
                "ولل" to "ال",
                "فلل" to "ال",
                "لل" to "ال",
                "وب" to "",
                "ول" to "",
                "فب" to "",
                "فل" to "",
                "و" to "",
                "ف" to "",
                "ب" to "",
                "ل" to "",
                "ك" to "",
            )

        /** The same letter held three or more times. */
        private val ELONGATION = Regex("(.)\\1{2,}")

        /** Imperfect-verb person prefixes: يقبض / تقبض / نقبض / اقبض are one verb. */
        private const val VERB_PREFIXES = "يتنا"

        private val ARABIC_SUFFIXES = listOf("ات", "ون", "ين", "ان", "تان", "تين", "ا", "ة")

        private fun isDialectSensitive(
            a: Char,
            b: Char,
        ): Boolean =
            (a == 'ض' && b == 'ظ') || (a == 'ظ' && b == 'ض') ||
                (a == 'ذ' && b == 'ز') || (a == 'ز' && b == 'ذ') ||
                (a == 'ث' && b == 'س') || (a == 'س' && b == 'ث') ||
                (a == 'ت' && b == 'ط') || (a == 'ط' && b == 'ت') ||
                (a == 'ق' && b == 'ء') || (a == 'ء' && b == 'ق')

        private fun looseKey(normalized: String) = if (normalized.endsWith('ة')) normalized.dropLast(1) + 'ه' else normalized

        fun displayWord(
            word: String,
            prefix: String,
            language: Language,
            shifted: Boolean,
            capsLocked: Boolean,
        ): String =
            when {
                !language.cased -> word
                prefix.isEmpty() && capsLocked -> word.uppercase(Locale.ROOT)
                prefix.isEmpty() && shifted -> word.replaceFirstChar { it.uppercaseChar() }
                capsLocked && prefix.isNotEmpty() && prefix.all { !it.isLetter() || it.isUpperCase() } -> word.uppercase(Locale.ROOT)
                prefix.length > 1 && prefix.all { !it.isLetter() || it.isUpperCase() } -> word.uppercase(Locale.ROOT)
                prefix.firstOrNull()?.isUpperCase() == true -> word.replaceFirstChar { it.uppercaseChar() }
                else -> word
            }

        @JvmStatic
        @JvmOverloads
        @Throws(java.io.IOException::class)
        fun read(
            reader: Reader,
            language: Language,
            dialect: Map<String, Long> = emptyMap(),
            knownForms: KnownWordForms = KnownWordForms.EMPTY,
        ): WordDictionary {
            val assetEntries =
                reader
                    .buffered()
                    .useLines { lines ->
                        lines
                            .mapNotNull { line ->
                                val tab = line.indexOf('\t')
                                if (tab <= 0) return@mapNotNull null
                                val original = line.substring(0, tab)
                                val frequency = line.substring(tab + 1).trim().toLongOrNull() ?: return@mapNotNull null
                                val normalized = normalize(original, language) ?: return@mapNotNull null
                                if (normalized.isEmpty()) {
                                    null
                                } else {
                                    Entry(normalized, original, frequency, hidden = original in language.misspellings)
                                }
                            }.toList()
                    }

            return assemble(assetEntries, language, dialect, knownForms)
        }

        /** Pre-normalized source entries. Missing binaries use read(); malformed binaries never do. */
        @JvmStatic
        @JvmOverloads
        @Throws(java.io.IOException::class)
        fun readBinary(
            input: java.io.InputStream,
            language: Language,
            dialect: Map<String, Long> = emptyMap(),
            knownForms: KnownWordForms = KnownWordForms.EMPTY,
        ): WordDictionary {
            try {
                val prepared = HashMap<String, List<String>>()
                val entries =
                    java.io.DataInputStream(input.buffered(64 * 1024)).use { stream ->
                        if (stream.readInt() != 0x4d425732) throw java.io.IOException("Invalid word table magic")
                        val size = stream.readInt()
                        if (size !in 1..1_000_000) throw java.io.IOException("Invalid word table size")

                        fun text(): String {
                            val length = stream.readInt()
                            if (length !in 0..4096) throw java.io.IOException("Invalid word table string")
                            val bytes = ByteArray(length)
                            stream.readFully(bytes)
                            return String(bytes, Charsets.UTF_8)
                        }
                        val entries =
                            List(size) {
                                val original = text()
                                val normalized = text().ifEmpty { original }
                                Entry(normalized, original, stream.readLong(), hidden = original in language.misspellings)
                            }
                        if (language.script == Script.LATIN &&
                            (1 until entries.size).any { entries[it - 1].normalized > entries[it].normalized }
                        ) {
                            throw java.io.IOException("Unsorted word table")
                        }
                        val prefixCount = stream.readInt()
                        if (prefixCount !in 0..1_000_000) throw java.io.IOException("Invalid prefix count")
                        repeat(prefixCount) {
                            val prefix = text()
                            val count = stream.readInt()
                            if (count !in 1..8) throw java.io.IOException("Invalid prefix size")
                            prepared[prefix] = List(count) { entries[stream.readInt()].normalized }
                        }
                        if (stream.read() != -1) throw java.io.IOException("Trailing word table bytes")
                        entries
                    }
                return assemble(entries, language, dialect, knownForms, sorted = language.script == Script.LATIN, prepared = prepared)
            } catch (error: RuntimeException) {
                throw java.io.IOException("Malformed word table", error)
            }
        }

        private fun assemble(
            assetEntries: List<Entry>,
            language: Language,
            dialect: Map<String, Long>,
            knownForms: KnownWordForms,
            sorted: Boolean = false,
            prepared: Map<String, List<String>>? = null,
        ): WordDictionary {
            var phase = android.os.SystemClock.elapsedRealtime()

            fun measured(name: String) {
                val now = android.os.SystemClock.elapsedRealtime()
                android.util.Log.i("mboard.startup", "dictionary ${language.code} $name duration=${now - phase}ms")
                phase = now
            }
            val supplementalEntries =
                language.supplementalWords.filterNot { original -> assetEntries.any { it.original == original } }.mapNotNull { original ->
                    val normalized = normalize(original, language) ?: return@mapNotNull null
                    if (normalized.isEmpty()) null else Entry(normalized, original, 1L)
                }
            val fileEntries = assetEntries + supplementalEntries

            measured("supplemental")
            // Every listed surface spelling, since normalizing merges انا into أنا and علي into على.
            val originals = HashMap<String, Long>(fileEntries.size * 2)
            val spellings = HashMap<String, MutableList<Spelling>>()
            if (language.script == Script.ARABIC) {
                for (entry in fileEntries) {
                    if ('ـ' in entry.original || entry.original in language.misspellings) continue
                    originals.merge(entry.original, entry.frequency, ::maxOf)
                    spellings.getOrPut(looseKey(entry.normalized)) { ArrayList() } += Spelling(entry.original, entry.frequency)
                }
                spellings.values.forEach { group -> group.sortByDescending { it.frequency } }
            } else if (language.foldDiacritics) {
                for (entry in fileEntries) {
                    if (entry.hidden || entry.original in language.misspellings) continue
                    val surface = entry.original.lowercase(Locale.ROOT)
                    originals.merge(surface, entry.frequency, ::maxOf)
                    val group = spellings.getOrPut(entry.normalized) { ArrayList() }
                    val existing = group.indexOfFirst { it.original == surface }
                    if (existing >= 0) {
                        if (entry.frequency > group[existing].frequency) group[existing] = Spelling(surface, entry.frequency)
                    } else {
                        group += Spelling(surface, entry.frequency)
                    }
                }
                spellings.values.forEach { group -> group.sortByDescending { it.frequency } }
            }

            val mergedMap = HashMap<String, Entry>(fileEntries.size + dialect.size)
            for (entry in fileEntries) {
                val existing = mergedMap[entry.normalized]
                if (existing == null || entry.frequency > existing.frequency) {
                    mergedMap[entry.normalized] = entry
                }
            }

            for ((orig, freq) in dialect) {
                val normalized = normalize(orig, language) ?: continue
                if (normalized.isEmpty()) continue
                val existing = mergedMap[normalized]
                if (existing != null) {
                    if (freq > existing.frequency) {
                        mergedMap[normalized] = Entry(normalized, existing.original, freq, isDialectOnly = false)
                    }
                } else {
                    mergedMap[normalized] = Entry(normalized, orig, freq, isDialectOnly = true)
                }
            }

            measured("merge")
            val entries =
                if (sorted && dialect.isEmpty()) {
                    val ordered = ArrayList<Entry>(mergedMap.size)
                    var previous: String? = null
                    for (entry in assetEntries) {
                        if (entry.normalized != previous) ordered.add(mergedMap.getValue(entry.normalized))
                        previous = entry.normalized
                    }
                    for (entry in supplementalEntries) {
                        val index = ordered.binarySearchBy(entry.normalized) { it.normalized }
                        if (index < 0) ordered.add(-index - 1, mergedMap.getValue(entry.normalized))
                    }
                    ordered
                } else {
                    mergedMap.values.sortedWith(compareBy<Entry> { it.normalized }.thenByDescending { it.frequency })
                }

            measured("sort")
            val dialectAliases = HashMap<String, MutableList<Spelling>>()
            if (dialect.isNotEmpty()) {
                for ((orig, freq) in dialect) {
                    if (freq <= 0L || orig in language.misspellings) continue
                    val normalized = normalize(orig, language) ?: continue
                    if (normalized.isEmpty()) continue
                    val canonical = mergedMap[normalized] ?: continue
                    if (canonical.hidden) continue
                    if (orig != canonical.original) {
                        dialectAliases.getOrPut(normalized) { ArrayList() } += Spelling(orig, freq)
                    }
                }
                dialectAliases.values.forEach { group -> group.sortByDescending { it.frequency } }
            }

            val short = HashMap<String, MutableList<Entry>>()
            val exact = HashMap<String, Entry>(entries.size * 2)
            val usePrepared = prepared != null && dialect.isEmpty() && language.misspellings.isEmpty()
            if (usePrepared) {
                for ((prefix, words) in prepared!!) {
                    short[prefix] = words.mapTo(ArrayList()) { mergedMap.getValue(it) }
                }
                // Supplemental entries can be new words or spelling aliases. Include their canonical
                // entries and preserve normalized-word tie order, exactly like the ordinary loop.
                for (entry in supplementalEntries) {
                    val canonical = mergedMap.getValue(entry.normalized)
                    for (length in 1..minOf(3, canonical.normalized.length)) {
                        val prefix = canonical.normalized.substring(0, length)
                        val best = short.getOrPut(prefix) { ArrayList() }
                        if (best.none { it.normalized == canonical.normalized }) best.add(canonical)
                        best.sortWith(compareByDescending<Entry> { it.frequency }.thenBy { it.normalized })
                        if (best.size > 8) best.removeAt(8)
                    }
                }
            }

            entries.forEach { entry ->
                if (!usePrepared && !entry.hidden) {
                    for (length in 1..minOf(3, entry.normalized.length)) {
                        val key = entry.normalized.substring(0, length)
                        insertBestEntry(short.getOrPut(key) { ArrayList() }, entry, limit = 8)
                    }
                }
                exact[entry.normalized] = entry
                if (language.script == Script.LATIN && !language.foldDiacritics) {
                    originals.merge(entry.original, entry.frequency, ::maxOf)
                }
            }

            val common = ArrayList<Entry>(3)
            entries.forEach { entry ->
                if (!entry.isDialectOnly) {
                    insertBestEntry(common, entry, limit = 3)
                }
            }

            measured("indexes")
            return WordDictionary(
                entries = entries,
                shortPrefixes = short,
                language = language,
                commonWords = common.map { it.original },
                exact = exact,
                spellings = spellings,
                originals = originals,
                dialectSpellings = if (language.script == Script.ARABIC) dialect.keys else emptySet(),
                dialectAliases = dialectAliases,
                knownForms = knownForms,
            )
        }

        // Change together with compileWords.normalizeWord in app/build.gradle.kts.
        private const val LATIN_DIACRITICS = "áéíóúü"

        private fun normalize(
            value: String,
            language: Language,
        ): String? {
            if (language.script == Script.LATIN) {
                val lower = value.lowercase(Locale.ROOT)
                val letters = language.alphabet
                val result =
                    if (!language.foldDiacritics) {
                        lower
                    } else {
                        buildString(lower.length) {
                            lower.forEach { ch ->
                                append(
                                    when (ch) {
                                        'á' -> 'a'
                                        'é' -> 'e'
                                        'í' -> 'i'
                                        'ó' -> 'o'
                                        'ú', 'ü' -> 'u'
                                        else -> ch
                                    },
                                )
                            }
                        }
                    }
                return if (result.isNotEmpty() && result.first() in letters && result.last() in letters &&
                    result.all { it in letters || (!language.foldDiacritics && it == '\'') }
                ) {
                    result
                } else {
                    null
                }
            }
            val result =
                buildString(value.length) {
                    value.forEach { char ->
                        when (char) {
                            'أ', 'إ', 'آ', 'ٱ' -> {
                                append('ا')
                            }

                            'ى' -> {
                                append('ي')
                            }

                            'ـ' -> {
                                Unit
                            }

                            in '\u064B'..'\u065F', '\u0670', in '\u06D6'..'\u06ED' -> {
                                Unit
                            }

                            else -> {
                                if (!char.isLetter() || Character.UnicodeScript.of(char.code) != Character.UnicodeScript.ARABIC) return null
                                append(char)
                            }
                        }
                    }
                }
            return if (result.isNotEmpty() &&
                result.all { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.ARABIC }
            ) {
                result
            } else {
                null
            }
        }

        private fun insertBestEntry(
            best: MutableList<Entry>,
            entry: Entry,
            limit: Int,
        ) {
            // Equal-frequency entries append after existing ties, then fall outside the limit.
            if (best.size == limit && best.last().frequency >= entry.frequency) return
            val position = best.indexOfFirst { it.frequency < entry.frequency }
            if (position < 0) best.add(entry) else best.add(position, entry)
            if (best.size > limit) best.removeAt(limit)
        }

        private fun insertBestCandidate(
            best: MutableList<Candidate>,
            candidate: Candidate,
            limit: Int,
            preferNewOnTie: Boolean = false,
        ) {
            val position =
                if (preferNewOnTie) {
                    best.indexOfFirst { it.score <= candidate.score }
                } else {
                    best.indexOfFirst { it.score < candidate.score }
                }
            if (position < 0) best.add(candidate) else best.add(position, candidate)
            if (best.size > limit) best.removeAt(limit)
        }
    }
}
