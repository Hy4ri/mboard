package com.m57.mboard

import android.content.Context
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.Locale
import java.util.TreeMap

/**
 * On-device list of words the user types, and which word they type after which, per language.
 * Never leaves the app (backup is excluded). Words and pairs need two uses before they are suggested
 * so one-off typos don't stick.
 */
class UserWords
    @JvmOverloads
    constructor(
        context: Context,
        private val nowMillis: () -> Long = System::currentTimeMillis,
    ) {
        data class Entry(
            val word: String,
            val count: Int,
            val trusted: Boolean,
        )

        enum class RenameResult { RENAMED, MERGED, INVALID, MISSING }

        private class Word(
            var display: String,
            var count: Int,
            var used: Long,
            var decayEpoch: Long,
        )

        private class PairTable {
            val byPrev = HashMap<String, LinkedHashMap<String, Word>>()
            var size = 0

            fun put(
                prev: String,
                next: String,
                word: Word,
            ) {
                val followers = byPrev.getOrPut(prev) { LinkedHashMap() }
                if (followers.put(next, word) == null) size++
            }

            fun removeMin() {
                var minPrev: String? = null
                var minNext: String? = null
                var minWord: Word? = null
                for ((prev, followers) in byPrev) {
                    for ((next, word) in followers) {
                        if (minWord == null || isLessUsed(word, minWord)) {
                            minPrev = prev
                            minNext = next
                            minWord = word
                        }
                    }
                }
                if (minPrev != null && minNext != null) {
                    val followers = byPrev[minPrev] ?: return
                    if (followers.remove(minNext) != null) {
                        size--
                        if (followers.isEmpty()) byPrev.remove(minPrev)
                    }
                }
            }

            fun removeWord(wordKey: String): Boolean {
                var changed = false
                byPrev.remove(wordKey)?.let { removed ->
                    size -= removed.size
                    changed = true
                }
                val iter = byPrev.entries.iterator()
                while (iter.hasNext()) {
                    val followers = iter.next().value
                    if (followers.remove(wordKey) != null) {
                        size--
                        changed = true
                        if (followers.isEmpty()) iter.remove()
                    }
                }
                return changed
            }

            fun recaseWord(
                wordKey: String,
                newDisplay: String,
            ): Boolean {
                var changed = false
                for (followers in byPrev.values) {
                    val entry = followers[wordKey]
                    if (entry != null && entry.display != newDisplay) {
                        entry.display = newDisplay
                        changed = true
                    }
                }
                return changed
            }

            fun renameWord(
                oldKey: String,
                newKey: String,
                newDisplay: String,
            ): Boolean {
                var changed = false
                for (followers in byPrev.values) {
                    val oldFollower = followers.remove(oldKey) ?: continue
                    changed = true
                    val existing = followers[newKey]
                    if (existing != null) {
                        mergeWord(existing, oldFollower, newDisplay)
                        size--
                    } else {
                        oldFollower.display = newDisplay
                        followers[newKey] = oldFollower
                    }
                }
                val oldFollowers = byPrev.remove(oldKey)
                if (oldFollowers != null) {
                    changed = true
                    val target = byPrev.getOrPut(newKey) { LinkedHashMap() }
                    for ((nextKey, w) in oldFollowers) {
                        val existing = target[nextKey]
                        if (existing != null) {
                            val display = if (w.used > existing.used) w.display else existing.display
                            mergeWord(existing, w, display)
                            size--
                        } else {
                            target[nextKey] = w
                        }
                    }
                }
                return changed
            }
        }

        private class Rejection(
            val typed: String,
            val corrected: String,
            var used: Long,
            var count: Int = 1,
        )

        private val lock = Any()
        private val prefs = context.getSharedPreferences("user_words", Context.MODE_PRIVATE)
        private val loaded = HashMap<Language, TreeMap<String, Word>>()
        private val loadedPairs = HashMap<Language, PairTable>()
        private val loadedRejections = HashMap<Language, LinkedHashMap<String, Rejection>>()
        private val dirtyWords = HashSet<Language>()
        private val dirtyPairs = HashSet<Language>()
        private val dirtyRejections = HashSet<Language>()
        private var clock = 0L

        private fun key(word: String) = word.lowercase(Locale.ROOT)

        private fun pref(language: Language) = language.code

        private fun pairPref(language: Language) = "${language.code}_next"

        private fun rejectionPref(language: Language) = "${language.code}_rejections"

        private fun words(language: Language) = loaded.getOrPut(language) { readWords(language) }

        /** Indexed by lowercase previous word -> lowercase next word; display is the next word as last typed. */
        private fun pairs(language: Language) = loadedPairs.getOrPut(language) { readPairs(language) }

        private fun rejections(language: Language) = loadedRejections.getOrPut(language) { readRejections(rejectionPref(language)) }

        private fun decodeWord(
            entry: JSONArray,
            now: Long,
            onDirty: () -> Unit,
        ): Word? {
            val display = entry.optString(0)
            if (display.isEmpty()) return null
            var count = entry.optInt(1).coerceIn(1, 1_000)
            val used = entry.optLong(2)
            clock = maxOf(clock, used)
            var epoch = if (entry.length() > 3) entry.optLong(3, now) else now
            if (entry.length() <= 3) onDirty()
            if (epoch < 0L) {
                epoch = now
                onDirty()
            }

            if (now > epoch) {
                val periods = (now - epoch) / DECAY_PERIOD_MILLIS
                if (periods > 0L) {
                    val shift = periods.coerceAtMost(31L).toInt()
                    count = count shr shift
                    epoch += periods * DECAY_PERIOD_MILLIS
                    onDirty()
                }
            }

            if (count > 0) {
                return Word(display, count.coerceAtMost(1_000), used, epoch)
            }
            onDirty()
            return null
        }

        private fun readWords(language: Language): TreeMap<String, Word> {
            val map = TreeMap<String, Word>()
            val now = nowMillis().coerceAtLeast(0L)
            var changed = false
            try {
                val json = JSONObject(prefs.getString(pref(language), "{}") ?: "{}")
                json.keys().forEach { k ->
                    val entry = json.optJSONArray(k) ?: return@forEach
                    val word = decodeWord(entry, now) { changed = true }
                    if (word != null) map[k] = word
                }
            } catch (_: JSONException) {
                // A damaged list starts over rather than breaking typing.
            }
            if (changed) dirtyWords.add(language)
            return map
        }

        private fun readPairs(language: Language): PairTable {
            val table = PairTable()
            val now = nowMillis().coerceAtLeast(0L)
            var changed = false
            try {
                val json = JSONObject(prefs.getString(pairPref(language), "{}") ?: "{}")
                json.keys().forEach { k ->
                    val entry = json.optJSONArray(k) ?: return@forEach
                    val sep = k.indexOf(' ')
                    if (sep <= 0 || sep + 1 >= k.length) {
                        changed = true
                        return@forEach
                    }
                    val word = decodeWord(entry, now) { changed = true }
                    if (word != null) {
                        table.put(k.substring(0, sep), k.substring(sep + 1), word)
                    }
                }
            } catch (_: JSONException) {
                // A damaged list starts over rather than breaking typing.
            }
            if (changed) dirtyPairs.add(language)
            return table
        }

        private fun readRejections(name: String): LinkedHashMap<String, Rejection> {
            val map = LinkedHashMap<String, Rejection>()
            try {
                val json = JSONObject(prefs.getString(name, "{}") ?: "{}")
                json.keys().forEach { k ->
                    val entry = json.optJSONArray(k) ?: return@forEach
                    val typed = entry.optString(0)
                    val corrected = entry.optString(1)
                    val used = entry.optLong(2)
                    val count = if (entry.length() > 3) entry.optInt(3, 1).coerceIn(1, 100) else 1
                    clock = maxOf(clock, used)
                    if (validRejectionString(typed) && validRejectionString(corrected) && key(typed) != key(corrected)) {
                        map[k] = Rejection(typed, corrected, used, count)
                    }
                }
            } catch (_: JSONException) {
                // A damaged list starts over rather than breaking typing.
            }
            return map
        }

        private fun validRejectionString(token: String) =
            token.length in 1..32 && token.none(Char::isDigit) && token.none(Char::isWhitespace)

        private fun rejectionKey(
            typed: String,
            corrected: String,
        ) = "${key(typed)}\t${key(corrected)}"

        /** Warm the in-memory tables for [language] off the main thread so the first keystroke does not parse JSON. */
        fun preload(language: Language) {
            synchronized(lock) {
                words(language)
                pairs(language)
                rejections(language)
            }
        }

        /** Records [word], and that it followed [previous] when the two sit in one sentence. */
        fun record(
            word: String,
            previous: String?,
            language: Language,
        ) {
            synchronized(lock) {
                if (!pairable(word)) return
                val wordKey = key(word)
                if (word.length >= 2) {
                    bumpWord(words(language), wordKey, word)
                    dirtyWords.add(language)
                }
                // Single letters still pair: "I" → "am", "a" → "lot".
                if (previous != null && pairable(previous)) {
                    bumpPair(pairs(language), key(previous), wordKey, word)
                    dirtyPairs.add(language)
                }
            }
        }

        private fun pairable(word: String) = word.length in 1..32 && word.none(Char::isDigit)

        private fun bumpWord(
            map: TreeMap<String, Word>,
            k: String,
            display: String,
        ) {
            val now = nowMillis().coerceAtLeast(0L)
            val entry = map.getOrPut(k) { Word(display, 0, 0, now) }
            entry.display = display
            entry.count = (entry.count + 1).coerceAtMost(1_000)
            entry.used = ++clock
            while (map.size > LIMIT) {
                // Drop the least-used, oldest entries first.
                var minKey: String? = null
                var minWord: Word? = null
                for ((entryKey, word) in map) {
                    if (minWord == null || isLessUsed(word, minWord)) {
                        minKey = entryKey
                        minWord = word
                    }
                }
                if (minKey == null) break
                map.remove(minKey)
            }
        }

        private fun bumpPair(
            table: PairTable,
            prevKey: String,
            nextKey: String,
            display: String,
        ) {
            val now = nowMillis().coerceAtLeast(0L)
            val followers = table.byPrev.getOrPut(prevKey) { LinkedHashMap() }
            var entry = followers[nextKey]
            if (entry == null) {
                entry = Word(display, 0, 0, now)
                followers[nextKey] = entry
                table.size++
            }
            entry.display = display
            entry.count = (entry.count + 1).coerceAtMost(1_000)
            entry.used = ++clock
            while (table.size > PAIR_LIMIT) {
                // Drop the least-used, oldest entries first.
                table.removeMin()
            }
        }

        fun reject(
            typed: String,
            corrected: String,
            language: Language,
            weight: Int = 1,
        ) {
            synchronized(lock) {
                if (!validRejectionString(typed) || !validRejectionString(corrected)) return
                val kTyped = key(typed)
                val kCorrected = key(corrected)
                if (kTyped == kCorrected) return

                val k = rejectionKey(typed, corrected)
                val map = rejections(language)
                val existing = map[k]
                if (existing != null) {
                    existing.count = (existing.count + weight.coerceAtLeast(1)).coerceAtMost(100)
                    existing.used = ++clock
                } else {
                    map[k] = Rejection(typed, corrected, ++clock, weight.coerceIn(1, 100))
                }
                while (map.size > REJECTION_LIMIT) {
                    var oldestKey: String? = null
                    var oldestUsed = Long.MAX_VALUE
                    for ((entryKey, rej) in map) {
                        if (oldestKey == null || rej.used < oldestUsed) {
                            oldestKey = entryKey
                            oldestUsed = rej.used
                        }
                    }
                    if (oldestKey == null) break
                    map.remove(oldestKey)
                }
                dirtyRejections.add(language)
            }
        }

        fun rejects(
            typed: String,
            corrected: String,
            language: Language,
            minCount: Int = 1,
        ): Boolean =
            synchronized(lock) {
                if (!validRejectionString(typed) || !validRejectionString(corrected)) return false
                val kTyped = key(typed)
                val kCorrected = key(corrected)
                if (kTyped == kCorrected) return false
                (rejections(language)[rejectionKey(typed, corrected)]?.count ?: 0) >= minCount
            }

        /**
         * One-time migration per language: removes lowercase OOV typo words (and matching pairs/rejections)
         * poisoned before passive-learning and undo guards were introduced. Capitalized names are left untouched.
         */
        fun pruneLikelyTyposOnce(
            language: Language,
            isLikelyTypo: (String) -> Boolean,
        ): Int =
            synchronized(lock) {
                val marker = "$TYPO_PRUNE_MARKER_PREFIX${language.code}"
                val doneVersion =
                    try {
                        JSONObject(prefs.getString(marker, "{}") ?: "{}").optInt("v", 0)
                    } catch (_: JSONException) {
                        0
                    }
                if (doneVersion >= TYPO_PRUNE_VERSION) return 0
                val removed = pruneLikelyTyposLocked(language, isLikelyTypo)
                val edit = prefs.edit().putString(marker, JSONObject().put("v", TYPO_PRUNE_VERSION).toString())
                if (dirtyWords.remove(language)) {
                    loaded[language]?.let { edit.putString(pref(language), jsonWords(it)) }
                }
                if (dirtyPairs.remove(language)) {
                    loadedPairs[language]?.let { edit.putString(pairPref(language), jsonPairs(it)) }
                }
                if (dirtyRejections.remove(language)) {
                    loadedRejections[language]?.let { edit.putString(rejectionPref(language), jsonRejections(it)) }
                }
                edit.apply()
                removed
            }

        private fun pruneLikelyTyposLocked(
            language: Language,
            isLikelyTypo: (String) -> Boolean,
        ): Int {
            var removed = 0
            val wordMap = words(language)
            val pairTable = pairs(language)
            val badWordKeys = ArrayList<String>()
            for ((k, w) in wordMap) {
                if (w.display.isNotEmpty() && !w.display.first().isUpperCase() && isLikelyTypo(w.display)) {
                    badWordKeys.add(k)
                }
            }
            for (k in badWordKeys) {
                if (wordMap.remove(k) != null) {
                    removed++
                    dirtyWords.add(language)
                    if (pairTable.removeWord(k)) dirtyPairs.add(language)
                    if (removeRejectionsTypedAs(k, language)) dirtyRejections.add(language)
                }
            }
            val rejIter = rejections(language).entries.iterator()
            while (rejIter.hasNext()) {
                val rej = rejIter.next().value
                if (rej.typed.isNotEmpty() && !rej.typed.first().isUpperCase() && isLikelyTypo(rej.typed)) {
                    rejIter.remove()
                    removed++
                    dirtyRejections.add(language)
                }
            }
            return removed
        }

        fun acceptCorrection(
            typed: String,
            corrected: String,
            language: Language,
        ) {
            synchronized(lock) {
                if (!validRejectionString(typed) || !validRejectionString(corrected)) return
                val kTyped = key(typed)
                val kCorrected = key(corrected)
                if (kTyped == kCorrected) return
                val map = rejections(language)
                if (map.remove(rejectionKey(typed, corrected)) != null) {
                    dirtyRejections.add(language)
                }
            }
        }

        /** Words the user has typed after [previous] at least twice, with how often; most used first. */
        fun next(
            previous: String,
            language: Language,
        ): Map<String, Int> =
            synchronized(lock) {
                if (previous.isEmpty()) return emptyMap()
                val followers = pairs(language).byPrev[key(previous)] ?: return emptyMap()
                topTrusted(followers.values)
            }

        /** A word typed often enough that auto-correction should leave it alone. */
        fun knows(
            word: String,
            language: Language,
        ): Boolean = synchronized(lock) { (words(language)[key(word)]?.count ?: 0) >= TRUSTED }

        /** Trusted learned words longer than [typed] that start with it, with how often they were typed. */
        fun completions(
            typed: String,
            language: Language,
        ): Map<String, Int> =
            synchronized(lock) {
                if (typed.isEmpty()) return emptyMap()
                val prefix = key(typed)
                // TreeMap order keeps all keys strictly longer than prefix with the same prefix contiguous.
                val tail = words(language).tailMap(prefix, false)
                val top = ArrayList<Word>(TOP_LIMIT)
                for ((k, w) in tail) {
                    if (!k.startsWith(prefix)) break
                    if (w.count >= TRUSTED) insertTop(top, w)
                }
                if (top.isEmpty()) return emptyMap()
                val result = LinkedHashMap<String, Int>(top.size)
                for (w in top) result[w.display] = w.count
                result
            }

        /** All learned words of [language], most used first (count desc, then most recent). A copy, safe to hold. */
        fun snapshot(language: Language): List<Entry> =
            synchronized(lock) {
                val list = ArrayList(words(language).values)
                list.sortWith { a, b ->
                    val cmp = b.count.compareTo(a.count)
                    if (cmp != 0) cmp else b.used.compareTo(a.used)
                }
                list.map { Entry(it.display, it.count, it.count >= TRUSTED) }
            }

        /** Forget [word]: the word, every pair with it as prev or next, and rejections typed as it. False if absent. */
        fun remove(
            word: String,
            language: Language,
        ): Boolean =
            synchronized(lock) {
                val k = key(word)
                if (words(language).remove(k) == null) return false
                dirtyWords.add(language)
                if (pairs(language).removeWord(k)) dirtyPairs.add(language)
                if (removeRejectionsTypedAs(k, language)) dirtyRejections.add(language)
                true
            }

        /** Respell [from] as [to]; merges into an existing [to]. Pairs follow; rejections typed as [from] are dropped. */
        fun rename(
            from: String,
            to: String,
            language: Language,
        ): RenameResult {
            val cleanTo = to.trim()
            if (!validEditableWord(cleanTo)) return RenameResult.INVALID
            return synchronized(lock) {
                val oldKey = key(from)
                val newKey = key(cleanTo)
                val map = words(language)
                val oldWord = map[oldKey] ?: return RenameResult.MISSING
                if (oldKey == newKey) {
                    if (oldWord.display != cleanTo) {
                        oldWord.display = cleanTo
                        dirtyWords.add(language)
                    }
                    if (pairs(language).recaseWord(oldKey, cleanTo)) dirtyPairs.add(language)
                    return RenameResult.RENAMED
                }
                map.remove(oldKey)
                val existing = map[newKey]
                val result =
                    if (existing != null) {
                        mergeWord(existing, oldWord, cleanTo)
                        RenameResult.MERGED
                    } else {
                        oldWord.display = cleanTo
                        map[newKey] = oldWord
                        RenameResult.RENAMED
                    }
                dirtyWords.add(language)
                if (pairs(language).renameWord(oldKey, newKey, cleanTo)) dirtyPairs.add(language)
                if (removeRejectionsTypedAs(oldKey, language)) dirtyRejections.add(language)
                result
            }
        }

        private fun validEditableWord(word: String) = word.length in 2..32 && word.none(Char::isDigit) && word.none(Char::isWhitespace)

        private fun removeRejectionsTypedAs(
            wordKey: String,
            language: Language,
        ): Boolean {
            var changed = false
            val iter = rejections(language).entries.iterator()
            while (iter.hasNext()) {
                if (key(iter.next().value.typed) == wordKey) {
                    iter.remove()
                    changed = true
                }
            }
            return changed
        }

        fun count(language: Language): Int = synchronized(lock) { words(language).size }

        private fun topTrusted(candidates: Collection<Word>): Map<String, Int> {
            val top = ArrayList<Word>(TOP_LIMIT)
            for (w in candidates) {
                if (w.count >= TRUSTED) insertTop(top, w)
            }
            if (top.isEmpty()) return emptyMap()
            val result = LinkedHashMap<String, Int>(top.size)
            for (w in top) result[w.display] = w.count
            return result
        }

        private fun insertTop(
            top: ArrayList<Word>,
            candidate: Word,
        ) {
            if (top.size == TOP_LIMIT && !isMoreUsed(candidate, top[TOP_LIMIT - 1])) return
            var pos = top.size
            while (pos > 0 && isMoreUsed(candidate, top[pos - 1])) pos--
            if (top.size < TOP_LIMIT) {
                top.add(pos, candidate)
            } else {
                top.add(pos, candidate)
                top.removeAt(TOP_LIMIT)
            }
        }

        fun size() = synchronized(lock) { Languages.ALL.sumOf { words(it).size } }

        fun save() {
            synchronized(lock) {
                if (dirtyWords.isEmpty() && dirtyPairs.isEmpty() && dirtyRejections.isEmpty()) return
                val edit = prefs.edit()
                for (language in dirtyWords) {
                    loaded[language]?.let { edit.putString(pref(language), jsonWords(it)) }
                }
                for (language in dirtyPairs) {
                    loadedPairs[language]?.let { edit.putString(pairPref(language), jsonPairs(it)) }
                }
                for (language in dirtyRejections) {
                    loadedRejections[language]?.let { edit.putString(rejectionPref(language), jsonRejections(it)) }
                }
                edit.apply()
                dirtyWords.clear()
                dirtyPairs.clear()
                dirtyRejections.clear()
            }
        }

        private fun jsonWords(map: Map<String, Word>): String {
            val json = JSONObject()
            map.forEach { (k, w) -> json.put(k, wordJson(w)) }
            return json.toString()
        }

        private fun jsonPairs(table: PairTable): String {
            val json = JSONObject()
            table.byPrev.forEach { (prev, followers) ->
                followers.forEach { (next, w) ->
                    json.put("$prev $next", wordJson(w))
                }
            }
            return json.toString()
        }

        private fun wordJson(w: Word): JSONArray =
            JSONArray()
                .put(w.display)
                .put(w.count)
                .put(w.used)
                .put(w.decayEpoch)

        private fun jsonRejections(map: Map<String, Rejection>): String {
            val json = JSONObject()
            map.forEach { (k, r) ->
                json.put(
                    k,
                    JSONArray()
                        .put(r.typed)
                        .put(r.corrected)
                        .put(r.used)
                        .put(r.count),
                )
            }
            return json.toString()
        }

        fun clear() {
            synchronized(lock) {
                loaded.clear()
                loadedPairs.clear()
                loadedRejections.clear()
                dirtyWords.clear()
                dirtyPairs.clear()
                dirtyRejections.clear()
                prefs.edit().clear().apply()
            }
        }

        companion object {
            @Volatile
            private var instance: UserWords? = null

            /** Process-wide shared store so the keyboard and settings mutate the same in-memory tables. */
            fun shared(context: Context): UserWords =
                instance ?: synchronized(this) {
                    instance ?: UserWords(context.applicationContext).also { instance = it }
                }

            private const val LIMIT = 3_000
            private const val PAIR_LIMIT = 5_000
            private const val REJECTION_LIMIT = 500
            private const val TRUSTED = 2
            private const val TOP_LIMIT = 6
            private const val DECAY_PERIOD_MILLIS = 14L * 24 * 60 * 60 * 1000
            private const val TYPO_PRUNE_MARKER_PREFIX = "typo_prune_v1_"
            private const val TYPO_PRUNE_VERSION = 1

            private fun mergeWord(
                target: Word,
                source: Word,
                display: String,
            ) {
                target.display = display
                target.count = (target.count + source.count).coerceAtMost(1_000)
                target.used = maxOf(target.used, source.used)
                target.decayEpoch = maxOf(target.decayEpoch, source.decayEpoch)
            }

            private fun isLessUsed(
                a: Word,
                b: Word,
            ) = a.count < b.count || (a.count == b.count && a.used < b.used)

            private fun isMoreUsed(
                a: Word,
                b: Word,
            ) = a.count > b.count || (a.count == b.count && a.used > b.used)
        }
    }
