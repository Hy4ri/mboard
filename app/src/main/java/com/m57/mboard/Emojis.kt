package com.m57.mboard

import android.content.Context
import android.graphics.Paint
import java.util.Locale

data class Emoji(
    val text: String,
    val name: String,
    val category: String = "",
)

/** Offline Unicode emoji catalogue, loaded once from the bundled asset. */
object Emojis {
    private data class Indexed(
        val emoji: Emoji,
        val nameLower: String,
        val tokens: Set<String>,
        val categoryTokens: Set<String>,
    )

    private class QueryWord(
        val raw: String,
        val stem: String?,
        val synonyms: List<List<String>>,
    )

    @Volatile private var cache: List<Emoji>? = null

    @Volatile private var index: List<Indexed>? = null

    @Volatile private var emojiTexts: Set<String> = emptySet()

    @Volatile private var exactNameMap: Map<String, String> = emptyMap()

    @Volatile private var tokenBestMap: Map<String, String> = emptyMap()

    @Volatile private var aliasBestMap: Map<String, String> = emptyMap()

    private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")

    val ready get() = cache != null

    fun cached(): List<Emoji> = cache.orEmpty()

    fun isEmoji(text: String): Boolean = text in emojiTexts

    /** Called by the service's background loader, never by the rendering path. */
    fun all(context: Context): List<Emoji> =
        cache ?: synchronized(this) {
            cache ?: context.assets.open("emoji.tsv").bufferedReader().useLines { lines ->
                val paint = Paint()
                lines
                    .mapNotNull { line ->
                        val p = line.split('\t')
                        if (p.size < 2 || !paint.hasGlyph(p[0])) {
                            null
                        } else {
                            Emoji(p[0], p[1], p.getOrElse(2) { "" })
                        }
                    }.toList()
                    .also { list ->
                        val indexed =
                            list.map {
                                Indexed(
                                    emoji = it,
                                    nameLower = normalizeSearch(it.name).lowercase(Locale.ROOT),
                                    tokens = tokenize(it.name).toSet(),
                                    categoryTokens = tokenize(it.category).toSet(),
                                )
                            }
                        val exact = HashMap<String, String>(list.size)
                        val tokenBest = HashMap<String, Emoji>(list.size * 2)
                        for (item in indexed) {
                            exact.putIfAbsent(item.emoji.name, item.emoji.text)
                            for (token in item.tokens) {
                                val prev = tokenBest[token]
                                if (prev == null || item.emoji.name.length < prev.name.length) {
                                    tokenBest[token] = item.emoji
                                }
                            }
                        }
                        val aliasBest = HashMap<String, String>(wordAliases.size)
                        for ((aliasKey, wanted) in wordAliases) {
                            val match =
                                wanted.firstNotNullOfOrNull { exact[it] }
                                    ?: indexed
                                        .filter { item -> wanted.any { it in item.tokens } }
                                        .minByOrNull { it.emoji.name.length }
                                        ?.emoji
                                        ?.text
                            if (match != null) aliasBest[aliasKey] = match
                        }
                        index = indexed
                        emojiTexts = list.mapTo(HashSet(list.size)) { it.text }
                        exactNameMap = exact
                        tokenBestMap = tokenBest.mapValues { it.value.text }
                        aliasBestMap = aliasBest
                        cache = list
                    }
            }
        }

