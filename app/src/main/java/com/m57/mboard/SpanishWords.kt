package com.m57.mboard

import java.util.Locale

/** Spanish typing vocabulary rules: deliberate chat words, accent/homograph confusions, and split/typo tables. */
object SpanishWords {
    private val CONFUSION_GROUPS =
        listOf(
            listOf("esta", "está", "ésta"),
            listOf("estas", "estás", "éstas"),
            listOf("este", "esté", "éste"),
            listOf("mas", "más"),
            listOf("si", "sí"),
            listOf("tu", "tú"),
            listOf("el", "él"),
            listOf("mi", "mí"),
            listOf("te", "té"),
            listOf("de", "dé"),
            listOf("se", "sé"),
            listOf("que", "qué"),
            listOf("como", "cómo"),
            listOf("cuando", "cuándo"),
            listOf("donde", "dónde"),
            listOf("quien", "quién"),
            listOf("cual", "cuál"),
            listOf("cuanto", "cuánto"),
            listOf("solo", "sólo"),
            listOf("aun", "aún"),
            listOf("porque", "porqué"),
            listOf("ano", "año"),
            listOf("papa", "papá"),
        )

    /** Real-word accent/homograph confusions offered as context-ranked strip suggestions, never auto-replaced. */
    val CONFUSIONS: Map<String, List<String>> =
        buildMap {
            for (group in CONFUSION_GROUPS) {
                for (word in group) {
                    put(word.lowercase(Locale.ROOT), group.filter { it != word })
                }
            }
        }

    /** Deliberate Spanish chat/slang words that must never be auto-corrected. */
    val KEEP_TYPED: Set<String> =
        setOf(
            "jaja",
            "jajaja",
            "jajajaja",
            "xd",
            "ok",
            "porfa",
            "ntp",
            "tqm",
            "wey",
            "bro",
        )

    /** Single-letter Spanish words allowed as the left half of a missed-space split. */
    val SPLIT_SINGLE_WORDS: Set<String> = setOf("a", "e", "o", "u", "y")

    /** Valid 2-letter halves for Spanish missed-space splits. */
    val SPLIT_SHORT_WORDS: Set<String> =
        setOf(
            "de",
            "la",
            "el",
            "en",
            "es",
            "un",
            "no",
            "se",
            "lo",
            "le",
            "me",
            "te",
            "su",
            "mi",
            "tu",
            "si",
            "al",
            "ya",
            "ni",
            "ha",
            "he",
            "va",
            "ir",
            "os",
            "ti",
            "yo",
            "vi",
            "ve",
            "di",
            "sí",
            "él",
            "tú",
            "mí",
            "sé",
            "dé",
            "té",
        )

    /** Bounded Spanish phonetic and horizontal QWERTY first-letter confusion buckets (max 3 scanned). */
    val FIRST_LETTER_CONFUSIONS: Map<Char, List<Char>> =
        mapOf(
            'a' to listOf('e', 'o', 's'),
            'b' to listOf('v', 'n', 'g'),
            'c' to listOf('s', 'z', 'k'),
            'd' to listOf('s', 'f', 't'),
            'e' to listOf('i', 'a', 'r'),
            'f' to listOf('g', 'd', 'r'),
            'g' to listOf('j', 'f', 'h'),
            'h' to listOf('g', 'j', 'n'),
            'i' to listOf('e', 'y', 'o'),
            'j' to listOf('g', 'h', 'k'),
            'k' to listOf('c', 'q', 'j'),
            'l' to listOf('y', 'k', 'ñ'),
            'm' to listOf('n', 'b'),
            'n' to listOf('ñ', 'm', 'b'),
            'ñ' to listOf('n', 'l'),
            'o' to listOf('a', 'u', 'p'),
            'p' to listOf('o', 'l', 'b'),
            'q' to listOf('k', 'w', 'c'),
            'r' to listOf('w', 't', 'e'),
            's' to listOf('c', 'z', 'a'),
            't' to listOf('r', 'y', 'd'),
            'u' to listOf('o', 'i', 'y'),
            'v' to listOf('b', 'c', 'f'),
            'w' to listOf('r', 'q', 'e'),
            'x' to listOf('z', 'c', 's'),
            'y' to listOf('l', 'i', 'u'),
            'z' to listOf('s', 'c', 'x'),
        )

    /** Low-cost non-adjacent letter substitution pairs (n <-> ñ). */
    val LETTER_PAIRS: Map<Char, Char> = mapOf('n' to 'ñ', 'ñ' to 'n')
}
