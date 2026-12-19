package com.m57.mboard

/** The text field as the controller sees it: the Android adapter wraps an InputConnection, the bench a string. */
interface EditorPort {
    val connected: Boolean

    fun hasSelection(): Boolean

    /** Up to [count] chars before the caret, or null when the editor hides its text. */
    fun textBefore(count: Int): String?

    fun textAfter(count: Int): String?

    /** Single-IPC read of surrounding text and selection state when supported by the editor. */
    fun surroundingText(
        beforeLength: Int,
        afterLength: Int,
    ): StripPlanner.EditorText {
        if (!connected) return StripPlanner.EditorText(null, null, hasEditor = false)
        if (hasSelection()) return StripPlanner.EditorText(null, null, hasSelection = true)
        val after = textAfter(afterLength)
        val before = if (after != null) textBefore(beforeLength) else null
        return StripPlanner.EditorText(before, after)
    }

    /** Insert [text]; the caret ends after it, or before it when [caretAfter] is false. */
    fun commit(
        text: String,
        caretAfter: Boolean = true,
    ): Boolean

    /** Replace the active composing region (or insert at the caret) with [text] and keep it composing. */
    fun setComposing(text: String): Boolean

    /** Leave any active composing text as committed text without moving the caret. */
    fun finishComposing(): Boolean

    fun deleteSurrounding(
        before: Int,
        after: Int,
    ): Boolean

    fun beginBatch()

    fun endBatch()
}

/**
 * Pure-Kotlin editor logic shared by [MboardService] and the desktop bench: composing-word tracking,
 * auto-correct before a separator, picked-word replacement, the pick-owned trailing space,
 * double-space period and undo of a correction. Everything it changes goes through [EditorPort];
 * decisions come from [StripPlanner].
 */
