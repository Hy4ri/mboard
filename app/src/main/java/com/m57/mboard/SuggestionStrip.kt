package com.m57.mboard

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout

/** Persistent, explicitly sized targets: updates never tear down a row during a tap. */
class SuggestionStrip(
    context: Context,
    private val onPick: (String, String, Long, Long) -> Unit,
) : LinearLayout(context) {
    private val ui = BoardUi(context)

    private data class Choice(
        val word: String,
        val prefix: String,
        val editor: Long,
        val editToken: Long,
    )

    private val choices = arrayOfNulls<Choice>(3)
    private val pressedChoices = arrayOfNulls<Choice>(3)
    private var firstSuggestionLogged = false
    private val status =
        ui.label(context.getString(R.string.strip_default_hint), Tokens.TEXT_CAPTION, true).apply {
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(ui.dp(Tokens.SPACE_3), 0, ui.dp(Tokens.SPACE_3), 0)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
    private val buttons = ArrayList<Button>(3)
    private val buttonHighlighted = BooleanArray(3)
    private val buttonAddresses = BooleanArray(3)
    private var shown = emptyList<String>()
    private var shownMessage: String? = null

    init {
        orientation = HORIZONTAL
        // Chips fill the whole strip height and share the key grid's column edges (half a key gap each side).
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, 0, 0, 0)
        addView(status, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        repeat(3) { index ->
            val button =
                ui
                    .button("") {
                        val picked = pressedChoices[index] ?: choices[index]
                        pressedChoices[index] = null
                        picked?.let { onPick(it.word, it.prefix, it.editor, it.editToken) }
                    }.apply {
                        snapshotChoiceOnTouch(index)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        // Key-style chips: same fill and edge as the letter keys, one fixed text size.
                        minHeight = 0
                        minimumHeight = 0
                        setPadding(ui.dp(Tokens.SPACE_2), 0, ui.dp(Tokens.SPACE_2), 0)
                        includeFontPadding = false
                        textSize = Tokens.TEXT_BODY
                        background = ui.keyChip(ui.surface)
                        visibility = GONE
                    }
            buttons.add(button)
            addView(
                button,
                LayoutParams(0, ui.dp(Tokens.STRIP_HEIGHT), 1f).apply {
                    setMargins(
                        ui.dp(Tokens.KEY_GAP / 2),
                        0,
                        ui.dp(Tokens.KEY_GAP / 2),
                        0,
                    )
                },
            )
        }
    }

    // Listener only snapshots the displayed choice; Button owns the click.
    @SuppressLint("ClickableViewAccessibility")
    private fun Button.snapshotChoiceOnTouch(index: Int) {
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> pressedChoices[index] = choices[index]
                android.view.MotionEvent.ACTION_CANCEL -> pressedChoices[index] = null
            }
            false // Native Button owns the click; this only snapshots its displayed choice.
        }
    }

    fun render(
        words: List<String>,
        prefix: String,
        editor: Long,
        message: String,
        editToken: Long = 0L,
        highlightFirst: Boolean = false,
        /** Saved e-mail addresses: keep the domain visible by cutting the middle of a long chip. */
        addresses: Boolean = false,
    ) {
        val visible = words.take(3)
        val wasEmpty = shown.isEmpty()
        shown = visible
        if (!firstSuggestionLogged && visible.isNotEmpty()) {
            firstSuggestionLogged = true
            Log.i(
                "mboard.startup",
                "first suggestion rendered: count=${visible.size} elapsedRealtime=${SystemClock.elapsedRealtime()} uptimeMillis=${SystemClock.uptimeMillis()}",
            )
        }
        if (shownMessage != message) {
            shownMessage = message
            status.text = message
            status.tooltipText = message
        }
        val statusVisibility = if (visible.isEmpty()) VISIBLE else GONE
        if (status.visibility != statusVisibility) status.visibility = statusVisibility
        buttons.forEachIndexed { index, button ->
            val rank = SLOT_ORDER[index]
            val word = visible.getOrNull(rank)
            choices[index] = word?.let { Choice(it, prefix, editor, editToken) }
            val correction = highlightFirst && rank == 0 && word != null
            val display = word.orEmpty()
            if (button.text != display) {
                button.text = display
                button.tooltipText = word
            }
            if (buttonHighlighted[index] != correction) {
                buttonHighlighted[index] = correction
                button.setTextColor(if (correction) ui.accentInk else ui.text)
                button.typeface = if (correction) MEDIUM else android.graphics.Typeface.DEFAULT
                button.background = ui.keyChip(if (correction) ui.accentContainer else ui.surface)
            }
            if (buttonAddresses[index] != addresses) {
                buttonAddresses[index] = addresses
                button.ellipsize = if (addresses) TextUtils.TruncateAt.MIDDLE else TextUtils.TruncateAt.END
            }
            if (wasEmpty && word != null && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                button.animate().cancel()
                button.alpha = ui.disabledAlpha
                button.translationY = ui.dp(Tokens.SPACE_1).toFloat()
                button
                    .animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(Tokens.MOTION_FAST)
                    .start()
            } else if (word != null) {
                button.animate().cancel()
                button.alpha = 1f
                button.translationY = 0f
            }
            button.contentDescription =
                word?.let {
                    val res =
                        when {
                            correction -> R.string.strip_a11y_autocorrect
                            prefix.isEmpty() -> R.string.strip_a11y_common
                            else -> R.string.strip_a11y_complete
                        }
                    context.getString(res, it)
                }
            val buttonVisibility = if (word == null) GONE else VISIBLE
            if (button.visibility != buttonVisibility) button.visibility = buttonVisibility
            val enabled = word != null
            if (button.isEnabled != enabled) button.isEnabled = enabled
            if (word == null) pressedChoices[index] = null
        }
    }

    private companion object {
        val MEDIUM: android.graphics.Typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)

        /** Main suggestion in the middle slot, flanked by the second and third choices. */
        val SLOT_ORDER = intArrayOf(1, 0, 2)
    }
}
