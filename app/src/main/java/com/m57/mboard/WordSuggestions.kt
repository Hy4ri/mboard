package com.m57.mboard

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.ln

/** Read-only bundled word completion dictionaries. User input is never persisted. */
class WordSuggestions(
    context: Context,
) {
    enum class State { UNLOADED, LOADING, READY, FAILED, CLOSED }

    private class Model(
        val dictionary: WordDictionary,
        val next: Map<String, Row>,
        val context: Map<String, Row>,
        val dialectNext: Map<String, Row>,
        val misspellRules: EnglishMisspellRules,
        val neural: NeuralReranker?,
        val dialectNeural: NeuralReranker?,
    )

    /** One table row: how often [total] the context was followed by anything, and its best followers. */
    private class Row(
        val total: Long,
        val words: Array<String>,
        val keys: Array<String>,
        val counts: LongArray,
    ) {
        val listed = counts.sum()

        fun count(key: String): Long {
            for (i in keys.indices) if (keys[i] == key) return counts[i]
            return 0L
        }
    }

    private val assets = context.applicationContext.assets
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    @Volatile private var closed = false

    private val models = java.util.concurrent.ConcurrentHashMap<String, Model>()
    private val states = HashMap<String, State>()
    private val callbacks = HashMap<String, ArrayList<() -> Unit>>()

    /** Arabic lexicon (with Jordanian words) for Arabizi lookups; the loaded Arabic model's dictionary when present, else read separately. */
    @Volatile private var arabiziLexicon: WordDictionary? = null

    @Volatile private var arabiziAllowlist: Set<String> = emptySet()
    private var arabiziLoading = false

    fun arabiziReady() = arabiziLexicon != null

    fun isArabiziListed(word: String) = word.lowercase(Locale.ROOT) in arabiziAllowlist

    /** Load the Arabic lexicon for [arabizi]; a no-op once loaded. Never blocks the caller. */
    fun loadArabizi(onReady: () -> Unit) {
        synchronized(lock) {
            if (closed || arabiziLoading || arabiziLexicon != null) return
            arabiziLoading = true
            executor.execute {
                try {
                    val allowlist =
                        assets.open("arabizi_allowlist.txt").bufferedReader().use { reader ->
                            reader
                                .lineSequence()
                                .map { it.substringBefore('#').trim().lowercase(Locale.ROOT) }
                                .filter { it.isNotEmpty() }
                                .toSet()
                        }
                    val arabic = Languages.ARABIC
                    // Arabizi only calls exactEntry, which ignores known forms, so a loaded Arabic model's
                    // dictionary answers identically and a second full load is skipped.
                    val lexicon =
                        models[arabic.code]?.dictionary ?: run {
                            val dialect = arabic.dialect?.let { readDialectVocabulary(it.wordsAsset) }.orEmpty()
                            readDictionary(arabic, dialect, KnownWordForms.EMPTY)
                        }
                    synchronized(lock) {
                        if (closed) return@execute
                        arabiziAllowlist = allowlist
                        arabiziLexicon = lexicon
                    }
                    mainHandler.post { if (!closed) onReady() }
                } catch (_: IOException) {
                    synchronized(lock) { arabiziLoading = false }
                }
            }
        }
    }

    /**
     * Arabic-script readings of a Franco word such as 7abibi or shu, best first (at most [limit]). A digit
     * (2 3 5 6 7 8 9) mixed with letters is enough; otherwise [typed] must be explicitly allowlisted and match a
     * frequent Arabic word. Candidates are only offered, never applied automatically.
     */
    fun arabizi(
        typed: String,
        language: Language,
        limit: Int,
    ): List<String> {
        if (closed || !language.arabiziEnabled) return emptyList()
        val lexicon = arabiziLexicon ?: return emptyList()
        val withDigit = Arabizi.eligible(typed, anyLetters = false)
        // No broad transliteration fallback: ordinary English typos must keep all their alternatives.
        if (!withDigit && (!isArabiziListed(typed) || !Arabizi.eligible(typed, anyLetters = true))) return emptyList()
        val found = LinkedHashMap<String, Double>()
        for (skeleton in Arabizi.skeletons(typed)) {
            val entry = lexicon.exactEntry(skeleton) ?: continue
            if (entry.score > (found[entry.word] ?: 0.0)) found[entry.word] = entry.score
        }
        val minimum = if (withDigit) 1.0 else ARABIZI_STRONG
        return found.entries
            .filter { it.value >= minimum }
            .sortedByDescending { it.value }
            .take(limit)
            .map { it.key }
    }

    private fun model(language: Language): Model? = models[language.code]

    fun state(language: Language): State =
        synchronized(lock) {
            if (closed) State.CLOSED else states[language.code] ?: State.UNLOADED
        }

    fun load(
        language: Language,
        onReady: () -> Unit,
    ) {
        synchronized(lock) {
            if (closed) return
            if (model(language) != null) {
                mainHandler.post { if (!closed) onReady() }
                return
            }
            val waiting = callbacks.getOrPut(language.code) { ArrayList() }
            waiting.add(onReady)
            if (states[language.code] == State.LOADING) return
            states[language.code] = State.LOADING
            executor.execute {
                val engineLoadStart = SystemClock.elapsedRealtime()
                try {
                    val dialect =
                        language.dialect
                            ?.let {
                                val assetName = it.wordsAsset
                                Log.i("mboard.startup", "asset load start: $assetName")
                                val start = SystemClock.elapsedRealtime()
                                val map = readDialectVocabulary(assetName)
                                val duration = SystemClock.elapsedRealtime() - start
                                Log.i("mboard.startup", "asset load end: $assetName duration=${duration}ms entries=${map.size}")
                                map
                            }.orEmpty()

                    val knownForms =
                        language.knownFormsAsset?.let { name ->
                            Log.i("mboard.startup", "asset load start: $name")
                            val start = SystemClock.elapsedRealtime()
                            val kf = assets.open(name).bufferedReader().use { KnownWordForms.read(it) }
                            val duration = SystemClock.elapsedRealtime() - start
                            Log.i("mboard.startup", "asset load end: $name duration=${duration}ms")
                            kf
                        } ?: KnownWordForms.EMPTY

                    val dictStart = SystemClock.elapsedRealtime()
                    Log.i("mboard.startup", "asset load start: ${language.wordsAsset}")
                    val dictionary = readDictionary(language, dialect, knownForms)
                    val dictDuration = SystemClock.elapsedRealtime() - dictStart
                    Log.i(
                        "mboard.startup",
                        "asset load end: ${language.wordsAsset} duration=${dictDuration}ms entries=${dictionary.size}",
                    )
                    if (dictionary.size == 0) throw IOException("No usable bundled word entries")

                    val next = readLoggedTable(language.nextAsset)
                    val contextTable = readLoggedTable(language.contextAsset)
                    val dialectNext = language.dialect?.let { readLoggedTable(it.nextAsset) }.orEmpty()

                    val misspellRules =
                        language.misspellRulesAsset?.let { name ->
                            Log.i("mboard.startup", "asset load start: $name")
                            val start = SystemClock.elapsedRealtime()
                            val rules = assets.open(name).bufferedReader().use { EnglishMisspellRules.read(it) }
                            val duration = SystemClock.elapsedRealtime() - start
                            Log.i("mboard.startup", "asset load end: $name duration=${duration}ms")
                            rules
                        } ?: EnglishMisspellRules.EMPTY
                    val neural = if (NeuralReranker.enabled) loadReranker("rerank_${language.code}.bin") else null
                    val dialectNeural =
                        if (NeuralReranker.enabled &&
                            language.dialect != null
                        ) {
                            loadReranker("rerank_jo.bin")
                        } else {
                            null
                        }
                    val model = Model(dictionary, next, contextTable, dialectNext, misspellRules, neural, dialectNeural)

                    val readyCallbacks =
                        synchronized(lock) {
                            if (closed) return@execute
                            models[language.code] = model
                            states[language.code] = State.READY
                            waiting.toList().also { waiting.clear() }
                        }
                    val totalDuration = SystemClock.elapsedRealtime() - engineLoadStart
                    Log.i("mboard.startup", "engine ready: language=${language.code} duration=${totalDuration}ms")
                    mainHandler.post { if (!closed) readyCallbacks.forEach { it() } }
                } catch (_: IOException) {
                    val failedCallbacks =
                        synchronized(lock) {
                            if (closed) return@execute
                            states[language.code] = State.FAILED
                            waiting.toList().also { waiting.clear() }
                        }
                    mainHandler.post { if (!closed) failedCallbacks.forEach { it() } }
                }
            }
        }
    }

    private fun readDictionary(
        language: Language,
        dialect: Map<String, Long>,
        knownForms: KnownWordForms,
    ): WordDictionary {
        val binary =
            try {
                assets.open("${language.wordsAsset}.bin")
            } catch (_: IOException) {
                null
            }
        return if (binary != null) {
            WordDictionary.readBinary(binary, language, dialect, knownForms)
        } else {
            assets.open(language.wordsAsset).bufferedReader().use { WordDictionary.read(it, language, dialect, knownForms) }
        }
    }

    private fun readDialectVocabulary(name: String): Map<String, Long> =
        try {
            assets
                .open(name)
                .bufferedReader()
                .use { reader ->
                    reader
                        .lineSequence()
                        .mapNotNull { line ->
                            val parts = line.split('\t')
                            if (parts.size != 2) return@mapNotNull null
                            val word = parts[0].trim()
                            val tier = parts[1].trim()
                            val freq =
                                when (tier) {
                                    "1" -> 60_000L
                                    "2" -> 15_000L
                                    "3" -> 4_000L
                                    else -> return@mapNotNull null
                                }
                            if (word.isEmpty()) null else word to freq
                        }.toMap()
                }
        } catch (_: IOException) {
            emptyMap()
        }

    private fun readLoggedTable(name: String): Map<String, Row> {
        Log.i("mboard.startup", "asset load start: $name")
        val start = SystemClock.elapsedRealtime()
        val table = readTable(name)
        val duration = SystemClock.elapsedRealtime() - start
        Log.i("mboard.startup", "asset load end: $name duration=${duration}ms entries=${table.size}")
        return table
    }

    /** Build-generated string pool and indexed rows; no runtime normalization or text splitting. */
    private fun readBinaryTable(name: String): Map<String, Row>? {
        val input =
            try {
                assets.open("$name.bin")
            } catch (_: IOException) {
                return null
            }
        return java.io.DataInputStream(input.buffered(64 * 1024)).use { stream ->
            if (stream.readInt() != 0x4d425431) throw IOException("Invalid bundled table: $name")
            val strings =
                Array(stream.readInt()) {
                    val bytes = ByteArray(stream.readInt())
                    stream.readFully(bytes)
                    String(bytes, Charsets.UTF_8)
                }
            val size = stream.readInt()
            val rows = HashMap<String, Row>(size * 4 / 3 + 1)
            repeat(size) {
                val key = strings[stream.readInt()]
                val total = stream.readLong()
                val count = stream.readInt()
                val words = arrayOfNulls<String>(count)
                val keys = arrayOfNulls<String>(count)
                val counts = LongArray(count)
                repeat(count) { i ->
                    words[i] = strings[stream.readInt()]
                    keys[i] = strings[stream.readInt()]
                    counts[i] = stream.readLong()
                }
                rows[key] = Row(total, Array(count) { words[it]!! }, Array(count) { keys[it]!! }, counts)
            }
            rows
        }
    }

    /**
     * `context TAB total TAB word:count ...`; a row without counts (`context TAB word ...`) counts its
     * words by rank. Shared strings keep the tables' memory down.
     */
    private fun readTable(name: String): Map<String, Row> {
        readBinaryTable(name)?.let { return it }
        val strings = HashMap<String, String>()

        fun shared(value: String) = strings.getOrPut(value) { value }
        return try {
            assets
                .open(name)
                .bufferedReader()
                .use { reader ->
                    val rows = HashMap<String, Row>()
                    reader.lineSequence().forEach { line ->
                        val parts = line.split('\t')
                        if (parts.size < 2) return@forEach
                        val key = matchKey(parts[0].trim())
                        val total = parts[1].trim().toLongOrNull()
                        val items = (if (total == null) parts.drop(1) else parts.drop(2)).map { it.trim() }.filter { it.isNotEmpty() }
                        if (key.isEmpty() || items.isEmpty()) return@forEach
                        val words = ArrayList<String>(items.size)
                        val counts = LongArray(items.size)
                        items.forEachIndexed { i, item ->
                            val colon = item.lastIndexOf(':')
                            val count = if (colon > 0) item.substring(colon + 1).toLongOrNull() else null
                            words += shared(if (count != null) item.substring(0, colon) else item)
                            counts[i] = count ?: (items.size - i).toLong()
                        }
                        val array = words.toTypedArray()
                        rows[shared(key)] = Row(total ?: counts.sum(), array, Array(array.size) { shared(candidateKey(array[it])) }, counts)
                    }
                    rows
                }
        } catch (_: IOException) {
            emptyMap()
        }
    }

    /**
     * One comparison key for table keys, context words and candidates: lowercase, no harakat/tatweel and
     * no apostrophes. The corpus tables were built without apostrophes, so "don't" must find "dont".
     * compileTables in app/build.gradle.kts bakes matchKey and candidateKey into the bundled .bin tables: change both together.
     */
    private fun matchKey(word: String): String =
        word.lowercase(Locale.ROOT).filterNot { c ->
            c in '\u064B'..'\u065F' || c == '\u0670' || c == '\u0640' || c == '\'' || c == '\u2019'
        }

    /** Written candidates keep their apostrophes: friends and friend's are different words. */
    private fun candidateKey(word: String): String =
        word.lowercase(Locale.ROOT).replace('\u2019', '\'').filterNot { c ->
            c in '\u064B'..'\u065F' || c == '\u0670' || c == '\u0640'
        }

    /** Row for the last word; Arabic falls back to the word behind attached و/ف/ب/ل/ك/ع (والله → الله). */
    private fun row(
        table: Map<String, Row>,
        last: String,
        language: Language,
    ): Row? {
        table[last]?.let { return it }
        if (language.script != Script.ARABIC) return null
        var word = last
        repeat(2) {
            if (word.length < 4 || word[0] !in ARABIC_PROCLITICS) return null
            // لل and عال keep the article: للبيت → البيت, عالبيت → البيت.
            word = if (word.startsWith("لل")) "ا" + word.substring(1) else word.substring(1)
            table[word]?.let { return it }
        }
        return null
    }

    /** Table words in their written form: dont → don't, i → I. */
    private fun written(
        word: String,
        language: Language,
    ): String = language.contractions[word] ?: word

    fun interface CorrectionEvidence {
        fun logWeight(
            typed: String,
            candidate: String,
        ): Double

        fun spaceProximityWeight(
            typed: String,
            splitIndex: Int,
        ): Double = 0.0

        fun nearNeighbors(index: Int): List<Char> = emptyList()
    }

    /** True when an unknown word is 1 plausible keyboard slip from a top common word. */
    fun isLikelyTypo(
        word: String,
        language: Language,
    ): Boolean {
        if (closed || word.isEmpty()) return false
        return model(language)?.dictionary?.hasLikelyTypoTarget(word) == true
    }

    /** Normalized next-letter frequency shares after [prefix] for subtle tap-time key gravity. */
    fun nextLetterWeights(
        prefix: String,
        language: Language,
        dialectOn: Boolean = false,
    ): Map<Char, Float> {
        if (closed || prefix.isEmpty()) return emptyMap()
        val model = model(language) ?: return emptyMap()
        val dialect = dialectOn && language.dialect != null
        return model.dictionary.nextLetterWeights(prefix, dialect)
    }

    data class WordEvaluation(
        val autoCorrection: String?,
        val likelyIntended: String?,
        val split: Split?,
        val ranked: List<String>,
    )

    fun evaluateWord(
        typed: String,
        context: List<String>,
        language: Language,
        dialectOn: Boolean,
        allowAutoCorrect: Boolean,
        userKnowsTyped: Boolean,
        learnedNext: Map<String, Int> = emptyMap(),
        userWords: Map<String, Int> = emptyMap(),
        evidence: CorrectionEvidence? = null,
        allowLikelyIntended: Boolean = allowAutoCorrect,
    ): WordEvaluation {
        if (closed || typed.isEmpty()) return WordEvaluation(null, null, null, emptyList())
        val model =
            synchronized(lock) {
                if (states[language.code] != State.READY) return WordEvaluation(null, null, null, emptyList())
                model(language)
            } ?: return WordEvaluation(null, null, null, emptyList())
        val dialect = dialectOn && language.dialect != null
        val scorer = Scorer(model, context, language, dialect, learnedNext, userWords)
        val neutralReading = correctionReading(typed, language, context, dialect, model, scorer, evidence = null)
        val exactCandidates = model.dictionary.completions(typed, 8, dialect)
        val rawSplit =
            if (!userKnowsTyped) {
                splitSuggestionFrom(typed, language, context, dialect, model, scorer, exactCandidates, evidence)
            } else {
                null
            }
        var splitVetoedCorrection = false
        val autoCorrection =
            if (allowAutoCorrect) {
                val reading =
                    if (evidence == null) {
                        neutralReading
                    } else {
                        correctionReading(typed, language, context, dialect, model, scorer, evidence)
                    }
                val guarded = applyCorrectionGuards(typed, reading, language, context, model, scorer, evidence)
                if (guarded != null && shouldVetoCorrectionForSplit(typed, guarded, rawSplit, language, scorer)) {
                    splitVetoedCorrection = true
                    null
                } else {
                    guarded
                }
            } else {
                null
            }
        val split =
            if (splitVetoedCorrection && rawSplit != null) {
                Split(rawSplit.text, strong = true, stray = rawSplit.stray, score = rawSplit.score, minHalfFreq = rawSplit.minHalfFreq)
            } else {
                rawSplit
            }
        val hint =
            if (autoCorrection == null && allowLikelyIntended && !userKnowsTyped && !splitVetoedCorrection) {
                likelyIntendedFrom(typed, language, model.dictionary, exactCandidates)
            } else {
                null
            }
        val ranked =
            rankFrom(
                typed = typed,
                context = context,
                language = language,
                dialect = dialect,
                model = model,
                scorer = scorer,
                exactCandidates = exactCandidates,
                userWords = userWords,
                originalReading = neutralReading,
                evidence = evidence,
            )
        return WordEvaluation(autoCorrection, hint, split, ranked)
    }

    fun correction(
        word: String,
        language: Language,
        context: List<String> = emptyList(),
        dialectOn: Boolean = false,
        learned: Map<String, Int> = emptyMap(),
        evidence: CorrectionEvidence? = null,
    ): String? {
        if (closed) return null
        val model = model(language) ?: return null
        val dialect = dialectOn && language.dialect != null
        val scorer = Scorer(model, context, language, dialect, learned, emptyMap())
        val reading = correctionReading(word, language, context, dialect, model, scorer, evidence) ?: return null
        val guarded = applyCorrectionGuards(word, reading, language, context, model, scorer, evidence) ?: return null
        val split = splitSuggestionFrom(word, language, context, dialect, model, scorer, evidence = evidence)
        return if (shouldVetoCorrectionForSplit(word, guarded, split, language, scorer)) null else guarded
    }

    private fun applyCorrectionGuards(
        word: String,
        reading: String?,
        language: Language,
        context: List<String>,
        model: Model,
        scorer: Scorer,
        evidence: CorrectionEvidence? = null,
    ): String? {
        if (reading == null) return null
        if (model.dictionary.hasCompetingReading(word, reading)) {
            val strongEqualLenTouch =
                evidence != null &&
                    reading.length == word.length &&
                    evidence.logWeight(word, reading) >= TOUCH_OVERRIDE_COMPETING_MIN
            if (!strongEqualLenTouch) return null
        }
        if (context.isEmpty()) return reading
        val key = matchKey(reading)
        // Veto the winner rather than promote a runner-up that did not earn an automatic commit.
        if (matchKey(context.last()) == key && matchKey(word) != key) {
            if (!scorer.correctionRepeatSupported(reading)) return null
        }
        return reading
    }

    /** Pick the original reading before applying whole-decision ambiguity safety. */
    private fun correctionReading(
        word: String,
        language: Language,
        context: List<String>,
        dialect: Boolean,
        model: Model,
        scorer: Scorer,
        evidence: CorrectionEvidence? = null,
    ): String? {
        if (language.script == Script.ARABIC) {
            return arabicCorrectionReading(word, context, dialect, model, scorer, evidence)
        }
        val options = model.dictionary.latinReadings(word)
        if (options.isEmpty()) {
            if (evidence != null) {
                rareWordTouchCorrection(word, language, context, dialect, model, scorer, evidence)?.let { return it }
                twoSlipTouchCorrection(word, language, context, dialect, model, scorer, evidence)?.let { return it }
            }
            return null
        }
        val tier = options[0].tier
        if (tier == WordDictionary.EditTier.EXACT_CONTRACTION) return options[0].word
        if (tier == WordDictionary.EditTier.ONE_EDIT_ADJACENT && options.size == 1) return options[0].word
        val lmBonus =
            if (options.size >= 2) {
                neuralTieBreaker(options.map { it.word }, model, context, dialect)
            } else {
                DoubleArray(options.size)
            }
        val scores =
            options.mapIndexed { i, opt ->
                ln(scorer.probability(opt.word, includeUserWords = false)) + ln(opt.channelWeight) + lmBonus[i]
            }
        val minGap =
            when (tier) {
                WordDictionary.EditTier.ONE_EDIT_ADJACENT -> CORRECTION_LOG_GAP

                WordDictionary.EditTier.ONE_EDIT_DISTANT,
                WordDictionary.EditTier.TWO_EDIT_RESTRICTED,
                -> CORRECTION_LOG_GAP_DISTANT

                WordDictionary.EditTier.EXACT_CONTRACTION -> 0.0
            }
        val minFreq =
            when (tier) {
                WordDictionary.EditTier.ONE_EDIT_DISTANT -> DISTANT_CORRECTION_MIN_FREQ
                WordDictionary.EditTier.TWO_EDIT_RESTRICTED -> TWO_EDIT_CORRECTION_MIN_FREQ
                else -> 0L
            }
        val neutralWinner =
            if (options.size == 1) {
                0
            } else {
                confidentCorrection(scores, minGap)
            }
        val chosenIndex =
            if (evidence == null) {
                neutralWinner
            } else {
                val touchWeights = DoubleArray(options.size) { i -> evidence.logWeight(word, options[i].word) }
                val touchScores = scores.mapIndexed { i, score -> score + touchWeights[i] }
                val touchWinner = if (options.size == 1) 0 else confidentCorrection(touchScores, minGap)
                when {
                    touchWinner == null -> {
                        null
                    }

                    neutralWinner != null -> {
                        if (touchWinner == neutralWinner) {
                            neutralWinner
                        } else if (touchWeights[touchWinner] >= TOUCH_FLIP_MIN_GAIN &&
                            touchWeights[neutralWinner] <= 0.0 &&
                            touchScores[touchWinner] - touchScores[neutralWinner] >= minGap
                        ) {
                            touchWinner
                        } else {
                            null
                        }
                    }

                    else -> {
                        val bestNeutral = scores.max()
                        val allowedMargin =
                            if (touchWeights[touchWinner] >= TOUCH_STRONG_TIE_GAIN) {
                                TOUCH_STRONG_TIE_BREAK_MARGIN
                            } else {
                                TOUCH_TIE_BREAK_MARGIN
                            }
                        if (bestNeutral - scores[touchWinner] <= allowedMargin) touchWinner else null
                    }
                }
            } ?: return null
        val winner = options[chosenIndex]
        if (minFreq > 0L && model.dictionary.frequency(winner.word) < minFreq) return null
        if (tier == WordDictionary.EditTier.TWO_EDIT_RESTRICTED && winner.channelWeight < TWO_EDIT_MIN_WEIGHT) return null
        return winner.word
    }

    /**
     * Guarded touch+context recovery for rare real-word blockers (hou -> you, ans -> and, ger -> get)
     * and rare 2-letter misclicks (ti -> to, fo -> do). Never fires without strong physical tap lean
     * toward the neighbor key.
     */
    private fun rareWordTouchCorrection(
        word: String,
        language: Language,
        context: List<String>,
        dialect: Boolean,
        model: Model,
        scorer: Scorer,
        evidence: CorrectionEvidence,
    ): String? {
        if (language.script != Script.LATIN) return null
        val options = model.dictionary.rareWordAdjacentOptions(word)
        if (options.isEmpty()) return null
        if (scorer.contextCount(word) > 0L) return null
        val minTouchGain = if (word.length == 2) RARE_TWO_LETTER_MIN_TOUCH else RARE_REAL_WORD_MIN_TOUCH
        val lmScorer = neuralFor(model, dialect)?.scorer(context)
        val typedLogit = lmScorer?.invoke(word)
        val typedScore = ln(scorer.probability(word, includeUserWords = false))

        var bestIdx = -1
        var bestScore = Double.NEGATIVE_INFINITY
        var runnerScore = Double.NEGATIVE_INFINITY
        var bestTouch = 0.0
        var bestLmDelta = 0.0

        for (i in options.indices) {
            val cand = options[i].word
            val touchGain = evidence.logWeight(word, cand)
            val freq = model.dictionary.frequency(cand)
            val channelWeight = if (freq > 0L) (options[i].score / freq).coerceIn(1e-6, 1.0) else 0.5
            val lmDelta =
                if (typedLogit != null) {
                    lmScorer(cand)?.let {
                        (NeuralReranker.correctionWeight * (it - typedLogit)).coerceIn(-NEURAL_CORRECTION_CAP, NEURAL_CORRECTION_CAP)
                    } ?: 0.0
                } else {
                    0.0
                }
            val score = ln(scorer.probability(cand, includeUserWords = false)) + ln(channelWeight) + lmDelta + touchGain
            if (score > bestScore) {
                runnerScore = bestScore
                bestScore = score
                bestIdx = i
                bestTouch = touchGain
                bestLmDelta = lmDelta
            } else if (score > runnerScore) {
                runnerScore = score
            }
        }
        if (bestIdx < 0 || bestTouch < minTouchGain) return null
        if (bestScore - runnerScore < CORRECTION_LOG_GAP) return null
        if (bestScore - typedScore < RARE_REAL_WORD_MIN_LOG_ADVANTAGE) return null
        val winner = options[bestIdx].word
        if (word.length == 2 && scorer.contextCount(winner) == 0L && bestLmDelta < RARE_TWO_LETTER_MIN_LM_DELTA) {
            return null
        }
        return winner
    }

    /**
     * Bounded touch-guided recovery for 3-4 letter unknown words with two adjacent-key slips
     * (e.g. yiy -> you when both taps leaned onto neighbor borders).
     */
    private fun twoSlipTouchCorrection(
        word: String,
        language: Language,
        context: List<String>,
        dialect: Boolean,
        model: Model,
        scorer: Scorer,
        evidence: CorrectionEvidence,
    ): String? {
        if (language.script != Script.LATIN || word.length !in 3..4) return null
        if (word.any { !it.isLetter() } || word.drop(1).any { it.isUpperCase() }) return null
        val lower = word.lowercase(Locale.ROOT)
        if (lower in language.keepAsTyped || lower in language.contractions) return null
        if (model.dictionary.frequency(lower) > 0L) return null

        val neighborsByPos = Array(lower.length) { i -> evidence.nearNeighbors(i) }
        val activePositions = neighborsByPos.indices.filter { neighborsByPos[it].isNotEmpty() }
        if (activePositions.size < 2) return null

        val found = LinkedHashMap<String, Double>()
        val buf = lower.toCharArray()
        for (a in 0 until activePositions.size) {
            val i = activePositions[a]
            val origI = buf[i]
            for (b in a + 1 until activePositions.size) {
                val j = activePositions[b]
                val origJ = buf[j]
                for (ci in neighborsByPos[i]) {
                    buf[i] = ci
                    for (cj in neighborsByPos[j]) {
                        buf[j] = cj
                        val entry = model.dictionary.exactEntry(String(buf)) ?: continue
                        if (entry.score < TWO_SLIP_SHORT_MIN_FREQ) continue
                        val gain = evidence.logWeight(lower, entry.word)
                        if (gain >= TWO_SLIP_SHORT_MIN_TOUCH) {
                            val score = ln(scorer.probability(entry.word, includeUserWords = false)) + gain
                            val prev = found[entry.word]
                            if (prev == null || score > prev) found[entry.word] = score
                        }
                    }
                }
                buf[j] = origJ
            }
            buf[i] = origI
        }
        if (found.isEmpty()) return null
        val entries = found.entries.toList()
        if (entries.size == 1) return entries[0].key
        val lmBonus = neuralTieBreaker(entries.map { it.key }, model, context, dialect)
        val scores = entries.mapIndexed { idx, e -> e.value + lmBonus[idx] }
        val winner = confidentCorrection(scores, CORRECTION_LOG_GAP_DISTANT) ?: return null
        return entries[winner].key
    }

    /**
     * Conservative contextual + touch Arabic/Jordanian auto-correction.
     * Preserves every morphology/dialect guard in [WordDictionary.arabicReadings] and requires
     * explicit context or touch support for any candidate below legacy unigram thresholds.
     */
    private fun arabicCorrectionReading(
        word: String,
        context: List<String>,
        dialect: Boolean,
        model: Model,
        scorer: Scorer,
        evidence: CorrectionEvidence?,
    ): String? {
        val options = model.dictionary.arabicReadings(word, dialect)
        if (options.isEmpty()) return null
        if (options[0].tier == WordDictionary.EditTier.EXACT_CONTRACTION) return options[0].word
        val lmBonus =
            if (options.size >= 2) {
                neuralTieBreaker(options.map { it.word }, model, context, dialect)
            } else {
                DoubleArray(options.size)
            }
        val scores =
            options.mapIndexed { i, opt ->
                ln(scorer.probability(opt.word, includeUserWords = false)) + ln(opt.channelWeight) + lmBonus[i]
            }
        val topIdx = scores.indices.maxByOrNull { scores[it] } ?: return null
        val topHasContext = scorer.contextCount(options[topIdx].word) > 0L
        val minGap = if (topHasContext) ARABIC_CONTEXT_LOG_GAP else ARABIC_CORRECTION_LOG_GAP
        val neutralWinner =
            if (options.size == 1) {
                0
            } else {
                confidentCorrection(scores, minGap)
            }
        val chosenIndex =
            if (evidence == null) {
                neutralWinner
            } else {
                val touchScores = scores.mapIndexed { i, score -> score + evidence.logWeight(word, options[i].word) }
                val touchTopIdx = touchScores.indices.maxByOrNull { touchScores[it] } ?: return null
                val touchGap =
                    if (scorer.contextCount(options[touchTopIdx].word) > 0L) {
                        ARABIC_CONTEXT_LOG_GAP
                    } else {
                        ARABIC_CORRECTION_LOG_GAP
                    }
                val touchWinner = if (options.size == 1) 0 else confidentCorrection(touchScores, touchGap)
                when {
                    touchWinner == null -> {
                        null
                    }

                    neutralWinner != null -> {
                        if (touchWinner == neutralWinner) neutralWinner else null
                    }

                    else -> {
                        val bestNeutral = scores.max()
                        if (bestNeutral - scores[touchWinner] <= TOUCH_TIE_BREAK_MARGIN) touchWinner else null
                    }
                }
            } ?: return null
        val winner = options[chosenIndex]
        if (winner.tier == WordDictionary.EditTier.ONE_EDIT_DISTANT) {
            val hasContext = scorer.contextCount(winner.word) > 0L
            val touchGain = evidence?.logWeight(word, winner.word) ?: 0.0
            if (!hasContext) {
                val freq = model.dictionary.frequency(winner.word)
                if (word.length < 4) {
                    if (touchGain < 0.25 || freq < 1_000L) return null
                } else {
                    if (touchGain < 0.20 || freq < 500L) return null
                }
            }
        }
        return winner.word
    }

    private fun confidentCorrection(
        scores: List<Double>,
        minGap: Double = CORRECTION_LOG_GAP,
    ): Int? {
        var winner = 0
        var runner = Double.NEGATIVE_INFINITY
        for (i in 1 until scores.size) {
            val score = scores[i]
            if (score > scores[winner]) {
                runner = scores[winner]
                winner = i
            } else if (score > runner) {
                runner = score
            }
        }
        return winner.takeIf { scores[winner] - runner >= minGap }
    }

    fun likelyIntended(
        word: String,
        language: Language,
    ): String? {
        if (closed) return null
        val dictionary = model(language)?.dictionary ?: return null
        return likelyIntendedFrom(word, language, dictionary)
    }

    private fun likelyIntendedFrom(
        word: String,
        language: Language,
        dictionary: WordDictionary,
        exactCandidates: List<WordDictionary.Candidate>? = null,
    ): String? {
        val hint = dictionary.likelyIntended(word) ?: return null
        if (language.script == Script.ARABIC && word.length >= 4 &&
            preferLiteral(word, hint, exactCandidates ?: dictionary.completions(word, 8, false), language)
        ) {
            return null
        }
        return hint
    }

    /** A missed-space reading; [strong] when the pair is common enough to lead over a one-word typo candidate. */
    class Split(
        val text: String,
        val strong: Boolean,
        val stray: Boolean = false,
        val score: Double = Double.NEGATIVE_INFINITY,
        val minHalfFreq: Long = 0L,
    )

    private fun shouldVetoCorrectionForSplit(
        typed: String,
        correction: String,
        split: Split?,
        language: Language,
        scorer: Scorer,
    ): Boolean {
        if (split == null || language.script != Script.LATIN) return false
        val lower = typed.lowercase(Locale.ROOT)
        if (lower in language.contractions) return false
        // A doubled-letter typo (aare -> are, thhe -> the) is almost never a missed space.
        if (lower.length == correction.length + 1) {
            val corrLower = correction.lowercase(Locale.ROOT)
            val isDoubled =
                (0 until lower.length - 1).any { i ->
                    lower[i] == lower[i + 1] &&
                        lower.substring(0, i) + lower.substring(i + 1) == corrLower
                }
            if (isDoubled) return false
        }
        val correctionScore = ln(scorer.probability(correction, includeUserWords = false)) - FUZZY_COST
        if (split.stray) return split.score >= correctionScore - SPLIT_STRAY_VETO_MARGIN
        if (split.strong && split.score >= correctionScore - SPLIT_STRONG_VETO_MARGIN) return true
        // When both halves are very frequent (e.g. "I hope", "a problem", "to his"), allow a wider
        // log-prob margin since a two-word joint probability pays an extra word factor.
        val margin = if (split.minHalfFreq >= SPLIT_COMMON_HALF) SPLIT_COMMON_VETO_MARGIN else SPLIT_VETO_MARGIN
        return split.score >= correctionScore - margin
    }

    private fun splitSuggestionFrom(
        word: String,
        language: Language,
        context: List<String>,
        dialect: Boolean,
        model: Model,
        first: Scorer,
        exactCandidates: List<WordDictionary.Candidate>? = null,
        evidence: CorrectionEvidence? = null,
    ): Split? {
        val readings = model.dictionary.splitReadings(word)
        if (readings.isEmpty()) return null
        // A longer real word is probably still being typed (thankyo…): leave that to completions.
        val prefixCompletions =
            if (!dialect && exactCandidates != null) exactCandidates.take(4) else model.dictionary.completions(word, 4, false)
        val longer = prefixCompletions.filter { !it.word.equals(word, ignoreCase = true) }
        if (longer.any { model.dictionary.frequency(it.word) >= SPLIT_PREFIX_BLOCK }) return null
        // A listed word stays a word unless it is rare (alot, thankyou); common ones (tome, manor) are not split.
        val wholeFrequency = model.dictionary.frequency(word)
        if (wholeFrequency >= SPLIT_LISTED_MAX) return null

        fun share(reading: WordDictionary.SplitReading): Double {
            val row = model.next[matchKey(reading.left)] ?: return 0.0
            return row.count(candidateKey(reading.right)).toDouble() / maxOf(row.total, 1L)
        }
        // A listed (rare) whole word needs a clearly common pair. Otherwise the pair is an observed sequence,
        // both halves are very common words, or a non-stray pair combines a high-frequency word with an attested word.
        val listed = wholeFrequency > 0

        fun common(reading: WordDictionary.SplitReading) =
            minOf(model.dictionary.frequency(reading.left), model.dictionary.frequency(reading.right)) >= SPLIT_COMMON_HALF

        fun attestedPair(reading: WordDictionary.SplitReading): Boolean {
            if (reading.stray) return false
            val lf = model.dictionary.frequency(reading.left)
            val rf = model.dictionary.frequency(reading.right)
            return maxOf(lf, rf) >= SPLIT_COMMON_HALF && minOf(lf, rf) >= SPLIT_ATTESTED_HALF
        }
        val known =
            readings.filter {
                if (listed) {
                    share(it) >= SPLIT_STRONG_SHARE && maxOf(it.left.length, it.right.length) > 2
                } else {
                    share(it) >= SPLIT_MIN_SHARE ||
                        common(it) ||
                        attestedPair(it)
                }
            }
        val splitNeural = if (known.size >= 2) neuralFor(model, dialect) else null
        val firstLm = splitNeural?.scorer(context)
        val rawLm =
            if (splitNeural != null && firstLm != null) {
                known.map { reading ->
                    val l = written(reading.left, language)
                    val r = written(reading.right, language)
                    val lLogit = firstLm(l)
                    val rLogit = if (lLogit != null) splitNeural.scorer(context + l)(r) else null
                    if (lLogit != null && rLogit != null) 0.5 * (lLogit + rLogit) else null
                }
            } else {
                emptyList()
            }
        val knownLm = rawLm.filterNotNull()
        val lmMean = if (knownLm.size >= 2) knownLm.average() else null
        var best: WordDictionary.SplitReading? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for ((index, reading) in known.withIndex()) {
            val l = written(reading.left, language)
            val r = written(reading.right, language)
            val second = Scorer(model, context + l, language, dialect, emptyMap(), emptyMap())
            val lmDelta =
                if (lmMean != null) {
                    val v = rawLm[index]
                    if (v != null) {
                        (NeuralReranker.correctionWeight * (v - lmMean)).coerceIn(-NEURAL_SPLIT_CAP, NEURAL_SPLIT_CAP)
                    } else {
                        0.0
                    }
                } else {
                    0.0
                }
            val spaceBonus = if (reading.stray) evidence?.spaceProximityWeight(word, reading.left.length) ?: 0.0 else 0.0
            val score =
                ln(first.probability(l, includeUserWords = false, includeLearned = false)) +
                    ln(second.probability(r, includeUserWords = false, includeLearned = false)) +
                    lmDelta +
                    spaceBonus -
                    if (reading.stray) STRAY_COST else SPLIT_COST
            if (score > bestScore) {
                bestScore = score
                best = reading
            }
        }
        val chosen = best ?: return null
        val isStrong = share(chosen) >= SPLIT_STRONG_SHARE
        val minHalfFreq = minOf(model.dictionary.frequency(chosen.left), model.dictionary.frequency(chosen.right))
        return Split(
            "${written(chosen.left, language)} ${written(chosen.right, language)}",
            isStrong,
            chosen.stray,
            bestScore,
            minHalfFreq,
        )
    }

    private fun strongLiteral(
        typed: String,
        candidate: WordDictionary.Candidate,
        language: Language,
    ): Boolean =
        candidate.word.startsWith(typed) && candidate.word.length > typed.length &&
            (candidate.score >= 300.0 || candidate.word in language.supplementalWords)

    /** Demote a reordered word, not a spelling variant such as موسي/موسى or رسالت/رساله. */
    private fun preferLiteral(
        typed: String,
        hint: String,
        candidates: List<WordDictionary.Candidate>,
        language: Language,
    ): Boolean =
        hint.length == typed.length &&
            candidates.any {
                strongLiteral(typed, it, language) &&
                    (it.word in language.supplementalWords || typed.toList().sorted() == hint.toList().sorted())
            }

    fun commonWords(language: Language): List<String> {
        if (closed) return emptyList()
        return model(language)?.dictionary?.commonWords.orEmpty()
    }

    /**
     * The tables around the caret: one- and two-word contexts, the Jordanian ones when on, and the user's
     * own pairs. A sentence's first word is predicted from the `<s>` row.
     */
    private inner class Scorer(
        private val model: Model,
        context: List<String>,
        language: Language,
        dialect: Boolean,
        /** Words the user typed after the last context word, with how often. */
        private val learnedNext: Map<String, Int>,
        /** Learned words for the current prefix, with how often they were typed. */
        private val userCounts: Map<String, Int>,
    ) {
        private val normalized = context.map(::matchKey)
        private val last = normalized.lastOrNull() ?: START
        private val pair = if (normalized.size >= 2) normalized.takeLast(2).joinToString(" ") else null
        val nextRow = row(model.next, last, language)
        val contextRow = pair?.let { model.context[it] }
        val dialectNextRow = if (dialect) row(model.dialectNext, last, language) else null
        val dialectContextRow = if (dialect && pair != null) model.dialectNext[pair] else null
        private val learnedKeys = learnedNext.mapKeys { candidateKey(it.key) }
        private val learnedTotal = learnedNext.values.sum().toLong()
        private val userKeys = userCounts.mapKeys { candidateKey(it.key) }
        private val total = model.dictionary.totalFrequency.toDouble()

        /** Direct n-gram/learned observation count for [word] after the current context. */
        fun contextCount(word: String): Long {
            val key = candidateKey(word)
            return (nextRow?.count(key) ?: 0L) +
                (contextRow?.count(key) ?: 0L) +
                (dialectNextRow?.count(key) ?: 0L) +
                (dialectContextRow?.count(key) ?: 0L) +
                (learnedKeys[key]?.toLong() ?: 0L)
        }

        /**
         * An immediate repeat (the the, i i) is plausible only when the last word's own table row lists it
         * with a real share (no no, ha ha) or the user has typed it after that word.
         */
        fun repeatSupported(word: String): Boolean {
            val key = candidateKey(word)
            if ((learnedKeys[key] ?: 0) > 0) return true
            return listOfNotNull(nextRow, dialectNextRow).any { row ->
                row.total > 0 && row.count(key).toDouble() / row.total >= REPEAT_MIN_SHARE
            }
        }

        fun correctionRepeatSupported(word: String): Boolean {
            if (repeatSupported(word)) return true
            val key = candidateKey(word)
            return listOfNotNull(contextRow, dialectContextRow).any { row ->
                row.total > 0 && row.count(key).toDouble() / row.total >= REPEAT_MIN_SHARE
            }
        }

        /** Context words, best known first, for prediction and context-only completions. */
        val sources: List<List<String>> =
            listOfNotNull(
                learnedNext.keys.toList(),
                dialectContextRow?.words?.toList(),
                contextRow?.words?.toList(),
                dialectNextRow?.words?.toList(),
                nextRow?.words?.toList(),
            )

        /** P(word | context): each more specific table refines the one below; [baseFrequency] backs unknown forms. */
        fun probability(
            word: String,
            baseFrequency: Long = 0L,
            includeUserWords: Boolean = true,
            includeLearned: Boolean = true,
        ): Double {
            val key = candidateKey(word)
            val frequency = maxOf(model.dictionary.frequency(word), baseFrequency)
            val userBoost = if (includeUserWords) USER_WORD * minOf(userKeys[key] ?: 0, 10) else 0.0
            var p = (frequency + 1.0) / total + userBoost
            p = refine(nextRow, key, p, BETA)
            p = refine(contextRow, key, p, BETA)
            p = refineDialect(dialectNextRow, key, p)
            p = refineDialect(dialectContextRow, key, p)
            if (includeLearned && learnedTotal > 0) {
                val c = learnedKeys[key]?.toDouble() ?: 0.0
                p = if (c > 0) (c + LEARNED_BETA * p) / (learnedTotal + LEARNED_BETA) else LEARNED_BETA * p / (learnedTotal + LEARNED_BETA)
            }
            return p
        }

        /**
         * A pruned dialect table represents the retained in-domain followers. Smooth that distribution,
         * not its discarded corpus tail: otherwise missing words inherit most of an unrelated MSA row.
         * Keep a small lower-model share so unknown prefixes still have dictionary/context fallbacks.
         */
        private fun refineDialect(
            row: Row?,
            key: String,
            lower: Double,
        ): Double {
            if (row == null) return lower
            return (row.count(key) + DIALECT_BETA * lower) / (row.listed + DIALECT_BETA)
        }

        /** Listed followers take their share; the rest keep the unlisted share of the lower estimate. */
        private fun refine(
            row: Row?,
            key: String,
            lower: Double,
            beta: Double,
        ): Double {
            if (row == null) return lower
            val c = row.count(key)
            return if (c > 0) (c + beta * lower) / (row.total + beta) else (row.total - row.listed + beta) * lower / (row.total + beta)
        }
    }

    /**
     * Next words for an empty caret, most probable first.
     * [learned] are words the user typed after the last context word, with how often.
     */
    fun predict(
        context: List<String>,
        language: Language,
        dialectOn: Boolean,
        learned: Map<String, Int> = emptyMap(),
    ): List<String> {
        if (closed) return emptyList()
        val model = model(language) ?: return emptyList()
        val dialect = dialectOn && language.dialect != null
        val scorer = Scorer(model, context, language, dialect, learned, emptyMap())
        val normalized = context.map(::matchKey)

        // Words seen after this context come first; with the neural LM active, pool the top
        // common shortlist alongside seen followers (with a small unseen penalty) so 4-word
        // context can surface strong next words even when context_*.tsv misses.
        val seen = scorer.sources.flatten()
        val neural = neuralFor(model, dialect)
        val candidates =
            if (neural == null) {
                fun ranked(words: List<String>): List<String> =
                    words.map { written(it, language) }.sortedByDescending { scorer.probability(it) }
                (ranked(seen) + ranked(model.dictionary.commonWords)).distinctBy(::candidateKey)
            } else {
                val seenKeys = seen.mapTo(HashSet(seen.size * 2)) { candidateKey(written(it, language)) }
                val shortlist = model.dictionary.commonWords.take(PREDICT_COMMON_POOL)
                val pool = LinkedHashMap<String, Double>()
                for (raw in seen) {
                    val w = written(raw, language)
                    pool.putIfAbsent(w, ln(scorer.probability(w)))
                }
                for (raw in shortlist) {
                    val w = written(raw, language)
                    if (w !in pool) {
                        val penalty = if (seenKeys.isNotEmpty() && candidateKey(w) !in seenKeys) UNSEEN_PREDICT_PENALTY else 0.0
                        pool[w] = ln(scorer.probability(w)) - penalty
                    }
                }
                val head =
                    rerank(pool, model, context, dialect, NeuralReranker.predictWeight)
                        .entries
                        .sortedByDescending { it.value }
                        .map { it.key }
                val tail =
                    model.dictionary.commonWords
                        .drop(PREDICT_COMMON_POOL)
                        .map { written(it, language) }
                        .sortedByDescending { scorer.probability(it) }
                (head + tail).distinctBy(::candidateKey)
            }
        // Reject only a repeated multi-word cycle, not every recently used word: an immediate 2-4 word repeat, or a
        // four-word run already in the sentence (tapping the first slot otherwise cycles through 5-8 word loops).
        return candidates.filter { candidate ->
            val tail = normalized + matchKey(candidate)
            val run = tail.takeLast(4)
            val repeatsRun = tail.size > 4 && tail.dropLast(1).windowed(4).any { it == run }
            val repeatsLast = normalized.isNotEmpty() && normalized.last() == matchKey(candidate) && !scorer.repeatSupported(candidate)
            !repeatsRun && !repeatsLast &&
                (2..4).none { size -> tail.size >= size * 2 && tail.takeLast(size) == tail.dropLast(size).takeLast(size) } &&
                // Arabic single letters are word pieces in the tables, except the conjunction و and dialect ع (on).
                (language.script != Script.ARABIC || candidate.length > 1 || candidate == "و" || (candidate == "ع" && dialectOn))
        }
    }

    /**
     * Ranks up to 3 words for the typed prefix by their probability in context; typo and clitic readings
     * pay a fixed cost. [learned] are the user's next words after the last context word and [userWords]
     * their learned words starting with [typed], each with how often they were typed.
     */
    fun rank(
        typed: String,
        context: List<String>,
        language: Language,
        dialectOn: Boolean,
        learned: Map<String, Int> = emptyMap(),
        userWords: Map<String, Int> = emptyMap(),
    ): List<String> {
        if (closed || typed.isEmpty()) return emptyList()
        val model =
            synchronized(lock) {
                if (states[language.code] != State.READY) return emptyList()
                model(language)
            } ?: return emptyList()

        val dialect = dialectOn && language.dialect != null
        val scorer = Scorer(model, context, language, dialect, learned, userWords)
        val exactCandidates = model.dictionary.completions(typed, 8, dialect)
        val originalReading = correctionReading(typed, language, context, dialect, model, scorer)
        return rankFrom(typed, context, language, dialect, model, scorer, exactCandidates, userWords, originalReading)
    }

    private fun rankFrom(
        typed: String,
        context: List<String>,
        language: Language,
        dialect: Boolean,
        model: Model,
        scorer: Scorer,
        exactCandidates: List<WordDictionary.Candidate>,
        userWords: Map<String, Int>,
        originalReading: String?,
        evidence: CorrectionEvidence? = null,
    ): List<String> {
        val scores = LinkedHashMap<String, Double>()
        val contractionChoices = ArrayList<String>()

        fun consider(
            word: String,
            score: Double,
        ) {
            scores[word] = maxOf(scores[word] ?: Double.NEGATIVE_INFINITY, score)
        }

        // 1. Exact prefix completions
        val exactWords = HashSet<String>(exactCandidates.size)
        for (c in exactCandidates) {
            consider(c.word, ln(scorer.probability(c.word)))
            exactWords.add(candidateKey(c.word))
        }

        // 2. Fuzzy completions
        val fuzzyCandidates = if (typed.length >= 3) model.dictionary.fuzzyCompletions(typed, 6, dialect) else emptyList()
        if (typed.length >= 3) {
            for (c in fuzzyCandidates) {
                val frequency = model.dictionary.frequency(c.word)
                val weight = if (frequency > 0) c.score / frequency else 1.0
                val touchBonus = evidence?.logWeight(typed, c.word) ?: 0.0
                consider(c.word, ln(scorer.probability(c.word)) + ln(weight) + touchBonus - FUZZY_COST)
            }
        }

        // 2a. Three-letter interior omissions (tht -> that, ths -> this, fom -> from) and touch-leaning
        // rare real-word blockers (ti -> to, hou -> you, nus -> bus) for strip ranking.
        if (language.script == Script.LATIN && typed.length == 3 && model.dictionary.frequency(typed) == 0L) {
            for (c in model.dictionary.correctionOptions(typed)) {
                if (c.word.length != 4) continue
                val frequency = model.dictionary.frequency(c.word)
                val weight = if (frequency > 0) c.score / frequency else 1.0
                val touchBonus = evidence?.logWeight(typed, c.word) ?: 0.0
                consider(c.word, ln(scorer.probability(c.word)) + ln(weight) + touchBonus - FUZZY_COST)
            }
        }
        if (language.script == Script.LATIN && evidence != null) {
            for (c in model.dictionary.rareWordAdjacentOptions(typed)) {
                val touchBonus = evidence.logWeight(typed, c.word)
                if (touchBonus >= RARE_STRIP_MIN_TOUCH) {
                    val frequency = model.dictionary.frequency(c.word)
                    val weight = if (frequency > 0) c.score / frequency else 1.0
                    consider(c.word, ln(scorer.probability(c.word)) + ln(weight) + touchBonus - FUZZY_COST)
                }
            }
        }

        // 2b. Arabic words behind an attached و/ف/ب/ل/ك/لل, which the word list rarely contains.
        var cliticExact = 0
        val cliticCandidates = ArrayList<WordDictionary.Candidate>()
        if (language.script == Script.ARABIC && typed.length >= 3) {
            for (c in model.dictionary.cliticCompletions(typed, 6, dialect)) {
                cliticCandidates.add(c)
                if (candidateKey(c.word) in exactWords) continue
                cliticExact++
                consider(c.word, ln(scorer.probability(c.word, c.score.toLong())) - CLITIC_COST)
            }
        }

        // 2c. A slip inside an attached Arabic stem: exact clitic lookup cannot recover it.
        // Offer choices only; the lexical auto-correction path is deliberately unchanged.
        // Only when nothing exact matched, so a correct partial word never loses its slots to guesses.
        if (language.script == Script.ARABIC && typed.length >= 4 && exactWords.isEmpty() && cliticExact == 0) {
            for (c in model.dictionary.cliticFuzzyCompletions(typed, 4, dialect)) {
                if (candidateKey(c.word) in exactWords) continue
                val touchBonus = evidence?.logWeight(typed, c.word) ?: 0.0
                consider(c.word, ln(scorer.probability(c.word, c.score.toLong())) + touchBonus - CLITIC_COST - FUZZY_COST)
            }
        }

        // 2d. Strip-only Arabic omission recovery: 3-letter unknown omissions (أكب -> أكسب)
        // and context-favored definite-article ال omissions (خرج من مدرسة -> المدرسة). Never auto-corrected.
        if (language.script == Script.ARABIC) {
            if (typed.length == 3 && model.dictionary.frequency(typed) == 0L) {
                for (c in model.dictionary.arabicOmissionCompletions(typed, 4, dialect)) {
                    if (candidateKey(c.word) in exactWords) continue
                    consider(c.word, ln(scorer.probability(c.word)) - FUZZY_COST - 0.5)
                }
            }
            if (typed.length >= 3 && !typed.startsWith("ال")) {
                val definite = "ال$typed"
                val entry = model.dictionary.exactEntry(definite)
                if (entry != null && scorer.contextCount(entry.word) > 0L &&
                    scorer.probability(entry.word) > scorer.probability(typed) * 1.5
                ) {
                    consider(entry.word, ln(scorer.probability(entry.word)) - 0.4)
                }
            }
        }

        // Linguistic substring rules, phonetic skeleton, and distant 1/2-edit readings supply strip-only
        // phonetic/typo choices whenever no strong literal completion exists (never forcing auto-correction).
        if (language.script == Script.LATIN && typed.length >= 4 &&
            model.dictionary.frequency(typed) == 0L && exactCandidates.none { it.score >= 300.0 }
        ) {
            for (c in model.dictionary.ruleCompletions(typed, model.misspellRules, 4)) {
                val frequency = model.dictionary.frequency(c.word)
                val weight = c.score / maxOf(1L, frequency)
                val touchBonus = evidence?.logWeight(typed, c.word) ?: 0.0
                consider(c.word, ln(scorer.probability(c.word)) + ln(weight) + touchBonus - RULE_COST)
            }
            for (c in model.dictionary.phoneticCompletions(typed, 4)) {
                val touchBonus = evidence?.logWeight(typed, c.word) ?: 0.0
                val lenPenalty = 0.55 * kotlin.math.abs(typed.length - c.word.length)
                consider(c.word, ln(scorer.probability(c.word)) + touchBonus - PHONETIC_STRIP_COST - lenPenalty)
            }
            for (r in model.dictionary.latinDistantReadings(typed)) {
                val touchBonus = evidence?.logWeight(typed, r.word) ?: 0.0
                val tierCost =
                    if (r.tier == WordDictionary.EditTier.TWO_EDIT_RESTRICTED) 2 * FUZZY_COST else DISTANT_STRIP_COST
                consider(r.word, ln(scorer.probability(r.word)) + ln(r.channelWeight) + touchBonus - tierCost)
            }
        }

        // 3. Context and learned words that start with the prefix
        val typedKey = matchKey(typed)
        for (word in scorer.sources.flatten() + userWords.keys) {
            val w = written(word, language)
            val startsWithTyped = if (language.cased) matchKey(w).startsWith(typedKey) else w.startsWith(typed)
            if (startsWithTyped && !exactWords.contains(candidateKey(w))) consider(w, ln(scorer.probability(w)))
        }

        // Apostrophe-free input can also be a real word (ill / I'll, wed / we'd). Offer the
        // bundled contraction without treating it as an automatic correction of that valid word.
        if (language.apostropheContractions && typed.all { it.isLetter() }) {
            for (i in 1 until typed.length) {
                val rawContraction = typed.substring(0, i) + "'" + typed.substring(i)
                val entry = model.dictionary.exactEntry(rawContraction) ?: continue
                consider(entry.word, ln(scorer.probability(entry.word)))
                contractionChoices.add(entry.word)
            }
        }

        // Real-word confusions (their/there/they're, then/than, your/you're) and Latin diacritic
        // variants (esta/está, mas/más) compete in the context scorer (+ bounded neural LM delta)
        // as strip-only suggestions; never auto-replaced.
        val lowerForConfusion = typed.lowercase(Locale.ROOT)
        val confusionAlternatives =
            if (language.script == Script.LATIN) {
                val base = language.confusions[lowerForConfusion].orEmpty()
                val variants = if (language.foldDiacritics) model.dictionary.spellingVariants(typed) else emptyList()
                if (variants.isEmpty()) base else (base + variants).distinctBy(::candidateKey)
            } else {
                emptyList()
            }
        val confusionDeltas = HashMap<String, Double>()
        if (confusionAlternatives.isNotEmpty()) {
            val typedProb = scorer.probability(typed)
            val typedLn = ln(typedProb)
            val lmScorer = neuralFor(model, dialect)?.scorer(context)
            val typedLogit = lmScorer?.invoke(typed)
            for (alt in confusionAlternatives) {
                val altProb = scorer.probability(alt)
                val lmDelta =
                    if (typedLogit != null) {
                        lmScorer(alt)?.let {
                            (NeuralReranker.correctionWeight * (it - typedLogit))
                                .coerceIn(-NEURAL_CORRECTION_CAP, NEURAL_CORRECTION_CAP)
                        } ?: 0.0
                    } else {
                        0.0
                    }
                confusionDeltas[alt] = lmDelta
                if (ln(altProb) + lmDelta > typedLn) {
                    consider(alt, ln(altProb) + lmDelta - CONFUSION_COST)
                }
            }
        }

        // Rare validated spellings can provide a weak fuzzy match and accidentally switch off
        // two-edit recovery (perants -> pedants hides parents). Only when all existing choices
        // have the unobserved-spelling minimum score, let observed alternatives compete with
        // a two-edit cost. Preserve existing attested matches and the ordinary empty fallback.
        // This affects strip choices only, never the automatic replacement policy.
        if (language.script == Script.LATIN && exactWords.isEmpty() && scores.isNotEmpty() &&
            scores.keys.none { model.dictionary.frequency(it) > 1L }
        ) {
            for (c in model.dictionary.distantCompletions(typed, 6, dialect, minFrequency = 300L, includeFirstLetterNeighbors = true)) {
                consider(c.word, ln(scorer.probability(c.word)) - 2 * FUZZY_COST)
            }
        }

        // 4. Nothing matched at all: a long word with two slips (or a phonetic/QWERTY first-letter slip)
        // still gets its likely target in the strip.
        if (scores.keys.none { candidateKey(it) != candidateKey(typed) }) {
            // Already ordered closest first, then most frequent.
            val distant =
                model.dictionary.distantCompletions(
                    typed,
                    3,
                    dialect,
                    includeFirstLetterNeighbors = language.firstLetterConfusions.isNotEmpty(),
                )
            distant.forEachIndexed { index, c ->
                scores[c.word] = -index.toDouble()
            }
        }

        val typedNorm = candidateKey(typed)
        // Neural reranking covers 1-letter pools and multi-letter exact-prefix completions while
        // keeping fuzzy/typo/rule/phonetic pools untouched so logits never displace valid typo targets.
        val rerankedScores =
            when {
                typed.length == 1 -> rerank(scores, model, context, dialect, NeuralReranker.completeWeight)
                exactWords.size >= 2 -> rerankSubset(scores, exactWords, model, context, dialect, NeuralReranker.completeWeight)
                else -> scores
            }
        val ranked =
            rerankedScores.entries
                .filter { candidateKey(it.key) != typedNorm }
                .sortedByDescending { it.value }
                .take(3)
                .map { it.key }
        val blockedReading = originalReading?.takeIf { model.dictionary.hasCompetingReading(typed, it) }
        val preferred =
            selectPreferredChoice(
                typed = typed,
                language = language,
                model = model,
                scorer = scorer,
                exactCandidates = exactCandidates,
                contractionChoices = contractionChoices,
                confusionAlternatives = confusionAlternatives,
                confusionDeltas = confusionDeltas,
                ranked = ranked,
                blockedReading = blockedReading,
            )
        if (language.script == Script.ARABIC && typed.length >= 4 && model.dictionary.frequency(typed) == 0L) {
            assembleArabicLiteralOrder(typed, language, dialect, model, scorer, exactCandidates, cliticCandidates, preferred, ranked)
                ?.let { return it }
        }
        return applyBlockedReadingOrder(preferred, blockedReading, ranked)
    }

    private fun selectPreferredChoice(
        typed: String,
        language: Language,
        model: Model,
        scorer: Scorer,
        exactCandidates: List<WordDictionary.Candidate>,
        contractionChoices: List<String>,
        confusionAlternatives: List<String>,
        confusionDeltas: Map<String, Double>,
        ranked: List<String>,
        blockedReading: String?,
    ): String? {
        val lowerTyped = typed.lowercase(Locale.ROOT)
        val strongWholeTransposition =
            language.script == Script.LATIN && typed.length >= 4 &&
                ranked.take(2).any { candidate ->
                    candidate.length == typed.length && model.dictionary.frequency(candidate) >= 300L &&
                        (0 until lowerTyped.length - 1).any { index ->
                            lowerTyped.substring(0, index) + lowerTyped[index + 1] + lowerTyped[index] + lowerTyped.substring(index + 2) ==
                                candidateKey(candidate)
                        }
                }
        // Keep a literal completion pickable before fuzzy readings consume both spare slots.
        // A corpus-observed spelling need not clear the much stricter automatic-fix threshold.
        val literalCompletion =
            if (language.script == Script.LATIN && model.dictionary.frequency(typed) == 0L) {
                exactCandidates
                    .filter {
                        it.word.length > typed.length &&
                            (it.score > 1.0 || (blockedReading != null && typed.length >= 5) || it.word in language.supplementalWords) &&
                            (typed.length >= 4 || it.word.length == typed.length + 1) &&
                            (it.score >= 300.0 || it.word in language.supplementalWords || !strongWholeTransposition)
                    }.maxByOrNull { scorer.probability(it.word) }
            } else {
                null
            }
        val supplementalCompletion =
            exactCandidates
                .filter {
                    it.word in language.supplementalWords
                }.maxByOrNull { scorer.probability(it.word) }
                ?.word
        // Reserve context-favored real-word confusions (better then -> than, over their -> there)
        // and known auxiliary homographs (shed/she'd), never arbitrary possessives (days/day's).
        val confusionChoice =
            if (confusionAlternatives.isNotEmpty()) {
                val typedLn = ln(scorer.probability(typed))
                val promoteGap = ln(CONFUSION_PROMOTE_RATIO)
                confusionAlternatives
                    .filter { alt ->
                        val delta = confusionDeltas[alt] ?: 0.0
                        (scorer.contextCount(alt) > 0L || delta >= NEURAL_CONFUSION_PROMOTE_MIN) &&
                            ln(scorer.probability(alt)) + delta >= typedLn + promoteGap
                    }.maxByOrNull { ln(scorer.probability(it)) + (confusionDeltas[it] ?: 0.0) }
            } else {
                null
            }
        val contractionChoice =
            confusionChoice
                ?: if (model.dictionary.frequency(typed) > 0L) {
                    language.contractionHints[lowerTyped]?.let { wanted ->
                        contractionChoices.firstOrNull { candidateKey(it) == candidateKey(wanted) }
                    }
                } else {
                    null
                }
        // A full curated spelling one transposition away is more specific than an unrelated
        // longer prefix reading (resapwn -> respawn). This never changes replacement policy.
        val supplementalTypo =
            if (language.script == Script.LATIN && typed.length >= 5 && model.dictionary.frequency(typed) == 0L &&
                exactCandidates.isEmpty()
            ) {
                (0 until lowerTyped.length - 1)
                    .asSequence()
                    .map { index ->
                        lowerTyped.substring(0, index) + lowerTyped[index + 1] + lowerTyped[index] +
                            lowerTyped.substring(index + 2)
                    }.firstOrNull { it in language.supplementalWords }
            } else {
                null
            }
        val missingLetterChoice =
            model.dictionary
                .manualAlternatives(typed)
                .filter {
                    blockedReading != null && (it.word.length == typed.length || !strongWholeTransposition) &&
                        // Keep ordinary alternatives instead of reserving both spare slots for a
                        // blocked reading and its regular -s inflection (glare/glares, explain/explains).
                        candidateKey(it.word) != candidateKey(blockedReading + "s")
                }.maxByOrNull { scorer.probability(it.word) }
                ?.word
        val completionChoice =
            listOfNotNull(literalCompletion?.word, missingLetterChoice).maxByOrNull { scorer.probability(it) }
        return contractionChoice ?: supplementalTypo ?: supplementalCompletion ?: completionChoice
    }

    private fun assembleArabicLiteralOrder(
        typed: String,
        language: Language,
        dialect: Boolean,
        model: Model,
        scorer: Scorer,
        exactCandidates: List<WordDictionary.Candidate>,
        cliticCandidates: List<WordDictionary.Candidate>,
        preferred: String?,
        ranked: List<String>,
    ): List<String>? {
        val direct = exactCandidates.filter { strongLiteral(typed, it, language) }
        // Reserve fused dialect prefixes only with their explicit عال article, not every possible
        // one-letter decomposition (كاان must not turn into a promoted ك+أأنت pseudo-completion).
        val contracted =
            if (dialect && (typed.startsWith("عال") || typed.startsWith("وعال"))) {
                cliticCandidates.filter { strongLiteral(typed, it, language) }
            } else {
                emptyList()
            }
        val literal =
            (direct + contracted)
                .distinctBy { candidateKey(it.word) }
                .sortedWith(
                    compareBy<WordDictionary.Candidate> { it.word.length - typed.length }
                        .thenByDescending { scorer.probability(it.word, it.score.toLong()) },
                ).take(2)
                .map { it.word }
        val displacedHint =
            if (direct.isNotEmpty()) {
                model.dictionary.likelyIntended(typed)?.takeIf { preferLiteral(typed, it, direct, language) }
            } else {
                null
            }
        if (displacedHint != null) {
            return (listOfNotNull(preferred ?: literal.firstOrNull(), displacedHint) + ranked).distinctBy(::candidateKey).take(3)
        }
        if (contracted.isNotEmpty()) return (literal + ranked).distinctBy(::candidateKey).take(3)
        return null
    }

    private fun applyBlockedReadingOrder(
        preferred: String?,
        blockedReading: String?,
        ranked: List<String>,
    ): List<String> {
        if (blockedReading != null) {
            return (listOfNotNull(preferred, blockedReading) + ranked).distinctBy(::candidateKey).take(3)
        }
        return if (preferred != null && ranked.take(2).none { candidateKey(it) == candidateKey(preferred) }) {
            (listOf(preferred) + ranked.filter { candidateKey(it) != candidateKey(preferred) }).take(3)
        } else {
            ranked
        }
    }

    /** A missing or malformed model only disables reranking; the n-gram ranking still works. */
    private fun loadReranker(name: String): NeuralReranker? =
        try {
            assets.openFd(name).use { afd ->
                afd.createInputStream().use { stream ->
                    NeuralReranker.readMapped(stream.channel, afd.startOffset, afd.length)
                }
            }
        } catch (_: IOException) {
            try {
                assets.open(name).use(NeuralReranker::read)
            } catch (_: IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun neuralFor(
        model: Model,
        dialect: Boolean,
    ): NeuralReranker? = if (dialect) model.dialectNeural else model.neural

    /** Adjust already-created completion/prediction scores with zero-mean centered neural logits. */
    private fun rerank(
        scores: Map<String, Double>,
        model: Model,
        context: List<String>,
        dialect: Boolean,
        weight: Double = NeuralReranker.predictWeight,
    ): Map<String, Double> {
        val neural = neuralFor(model, dialect) ?: return scores
        if (scores.size < 2 || weight <= 0.0) return scores
        val score = neural.scorer(context)
        val logits = scores.keys.associateWith(score)
        val known = logits.values.filterNotNull()
        if (known.size < 2) return scores
        val mean = known.average()
        return scores.mapValues { (word, original) -> original + weight * ((logits[word] ?: mean) - mean) }
    }

    /** Rerank only the exact-prefix subset so fuzzy/typo candidates keep their relative scores. */
    private fun rerankSubset(
        scores: Map<String, Double>,
        subsetKeys: Set<String>,
        model: Model,
        context: List<String>,
        dialect: Boolean,
        weight: Double,
    ): Map<String, Double> {
        val neural = neuralFor(model, dialect) ?: return scores
        if (weight <= 0.0) return scores
        val members = scores.keys.filter { candidateKey(it) in subsetKeys }
        if (members.size < 2) return scores
        val score = neural.scorer(context)
        val logits = members.associateWith(score)
        val known = logits.values.filterNotNull()
        if (known.size < 2) return scores
        val mean = known.average()
        return scores.mapValues { (word, original) ->
            val logit = logits[word]
            if (logit != null) original + weight * (logit - mean) else original
        }
    }

    /** Strictly bounded (+/- 0.8 log-units) neural tie-breaker for already-eligible lexical readings. */
    private fun neuralTieBreaker(
        words: List<String>,
        model: Model,
        context: List<String>,
        dialect: Boolean,
    ): DoubleArray {
        val out = DoubleArray(words.size)
        if (context.isEmpty()) return out
        val neural = neuralFor(model, dialect) ?: return out
        val weight = NeuralReranker.correctionWeight
        if (words.size < 2 || weight <= 0.0) return out
        val score = neural.scorer(context)
        val logits = arrayOfNulls<Double>(words.size)
        var sum = 0.0
        var count = 0
        for (i in words.indices) {
            val v = score(words[i])
            if (v != null) {
                logits[i] = v
                sum += v
                count++
            }
        }
        if (count < 2) return out
        val mean = sum / count
        for (i in words.indices) {
            val v = logits[i] ?: continue
            out[i] = (weight * (v - mean)).coerceIn(-NEURAL_CORRECTION_CAP, NEURAL_CORRECTION_CAP)
        }
        return out
    }

    private companion object {
        const val ARABIC_PROCLITICS = "وفبلكع"

        /** Minimum Arabic frequency for a Franco reading of a non-digit, non-English word. */
        const val ARABIZI_STRONG = 3000.0

        /** Sentence-start context in the tables. */
        const val START = "<s>"

        /** Pseudo-counts each table level gives to the level below it. */
        const val BETA = 3.0
        const val DIALECT_BETA = 3.0
        val CORRECTION_LOG_GAP = ln(3.0)
        val CORRECTION_LOG_GAP_DISTANT = ln(6.0)
        val ARABIC_CORRECTION_LOG_GAP = ln(3.0)
        val ARABIC_CONTEXT_LOG_GAP = ln(2.0)
        const val DISTANT_CORRECTION_MIN_FREQ = 10_000L
        const val TWO_EDIT_CORRECTION_MIN_FREQ = 120_000L
        const val TWO_EDIT_MIN_WEIGHT = 0.12
        const val TOUCH_TIE_BREAK_MARGIN = 0.75
        const val TOUCH_STRONG_TIE_BREAK_MARGIN = 1.35
        const val TOUCH_STRONG_TIE_GAIN = 0.30
        const val TOUCH_FLIP_MIN_GAIN = 0.35
        const val RARE_REAL_WORD_MIN_TOUCH = 0.35
        const val RARE_TWO_LETTER_MIN_TOUCH = 0.40
        const val RARE_TWO_LETTER_MIN_LM_DELTA = 0.35
        const val RARE_REAL_WORD_MIN_LOG_ADVANTAGE = 5.0
        const val RARE_STRIP_MIN_TOUCH = 0.25
        const val TWO_SLIP_SHORT_MIN_FREQ = 100_000.0
        const val TWO_SLIP_SHORT_MIN_TOUCH = 0.70
        const val TOUCH_OVERRIDE_COMPETING_MIN = 0.45
        const val PREDICT_COMMON_POOL = 64
        const val UNSEEN_PREDICT_PENALTY = 0.35
        const val NEURAL_CORRECTION_CAP = 0.8
        const val NEURAL_SPLIT_CAP = 0.6
        const val NEURAL_CONFUSION_PROMOTE_MIN = 0.45
        const val REPEAT_MIN_SHARE = 0.02
        const val LEARNED_BETA = 3.0

        /** Unigram share per use of a learned word, capped at ten uses (about a top-500 word at two uses). */
        const val USER_WORD = 2e-4

        /** Log-probability cost of reading the prefix as a typo or behind a clitic. */
        const val FUZZY_COST = 1.5
        const val RULE_COST = 0.7
        const val PHONETIC_STRIP_COST = 3.0
        const val DISTANT_STRIP_COST = 2.2
        const val CONFUSION_COST = 1.0
        const val CONFUSION_PROMOTE_RATIO = 1.5
        const val STRAY_COST = 3.0
        const val SPLIT_COST = 1.2
        const val SPLIT_VETO_MARGIN = 1.5
        const val SPLIT_COMMON_VETO_MARGIN = 4.2
        const val SPLIT_STRONG_VETO_MARGIN = 3.5
        const val SPLIT_STRAY_VETO_MARGIN = 0.5
        const val SPLIT_LISTED_MAX = 6000L
        const val SPLIT_COMMON_HALF = 100_000L
        const val SPLIT_ATTESTED_HALF = 3_000L
        const val SPLIT_MIN_SHARE = 0.002
        const val SPLIT_STRONG_SHARE = 0.02
        const val SPLIT_PREFIX_BLOCK = 1_000L

        const val CLITIC_COST = 2.5
    }

    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            models.clear()
            arabiziLexicon = null
            arabiziAllowlist = emptySet()
            states.clear()
            callbacks.clear()
        }
        executor.shutdownNow()
        mainHandler.removeCallbacksAndMessages(null)
    }
}