    fun search(
        context: Context,
        query: String,
    ): List<Emoji> {
        val rawWords = tokenize(query)
        val all = cache ?: return emptyList()
        if (rawWords.isEmpty()) return if (query.isBlank()) emptyList() else all.filter { it.text == query.trim() }
        val phrase = rawWords.joinToString(" ")
        val primaryNames = if (rawWords.size == 1) primarySearchNames[phrase].orEmpty() else emptyList()
        val querySpecs =
            rawWords.map { word ->
                QueryWord(
                    raw = word,
                    stem = if (word.length >= 4 && word.endsWith("e")) word.dropLast(1) else null,
                    synonyms = tokenizedSearchAliases[word].orEmpty(),
                )
            }

        data class Scored(
            val emoji: Emoji,
            val tier: Int,
            val detail: Int,
            val nameLength: Int,
        )

        val results = ArrayList<Scored>()
        for (item in index.orEmpty()) {
            var maxWordScore = 0
            var sumWordScore = 0
            var matched = true
            for (spec in querySpecs) {
                val score = scoreWord(item, spec)
                if (score < 0) {
                    matched = false
                    break
                }
                if (score > maxWordScore) maxWordScore = score
                sumWordScore += score
            }
            if (!matched) continue

            val primaryIdx = primaryNames.indexOf(item.nameLower)
            val baseTier =
                when {
                    item.nameLower == phrase -> 0
                    primaryIdx >= 0 -> 1
                    item.nameLower.startsWith(phrase) -> 2
                    maxWordScore == 0 -> 3
                    maxWordScore == 1 -> 4
                    maxWordScore == 2 -> 5
                    maxWordScore == 3 -> 6
                    else -> 7
                }
            val skinPenalty = if ("skin tone" in item.nameLower && "skin" !in phrase) 10 else 0
            val detail = if (primaryIdx >= 0) primaryIdx else sumWordScore
            results.add(Scored(item.emoji, baseTier + skinPenalty, detail, item.emoji.name.length))
        }
        results.sortWith(compareBy<Scored>({ it.tier }, { it.detail }, { it.nameLength }))
        return results.map { it.emoji }
    }

    private fun scoreWord(
        item: Indexed,
        spec: QueryWord,
    ): Int {
        val raw = spec.raw
        if (raw in item.tokens) return 0
        if (item.tokens.any { it.startsWith(raw) }) return 1
        if (spec.synonyms.any { syn -> syn.all { token -> token in item.tokens } }) return 2
        if (spec.synonyms.any { syn -> syn.all { token -> token.length >= 4 && item.tokens.any { it.startsWith(token) } } }) return 2
        if (spec.stem != null && item.tokens.any { it.startsWith(spec.stem) }) return 3
        if (raw.length >= 4 && raw in item.nameLower) return 3
        if (item.categoryTokens.any { it.startsWith(raw) }) return 4
        if (spec.synonyms.any { syn -> syn.size == 1 && item.categoryTokens.any { it.startsWith(syn[0]) } }) return 4
        return -1
    }

    /** Best emoji for a whole typed word ("fire" -> 🔥), or null. Exact names win, then the shortest name. */
    fun forWord(word: String): String? {
        if (cache == null) return null
        val key = tokenize(word).singleOrNull() ?: return null
        // Short words only match through an explicit alias ("ok"), never by loose name tokens.
        if ((key.length < 3 && key !in wordAliases) || key.all { it.isDigit() }) return null
        if (key in wordAliases) return aliasBestMap[key]
        return exactNameMap[key] ?: tokenBestMap[key]
    }

    private fun tokenize(value: String): List<String> =
        normalizeSearch(value)
            .lowercase(Locale.ROOT)
            .split(NON_WORD)
            .filter { it.isNotEmpty() }

    private fun normalizeSearch(value: String): String =
        buildString(value.length) {
            value.forEach { char ->
                when (char) {
                    in '\u064B'..'\u065F', '\u0670', '\u0640', in '\u06D6'..'\u06ED' -> Unit
                    'أ', 'إ', 'آ', 'ٱ' -> append('ا')
                    'ى' -> append('ي')
                    else -> append(char)
                }
            }
        }