class InputController(
    private val port: EditorPort,
    private val planner: StripPlanner,
    private val predictionTrail: PredictionTrail,
    private val rejectedCorrections: MutableSet<String>,
    private val host: Host,
) {
    interface Host {
        val language: Language

        /** Autocorrect applies only on the active letters layout. */
        val autoCorrectActive: Boolean
        val doubleSpacePeriod: Boolean

        /** Whether the word being typed should be kept as a composing span in the current field. */
        val composingEnabled: Boolean

        fun policy(): StripPlanner.StripPolicy

        fun learningAllowed(): Boolean

        fun now(): Long
    }

    /** Typed word before the cursor replaced by auto-correction; backspace right after restores it. */
    data class Correction(
        val original: String,
        val corrected: String,
        val separator: String,
    )

    /** Outcome of a separator key: an auto-correction applied atomically and/or a double-space period. */
    data class SeparatorOutcome(
        val correction: Correction? = null,
        val doubleSpacePeriod: Boolean = false,
    )

    var lastCorrection: Correction? = null
        private set
    private var pendingUndo: Correction? = null
    private var pendingUndoRejection: String? = null
    private var lastSpace = 0L

    private fun clearPendingUndo(keepRejection: Boolean = false) {
        if (!keepRejection) {
            pendingUndoRejection?.let { rejectedCorrections.remove(it) }
        }
        pendingUndoRejection = null
        pendingUndo = null
    }

    private var pickedSpaceTail: String? = null
    private var trackedToken = ""
    private var trackedContextWords = emptyList<String>()
    private val trackedTouches = mutableListOf<TouchSample?>()

    fun forgetTouchEvidence() {
        trackedToken = ""
        trackedContextWords = emptyList()
        trackedTouches.clear()
    }

    /** Drop the last tracked tap sample on single-character backspace while keeping earlier taps intact. */
    fun popTouchEvidence() {
        if (trackedToken.isEmpty() || trackedTouches.isEmpty()) {
            forgetTouchEvidence()
            return
        }
        val cut = trackedToken.offsetByCodePoints(trackedToken.length, -1)
        trackedToken = trackedToken.substring(0, cut)
        trackedTouches.removeAt(trackedTouches.lastIndex)
        if (trackedToken.isEmpty()) {
            trackedContextWords = emptyList()
            trackedTouches.clear()
        }
    }

    private fun matchesTrackedToken(context: StripPlanner.CaretContext): Boolean =
        trackedToken.isNotEmpty() && context.suffix.isEmpty() && context.prefix == trackedToken &&
            context.contextWords == trackedContextWords

    fun touchSamples(context: StripPlanner.CaretContext): List<TouchSample?> =
        if (matchesTrackedToken(context)) trackedTouches.toList() else emptyList()

    private var composingWord = ""
    private var composingConfirmed = false
    var composingBroken = false
        private set

    private val useComposing: Boolean get() = host.composingEnabled && !composingBroken

    fun context(): StripPlanner.CaretContext = planner.context(readText())

    fun readText(): StripPlanner.EditorText = port.surroundingText(StripPlanner.CONTEXT_CHARS, StripPlanner.MAX_WORD_CHARS + 1)

    /** The editor or field changed under us: nothing pending refers to the old text. */
    fun reset(clearFallback: Boolean = false) {
        forgetTouchEvidence()
        pickedSpaceTail = null
        lastCorrection = null
        clearPendingUndo(keepRejection = false)
        composingWord = ""
        composingConfirmed = false
        if (clearFallback) composingBroken = false
    }

    /** Commit any active composing word in place before a non-letter action, panel switch, or input end. */
    fun finishComposing() {
        if (composingWord.isNotEmpty()) {
            composingWord = ""
            composingConfirmed = false
            port.finishComposing()
        }
    }

    fun forgetPickedSpace() {
        pickedSpaceTail = null
    }

    fun forgetSpace() {
        lastSpace = 0L
    }

    fun forgetCorrection() {
        lastCorrection = null
    }

    /**
     * Selection and candidate update from the editor. Confirms the active composing span only when the
     * editor reports exact bounds ending at the caret and matching text; a caret move away from the span
     * finishes composing, and a dropped span (candidatesStart/End == -1) falls back to commit-only for
     * the rest of this field session.
     */
    fun caretMoved(
        oldStart: Int,
        newStart: Int,
        newEnd: Int,
        candidatesStart: Int = -1,
        candidatesEnd: Int = -1,
        readContext: () -> StripPlanner.CaretContext = ::context,
    ) {
        if (trackedToken.isNotEmpty() &&
            (newStart != newEnd || newStart - oldStart !in -1..trackedToken.length || !matchesTrackedToken(readContext()))
        ) {
            forgetTouchEvidence()
        }
        if (pendingUndo != null && (newStart != newEnd || kotlin.math.abs(newStart - oldStart) > 2)) {
            val current = readContext()
            if (current.suffix.isNotEmpty() || current.prefix != pendingUndo?.original) clearPendingUndo(keepRejection = false)
        }
        if (composingWord.isNotEmpty()) {
            val hasSpan = candidatesStart >= 0 && candidatesEnd > candidatesStart
            val jumped = newStart != newEnd || kotlin.math.abs(newStart - oldStart) > composingWord.length + 2
            when {
                newStart != newEnd -> {
                    finishComposing()
                }

                hasSpan && candidatesEnd == newStart && candidatesEnd - candidatesStart == composingWord.length -> {
                    val current = readContext()
                    if (current.status in TOUCHABLE_CARET && current.suffix.isEmpty() && current.prefix == composingWord) {
                        composingConfirmed = true
                    } else {
                        finishComposing()
                    }
                }

                !hasSpan && !jumped -> {
                    // The report may be stale, so the editor can still hold our span: close it, or the next
                    // commitText would replace the letters already typed.
                    composingWord = ""
                    composingConfirmed = false
                    composingBroken = true
                    port.finishComposing()
                }

                else -> {
                    // Caret moved away from the span end, jumped, or span length diverged from composingWord.
                    finishComposing()
                }
            }
        }
        val last = lastCorrection ?: return
        if (newStart != newEnd || kotlin.math.abs(newStart - oldStart) > last.corrected.length + 2) lastCorrection = null
    }

    /**
     * First step of every key: ends the double-space window and the pick-owned space for any key but
     * [keepsPick] ones (layout and shift). Returns the pick-owned space tail the key may absorb.
     */
    fun beginKey(
        key: String,
        keepsPick: Boolean,
    ): String? {
        val tail = pickedSpaceTail
        if (!keepsPick) pickedSpaceTail = null
        if (key != Keys.SPACE) lastSpace = 0L
        if (key != Keys.SHIFT && key != Keys.BACKSPACE && key !in SEPARATORS && key.singleOrNull()?.isLetter() != true) {
            forgetTouchEvidence()
        }
        if (key != Keys.SHIFT && key !in SEPARATORS && key != Keys.ENTER) clearPendingUndo(keepRejection = false)
        return tail
    }

    /**
     * Backspace while a confirmed composing word is active removes its last code point inside the
     * composing span (or clears the span on the last character) so the editor never needs a synthetic
     * DEL key event. Unconfirmed spans are closed and fall back to normal deletion so editors that
     * dropped the span never no-op or insert text.
     */
    fun backspaceComposing(): Boolean {
        if (composingWord.isEmpty()) return false
        if (!composingConfirmed || port.hasSelection() || port.textBefore(composingWord.length) != composingWord) {
            forgetTouchEvidence()
            finishComposing()
            return false
        }
        val cut = composingWord.offsetByCodePoints(composingWord.length, -1)
        val next = composingWord.substring(0, cut)
        return if (next.isEmpty()) {
            composingWord = ""
            composingConfirmed = false
            if (!port.commit("")) {
                forgetTouchEvidence()
                composingBroken = true
                port.finishComposing()
                false
            } else {
                popTouchEvidence()
                true
            }
        } else if (port.setComposing(next)) {
            composingWord = next
            composingConfirmed = false
            popTouchEvidence()
            true
        } else {
            forgetTouchEvidence()
            composingWord = ""
            composingConfirmed = false
            composingBroken = true
            port.finishComposing()
            false
        }
    }

    /** Backspace straight after an auto-correction puts the typed word back and stops correcting it in this field. */
    fun undoCorrection(): Correction? {
        val last = lastCorrection ?: return null
        lastCorrection = null
        val tail = last.corrected + last.separator
        if (port.textBefore(tail.length) != tail || port.hasSelection()) return null
        forgetTouchEvidence()
        finishComposing()
        var restored = false
        port.beginBatch()
        try {
            if (!port.deleteSurrounding(tail.length, 0)) return null
            if (useComposing && last.original.isNotEmpty() && last.original.all(StripPlanner::wordChar)) {
                if (port.setComposing(last.original)) {
                    composingWord = last.original
                    composingConfirmed = false
                    restored = true
                } else {
                    composingBroken = true
                    restored = port.commit(last.original)
                }
            } else {
                restored = port.commit(last.original)
            }
        } finally {
            port.endBatch()
        }
        if (!restored) return null
        if (rejectedCorrections.add(last.original)) {
            pendingUndoRejection = last.original
        }
        pendingUndo = last
        return last
    }

    /**
     * Apply a separator key ([Keys.SPACE] or punctuation in [SEPARATORS]). When auto-correction applies,
     * the corrected word and separator are committed together in one replacement so async editors never
     * split them across separate IPC calls.
     */
    fun separator(
        text: String,
        key: String,
        pickedTail: String?,
        allowAutoCorrect: Boolean = true,
    ): SeparatorOutcome {
        val before = if (allowAutoCorrect) context() else null
        val touches = if (before != null) touchSamples(before) else emptyList()
        val undone = pendingUndo
        val undoRej = pendingUndoRejection
        pendingUndo = null
        pendingUndoRejection = null
        forgetTouchEvidence()
        // A separator inside a word splits it; correcting the first half would mangle it.
        if (before != null && before.suffix.isEmpty()) {
            val typed = before.prefix
            val corrected =
                if (host.autoCorrectActive) {
                    planner.autoCorrection(typed, before.sentenceStart, before.contextWords, host.policy(), touches)
                } else {
                    null
                }
            if (corrected != null && replaceBeforeCursor(typed, corrected + text)) {
                undoRej?.let { rejectedCorrections.remove(it) }
                val correction = Correction(typed, corrected, text)
                lastCorrection = correction
                if (key == Keys.SPACE) lastSpace = host.now()
                learn(corrected, before.contextWords.lastOrNull(), explicit = true, sentenceStart = before.sentenceStart)
                return SeparatorOutcome(correction = correction)
            }
            finishComposing()
            if (undone != null && typed == undone.original) {
                planner.rejectCorrection(undone.original, undone.corrected, host.language, host.learningAllowed())
                val confirmed =
                    !planner.isLikelyTypo(typed, host.language) ||
                        planner.userRejectsConfirmed(undone.original, undone.corrected, host.language)
                if (confirmed) {
                    learn(typed, before.contextWords.lastOrNull(), explicit = true, sentenceStart = before.sentenceStart)
                } else {
                    undoRej?.let { rejectedCorrections.remove(it) }
                }
            } else {
                undoRej?.let { rejectedCorrections.remove(it) }
                // Splitting a word inside teaches nothing: the half before the caret is not a word the user typed.
                learn(typed, before.contextWords.lastOrNull(), explicit = false, sentenceStart = before.sentenceStart)
            }
        } else {
            undoRej?.let { rejectedCorrections.remove(it) }
            finishComposing()
        }
        val period =
            if (key == Keys.SPACE) {
                space()
            } else {
                character(text, key, pickedTail)
                false
            }
        return SeparatorOutcome(doubleSpacePeriod = period)
    }

    /**
     * Commit the word immediately before Enter (Send / Done / Newline). Applies auto-correction when
     * [allowAutoCorrect] is true, optionally appending [separator] (e.g. "\n") in the same replacement.
     */
    fun commitBeforeEnter(
        allowAutoCorrect: Boolean,
        separator: String = "",
    ): Correction? {
        val before = if (allowAutoCorrect) context() else null
        val touches = if (before != null) touchSamples(before) else emptyList()
        val undone = pendingUndo
        val undoRej = pendingUndoRejection
        pendingUndo = null
        pendingUndoRejection = null
        forgetTouchEvidence()
        if (before != null && before.suffix.isEmpty() && before.prefix.isNotEmpty()) {
            val typed = before.prefix
            val corrected =
                if (host.autoCorrectActive) {
                    planner.autoCorrection(typed, before.sentenceStart, before.contextWords, host.policy(), touches)
                } else {
                    null
                }
            if (corrected != null && replaceBeforeCursor(typed, corrected + separator)) {
                undoRej?.let { rejectedCorrections.remove(it) }
                val correction = Correction(typed, corrected, separator)
                lastCorrection = correction
                learn(corrected, before.contextWords.lastOrNull(), explicit = true, sentenceStart = before.sentenceStart)
                return correction
            }
            finishComposing()
            if (undone != null && typed == undone.original) {
                planner.rejectCorrection(undone.original, undone.corrected, host.language, host.learningAllowed())
                val confirmed =
                    !planner.isLikelyTypo(typed, host.language) ||
                        planner.userRejectsConfirmed(undone.original, undone.corrected, host.language)
                if (confirmed) {
                    learn(typed, before.contextWords.lastOrNull(), explicit = true, sentenceStart = before.sentenceStart)
                } else {
                    undoRej?.let { rejectedCorrections.remove(it) }
                }
            } else {
                undoRej?.let { rejectedCorrections.remove(it) }
                learn(typed, before.contextWords.lastOrNull(), explicit = false, sentenceStart = before.sentenceStart)
            }
        } else {
            undoRej?.let { rejectedCorrections.remove(it) }
            finishComposing()
        }
        return null
    }

    /** Space key; returns true when it turned a double space into a period. */
    fun space(): Boolean {
        finishComposing()
        val now = host.now()
        val canPeriod =
            host.doubleSpacePeriod && lastSpace != 0L && now - lastSpace < 600 && !port.hasSelection() &&
                port.textBefore(3).orEmpty().let { before ->
                    before.endsWith(" ") && before.dropLast(1).lastOrNull()?.isLetterOrDigit() == true
                }
        if (canPeriod) {
            var replaced = false
            port.beginBatch()
            try {
                if (port.deleteSurrounding(1, 0)) {
                    replaced = port.commit(". ")
                    if (!replaced) port.commit(" ")
                }
            } finally {
                port.endBatch()
            }
            if (replaced) {
                lastSpace = 0L
                return true
            }
        }
        port.commit(" ")
        lastSpace = now
        return false
    }

    /**
     * A letter, digit, symbol or non-space separator. Only the separator we inserted on a pick is
     * absorbed, never a manually typed space.
     */
    fun character(
        text: String,
        key: String,
        pickedTail: String?,
        touch: TouchSample? = null,
    ) {
        val letter = text.singleOrNull()?.takeIf(Char::isLetter)
        val sample = touch?.takeIf { letter != null && it.key.equals(letter, ignoreCase = true) }
        val prior = if (sample != null || trackedToken.isNotEmpty()) context() else null

        fun record(success: Boolean) {
            if (prior == null) return
            if (!success || letter == null || prior.status !in TOUCHABLE_CARET || prior.suffix.isNotEmpty() ||
                trackedToken.length >= StripPlanner.MAX_WORD_CHARS
            ) {
                forgetTouchEvidence()
                return
            }
            if (!matchesTrackedToken(prior)) {
                forgetTouchEvidence()
                if (prior.prefix.isNotEmpty() || sample == null) return
                trackedContextWords = prior.contextWords
            }
            trackedToken += letter
            trackedTouches.add(sample)
        }

        val absorbSpace =
            pickedTail != null && key in SEPARATORS && key != Keys.SPACE && !port.hasSelection() &&
                port.textBefore(pickedTail.length)?.endsWith(pickedTail) == true
        if (absorbSpace) {
            forgetTouchEvidence()
            finishComposing()
            port.beginBatch()
            try {
                if (port.deleteSurrounding(1, 0)) {
                    if (!port.commit(text)) port.commit(" ")
                } else {
                    port.commit(text)
                }
            } finally {
                port.endBatch()
            }
            return
        }
        val canCompose =
            useComposing && key !in SEPARATORS && text.isNotEmpty() && text.all(StripPlanner::wordChar)
        if (canCompose) {
            val context = prior ?: context()
            if (context.status in TOUCHABLE_CARET &&
                context.suffix.isEmpty() && context.prefix.length + text.length <= StripPlanner.MAX_WORD_CHARS
            ) {
                if (composingConfirmed && composingWord.isNotEmpty() && context.prefix == composingWord) {
                    val next = composingWord + text
                    if (port.setComposing(next)) {
                        composingWord = next
                        composingConfirmed = false
                        record(true)
                        return
                    }
                    composingWord = ""
                    composingConfirmed = false
                    composingBroken = true
                    port.finishComposing()
                } else if (composingWord.isEmpty() && context.prefix.isEmpty()) {
                    if (port.setComposing(text)) {
                        composingWord = text
                        composingConfirmed = false
                        record(true)
                        return
                    }
                    composingBroken = true
                } else {
                    finishComposing()
                }
            } else {
                finishComposing()
            }
        } else {
            finishComposing()
        }
        record(port.commit(text))
    }

    /**
     * Replace [expected] immediately before the caret. When [expected] is a confirmed active composing
     * span, [EditorPort.commit] replaces it directly; otherwise the span is finished and delete-then-commit
     * is used (restoring the word if commit fails).
     */
    fun replaceBeforeCursor(
        expected: String,
        replacement: String,
    ): Boolean {
        forgetTouchEvidence()
        if (expected.isEmpty() || port.hasSelection()) return false
        if (port.textBefore(expected.length) != expected) return false
        if (composingConfirmed && composingWord == expected) {
            composingWord = ""
            composingConfirmed = false
            if (port.commit(replacement)) return true
            composingBroken = true
            port.finishComposing()
        } else {
            finishComposing()
        }
        port.beginBatch()
        try {
            if (!port.deleteSurrounding(expected.length, 0)) return false
            if (!port.commit(replacement)) {
                port.commit(expected)
                return false
            }
        } finally {
            port.endBatch()
        }
        return true
    }

    /** Replace the whole word around the caret; a word ending at the caret is the ordinary case. */
    fun replaceWord(
        context: StripPlanner.CaretContext,
        replacement: String,
    ): Boolean {
        if (context.suffix.isEmpty()) return replaceBeforeCursor(context.prefix, replacement)
        finishComposing()
        if (port.hasSelection()) return false
        if (port.textBefore(context.prefix.length) != context.prefix) return false
        if (port.textAfter(context.suffix.length) != context.suffix) return false
        port.beginBatch()
        try {
            if (!port.deleteSurrounding(context.prefix.length, context.suffix.length)) return false
            if (!port.commit(replacement)) {
                // Put the word back with the caret where it was.
                port.commit(context.prefix)
                port.commit(context.suffix, caretAfter = false)
                return false
            }
        } finally {
            port.endBatch()
        }
        return true
    }

    /**
     * Commit a tapped suggestion for the word at [context]. A new or last word gets its separator; a
     * word fixed in the middle of text keeps the spacing around it. Returns false when the editor
     * refused the edit.
     */
    fun accept(
        word: String,
        context: StripPlanner.CaretContext,
    ): Boolean {
        val undone = pendingUndo
        val undoRej = pendingUndoRejection
        pendingUndo = null
        pendingUndoRejection = null
        forgetTouchEvidence()
        val value = word.trimEnd() + if (context.suffix.isNotEmpty() && context.textAfterWord) "" else " "
        val done =
            if (context.word.isEmpty()) {
                finishComposing()
                port.commit(value)
            } else {
                replaceWord(context, value)
            }
        if (done) {
            pickedSpaceTail = value.takeIf { it.endsWith(' ') }?.takeLast(33)
            val keptUndone = undone != null && word.trim() == undone.original
            if (!keptUndone) undoRej?.let { rejectedCorrections.remove(it) }
            if (host.language.script == Script.LATIN && Arabizi.isReading(word)) {
                // An Arabic reading picked on the English layout is not learned into the English stores.
                predictionTrail.reset()
            } else if (' ' !in word.trim()) {
                val trimmed = word.trim()
                if (keptUndone) {
                    planner.rejectCorrection(
                        undone!!.original,
                        undone.corrected,
                        host.language,
                        host.learningAllowed(),
                        confirmed = true,
                    )
                }
                planner.acceptCorrection(context.word, trimmed, host.language, host.learningAllowed())
                predictionTrail.record(context.contextWords, trimmed)
                learn(trimmed, context.contextWords.lastOrNull(), explicit = true, sentenceStart = context.sentenceStart)
            } else {
                predictionTrail.reset()
            }
        } else {
            undoRej?.let { rejectedCorrections.remove(it) }
        }
        lastSpace = 0L
        return done
    }

    private fun learn(
        word: String,
        previous: String?,
        explicit: Boolean = false,
        sentenceStart: Boolean = false,
    ) = planner.learn(word, previous, host.language, host.learningAllowed(), explicit = explicit, sentenceStart = sentenceStart)

    companion object {
        private val TOUCHABLE_CARET = setOf(StripPlanner.CaretStatus.NO_MATCH, StripPlanner.CaretStatus.IDLE_HINT)
        val SEPARATORS = setOf(Keys.SPACE, ".", ",", "،", "?", "؟", "!", ";", "؛", ":")
    }
}