    // Conservative aliases for inline word-to-emoji suggestions (forWord).
    private val wordAliases =
        mapOf(
            "حب" to listOf("heart", "love"),
            "قلب" to listOf("heart"),
            "ضحك" to listOf("laugh", "smile"),
            "حزين" to listOf("sad", "cry"),
            "نار" to listOf("fire"),
            "ورد" to listOf("rose", "flower"),
            "كلب" to listOf("dog"),
            "قط" to listOf("cat"),
            "فرح" to listOf("joy", "smile"),
            "بكاء" to listOf("cry"),
            "نجمة" to listOf("star"),
            "ماء" to listOf("water"),
            "طعام" to listOf("food"),
            "بيت" to listOf("house"),
            "happy" to listOf("happy", "grinning", "smiling"),
            "sad" to listOf("sad", "crying", "frowning", "disappointed"),
            "laugh" to listOf("laugh", "joy", "rolling"),
            "coffee" to listOf("coffee", "beverage"),
            "قهوة" to listOf("coffee", "beverage"),
            // Exact emoji names for common chat words, used by emoji suggestions.
            "love" to listOf("red heart"),
            "lol" to listOf("face with tears of joy"),
            "haha" to listOf("face with tears of joy"),
            "ok" to listOf("ok hand"),
            "okay" to listOf("ok hand"),
            "thanks" to listOf("folded hands"),
            "please" to listOf("folded hands"),
            "cool" to listOf("smiling face with sunglasses"),
            "party" to listOf("party popper"),
            "kiss" to listOf("face blowing a kiss"),
            "شكرا" to listOf("folded hands"),
            "هههه" to listOf("face with tears of joy"),
        ).mapKeys { normalizeSearch(it.key) }

    // Preferred exact emoji names promoted to the top of search results for common short queries.
    private val primarySearchNames: Map<String, List<String>> =
        mapOf(
            "love" to listOf("red heart", "smiling face with hearts", "smiling face with heart-eyes"),
            "heart" to listOf("red heart", "sparkling heart", "beating heart"),
            "smile" to listOf("smiling face with smiling eyes", "grinning face", "slightly smiling face"),
            "happy" to listOf("smiling face with smiling eyes", "grinning face", "beaming face with smiling eyes"),
            "laugh" to listOf("face with tears of joy", "rolling on the floor laughing"),
            "lol" to listOf("face with tears of joy", "rolling on the floor laughing"),
            "haha" to listOf("face with tears of joy", "rolling on the floor laughing"),
            "lmao" to listOf("rolling on the floor laughing", "face with tears of joy"),
            "cry" to listOf("loudly crying face", "crying face"),
            "sob" to listOf("loudly crying face", "crying face"),
            "sad" to listOf("crying face", "pensive face", "disappointed face", "frowning face"),
            "angry" to listOf("angry face", "enraged face", "face with steam from nose"),
            "mad" to listOf("angry face", "enraged face", "face with steam from nose"),
            "ok" to listOf("ok hand", "ok button"),
            "okay" to listOf("ok hand", "ok button"),
            "yes" to listOf("thumbs up", "check mark button"),
            "no" to listOf("thumbs down", "cross mark", "prohibited"),
            "thanks" to listOf("folded hands"),
            "please" to listOf("folded hands", "pleading face"),
            "pray" to listOf("folded hands"),
            "cool" to listOf("smiling face with sunglasses", "cool button"),
            "party" to listOf("partying face", "party popper"),
            "kiss" to listOf("face blowing a kiss", "kiss mark"),
            "dead" to listOf("skull", "face with crossed-out eyes"),
            "poop" to listOf("pile of poo"),
            "shit" to listOf("pile of poo"),
            "100" to listOf("hundred points"),
            "coffee" to listOf("hot beverage"),
            "blush" to listOf("smiling face with smiling eyes", "flushed face"),
            "devil" to listOf("smiling face with horns", "angry face with horns"),
            "angel" to listOf("smiling face with halo", "baby angel"),
            "sick" to listOf("face with thermometer", "nauseated face", "face vomiting"),
            "usa" to listOf("flag: united states"),
            "us" to listOf("flag: united states"),
            "uk" to listOf("flag: united kingdom"),
            "palestine" to listOf("flag: palestinian territories"),
            "jordan" to listOf("flag: jordan"),
            "شكرا" to listOf("folded hands"),
            "هههه" to listOf("face with tears of joy", "rolling on the floor laughing"),
            "حب" to listOf("red heart", "smiling face with hearts"),
            "قلب" to listOf("red heart"),
            "بكاء" to listOf("loudly crying face", "crying face"),
            "فلسطين" to listOf("flag: palestinian territories"),
            "الاردن" to listOf("flag: jordan"),
            "اردن" to listOf("flag: jordan"),
        ).mapKeys { normalizeSearch(it.key) }

    // Broad English + Arabic search synonyms (each entry can be single-word or multi-word).
    private val searchAliases: Map<String, List<String>> =
        mapOf(
            "love" to listOf("red heart", "heart", "hearts", "kiss"),
            "crush" to listOf("heart-eyes", "smiling face with hearts", "heart"),
            "smile" to listOf("smiling", "grinning", "beaming"),
            "happy" to listOf("smiling", "grinning", "beaming", "joy", "partying"),
            "laugh" to listOf("laughing", "tears of joy", "rolling on the floor", "squinting"),
            "lol" to listOf("tears of joy", "rolling on the floor", "laughing"),
            "haha" to listOf("tears of joy", "rolling on the floor", "laughing"),
            "lmao" to listOf("rolling on the floor", "tears of joy"),
            "rofl" to listOf("rolling on the floor", "tears of joy"),
            "cry" to listOf("crying", "tears", "smiling face with tear"),
            "sob" to listOf("loudly crying", "crying", "tears"),
            "sad" to listOf("crying", "frowning", "disappointed", "pensive", "pleading", "broken heart"),
            "angry" to listOf("angry", "enraged", "steam from nose", "symbols on mouth", "pouting"),
            "mad" to listOf("angry", "enraged", "steam from nose", "symbols on mouth"),
            "furious" to listOf("enraged", "angry", "steam from nose"),
            "kiss" to listOf("kiss", "kissing"),
            "blush" to listOf("smiling face with smiling eyes", "flushed", "smiling face"),
            "shy" to listOf("flushed", "peeking", "smiling face with smiling eyes"),
            "wink" to listOf("winking"),
            "cool" to listOf("sunglasses", "cool"),
            "devil" to listOf("horns"),
            "evil" to listOf("horns", "imp"),
            "angel" to listOf("halo", "angel"),
            "sick" to listOf("thermometer", "nauseated", "vomiting", "sneezing", "medical mask", "head-bandage"),
            "ill" to listOf("thermometer", "nauseated", "vomiting", "medical mask"),
            "vomit" to listOf("vomiting", "nauseated"),
            "sleep" to listOf("sleeping", "sleepy", "zzz", "bed"),
            "tired" to listOf("tired", "weary", "yawning", "sleepy", "exhaling"),
            "dead" to listOf("skull", "crossed-out eyes", "coffin"),
            "shock" to listOf("astonished", "exploding head", "screaming", "open mouth", "flushed"),
            "omg" to listOf("astonished", "screaming", "exploding head", "open mouth"),
            "wow" to listOf("star-struck", "astonished", "open mouth"),
            "surprised" to listOf("astonished", "hushed", "open mouth", "flushed"),
            "scared" to listOf("fearful", "screaming", "anxious"),
            "fear" to listOf("fearful", "screaming", "anxious"),
            "nervous" to listOf("grimacing", "anxious", "sweat"),
            "awkward" to listOf("grimacing", "sweat", "upside-down"),
            "sus" to listOf("raised eyebrow", "monocle", "unamused", "eyes"),
            "hmm" to listOf("thinking", "raised eyebrow", "monocle"),
            "think" to listOf("thinking"),
            "hug" to listOf("hugging", "people hugging"),
            "hot" to listOf("hot face", "fire", "pepper"),
            "cold" to listOf("cold face", "snowflake", "snowman"),
            "bored" to listOf("unamused", "expressionless", "rolling eyes", "yawning"),
            "annoyed" to listOf("unamused", "rolling eyes", "weary"),
            "beg" to listOf("pleading", "folded hands"),
            "salute" to listOf("saluting"),
            "shrug" to listOf("shrugging"),
            "facepalm" to listOf("facepalming"),
            "peek" to listOf("peeking"),
            "ok" to listOf("ok hand", "ok button", "thumbs up"),
            "okay" to listOf("ok hand", "ok button", "thumbs up"),
            "yes" to listOf("thumbs up", "check mark"),
            "yep" to listOf("thumbs up", "check mark"),
            "no" to listOf("thumbs down", "cross mark", "prohibited", "gesturing no"),
            "nope" to listOf("thumbs down", "cross mark", "gesturing no"),
            "thanks" to listOf("folded hands"),
            "thank" to listOf("folded hands"),
            "please" to listOf("folded hands", "pleading face"),
            "pray" to listOf("folded hands", "prayer"),
            "clap" to listOf("clapping"),
            "applause" to listOf("clapping"),
            "wave" to listOf("waving hand", "water wave"),
            "hi" to listOf("waving hand"),
            "hello" to listOf("waving hand"),
            "bye" to listOf("waving hand"),
            "peace" to listOf("victory hand", "peace symbol", "dove"),
            "flex" to listOf("flexed biceps"),
            "strong" to listOf("flexed biceps"),
            "muscle" to listOf("flexed biceps"),
            "punch" to listOf("oncoming fist", "boxing glove"),
            "deal" to listOf("handshake"),
            "lit" to listOf("fire", "hundred points"),
            "100" to listOf("hundred points"),
            "done" to listOf("check mark"),
            "wrong" to listOf("cross mark"),
            "alert" to listOf("warning", "police car light", "bell"),
            "poop" to listOf("pile of poo"),
            "shit" to listOf("pile of poo"),
            "king" to listOf("crown", "prince"),
            "queen" to listOf("crown", "princess"),
            "party" to listOf("partying", "party popper", "confetti"),
            "celebrate" to listOf("party popper", "confetti", "partying", "raising hands", "clinking"),
            "birthday" to listOf("birthday cake", "party popper", "balloon", "wrapped gift"),
            "gift" to listOf("wrapped gift"),
            "song" to listOf("musical", "microphone", "headphone"),
            "cash" to listOf("dollar banknote", "money", "banknote"),
            "rich" to listOf("money-mouth", "money bag", "dollar", "gem"),
            "coffee" to listOf("hot beverage", "coffee"),
            "eat" to listOf("fork and knife", "food"),
            "burger" to listOf("hamburger"),
            "home" to listOf("house"),
            "call" to listOf("telephone", "mobile phone", "call me"),
            "phone" to listOf("mobile phone", "telephone"),
            "computer" to listOf("laptop", "desktop computer"),
            "idea" to listOf("light bulb"),
            "bulb" to listOf("light bulb"),
            "win" to listOf("trophy", "medal", "crown"),
            "usa" to listOf("united states"),
            "us" to listOf("united states"),
            "america" to listOf("united states"),
            "uk" to listOf("united kingdom"),
            "britain" to listOf("united kingdom"),
            "palestine" to listOf("palestinian territories"),
            "uae" to listOf("united arab emirates"),
            "ksa" to listOf("saudi arabia"),
            // Arabic search synonyms
            "حب" to listOf("red heart", "heart", "love"),
            "قلب" to listOf("red heart", "heart"),
            "ضحك" to listOf("tears of joy", "rolling on the floor", "laughing", "grinning"),
            "هههه" to listOf("tears of joy", "rolling on the floor", "laughing"),
            "حزين" to listOf("crying", "pensive", "disappointed", "frowning", "sad"),
            "زعل" to listOf("pouting", "frowning", "disappointed", "crying"),
            "بكاء" to listOf("loudly crying", "crying", "tears", "smiling face with tear"),
            "دموع" to listOf("loudly crying", "crying", "tears"),
            "نار" to listOf("fire"),
            "ورد" to listOf("rose", "flower", "bouquet"),
            "وردة" to listOf("rose", "flower"),
            "كلب" to listOf("dog"),
            "قط" to listOf("cat"),
            "قطة" to listOf("cat"),
            "فرح" to listOf("tears of joy", "grinning", "smiling", "partying"),
            "سعيد" to listOf("smiling", "grinning", "beaming"),
            "ابتسامة" to listOf("smiling", "grinning"),
            "نجمة" to listOf("star"),
            "ماء" to listOf("water", "droplet"),
            "طعام" to listOf("food", "fork and knife"),
            "اكل" to listOf("food", "fork and knife"),
            "بيت" to listOf("house"),
            "قهوة" to listOf("hot beverage", "coffee"),
            "شاي" to listOf("teacup", "teapot"),
            "شكرا" to listOf("folded hands"),
            "عصب" to listOf("angry", "enraged", "steam from nose"),
            "غضب" to listOf("angry", "enraged", "steam from nose"),
            "معصب" to listOf("angry", "enraged", "steam from nose"),
            "نوم" to listOf("sleeping", "sleepy", "zzz", "bed"),
            "نعسان" to listOf("sleepy", "yawning", "sleeping"),
            "تعبان" to listOf("tired", "weary", "exhaling"),
            "مريض" to listOf("thermometer", "nauseated", "vomiting", "medical mask"),
            "بوسة" to listOf("blowing a kiss", "kiss"),
            "قبلة" to listOf("blowing a kiss", "kiss"),
            "حفلة" to listOf("partying", "party popper", "confetti"),
            "عيد" to listOf("party popper", "birthday cake", "balloon", "wrapped gift"),
            "فلوس" to listOf("money", "dollar", "banknote"),
            "مصاري" to listOf("money", "dollar", "banknote"),
            "سيارة" to listOf("automobile", "car"),
            "شمس" to listOf("sun"),
            "قمر" to listOf("moon"),
            "مطر" to listOf("rain", "umbrella"),
            "علم" to listOf("flag"),
            "الاردن" to listOf("jordan"),
            "اردن" to listOf("jordan"),
            "فلسطين" to listOf("palestinian territories"),
            "صح" to listOf("check mark", "thumbs up"),
            "غلط" to listOf("cross mark", "thumbs down"),
            "موت" to listOf("skull", "crossed-out eyes"),
            "جمجمة" to listOf("skull"),
            "شبح" to listOf("ghost"),
            "تاج" to listOf("crown"),
            "تصفيق" to listOf("clapping"),
            "صلاة" to listOf("folded hands", "mosque", "prayer"),
            "دعاء" to listOf("folded hands"),
            "سلام" to listOf("waving hand", "peace"),
            "وداع" to listOf("waving hand"),
            "موسيقى" to listOf("musical", "headphone"),
            "هدية" to listOf("wrapped gift"),
            "كيك" to listOf("cake"),
            "بيتزا" to listOf("pizza"),
            "جوال" to listOf("mobile phone"),
            "هاتف" to listOf("telephone", "mobile phone"),
            "قفل" to listOf("locked", "lock"),
            "مفتاح" to listOf("key"),
            "فكرة" to listOf("light bulb"),
            "كرة" to listOf("ball", "soccer"),
            "كاس" to listOf("trophy"),
        ).mapKeys { normalizeSearch(it.key) }

    private val tokenizedSearchAliases: Map<String, List<List<String>>> =
        searchAliases.mapValues { (_, list) -> list.map { tokenize(it) }.filter { it.isNotEmpty() } }
}
