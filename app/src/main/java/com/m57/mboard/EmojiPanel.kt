package com.m57.mboard

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/** Opaque, stable-height browsing panel with category tabs at top and search + backspace at bottom. */
class EmojiPanel(
    context: Context,
    onBackToKeys: () -> Unit,
    onSearch: () -> Unit,
    onPick: (String) -> Unit,
    private val onBackspace: () -> Unit,
    private val onRepeatBackspace: () -> Boolean,
    private val onHistoryChanged: () -> Unit = {},
) : LinearLayout(context) {
    private val ui = BoardUi(context)
    private val history = EmojiHistory(context)
    private var all = Emojis.cached()
    private var byText = all.associateBy { it.text }
    private val categories = LinearLayout(context)
    private var categoryNames = emptyList<String>()
    private val categoryButtons = LinkedHashMap<String, ImageButton>()
    private val grid = GridView(context)
    private val empty =
        ui.label("", Tokens.TEXT_ROW, true).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(Tokens.SPACE_5), ui.dp(Tokens.SPACE_4), ui.dp(Tokens.SPACE_5), ui.dp(Tokens.SPACE_4))
        }
    private var active = "All"
    private var confirmingClear = false
    private val unarmRunnable =
        Runnable {
            if (confirmingClear) {
                confirmingClear = false
                updateClear()
            }
        }
    private var backspaceHeld = false
    private var backspaceHandledByTouch = false
    private var backspaceRepeats = 0
    private val repeatBackspaceRunnable =
        object : Runnable {
            override fun run() {
                if (!backspaceHeld || !isAttachedToWindow || visibility != View.VISIBLE) {
                    stopBackspaceRepeat()
                    return
                }
                if (!onRepeatBackspace()) {
                    stopBackspaceRepeat()
                    return
                }
                backspaceRepeats = (backspaceRepeats + 1).coerceAtMost(DELETE_CHARACTER_REPEATS)
                val interval =
                    (DELETE_CHARACTER_INITIAL_MS - (backspaceRepeats - 1) * DELETE_CHARACTER_STEP_MS)
                        .coerceAtLeast(DELETE_CHARACTER_MIN_MS)
                postDelayed(this, interval)
            }
        }
    var recordingEnabled = true
    var privateMode = false
    var loadFailed = false
    private val adapter =
        EmojiAdapter(ui, history, { recordingEnabled }, onPick) {
            updateItems()
            onHistoryChanged()
        }
    private val backToKeysButton =
        ui.icon(R.drawable.ic_keyboard, context.getString(R.string.emoji_back_to_keyboard)) { onBackToKeys() }
    private val searchButton =
        ui.icon(R.drawable.ic_search, context.getString(R.string.emoji_search_hint)) { onSearch() }
    private val statusLabel =
        ui.label(context.getString(R.string.toolbar_emoji), Tokens.TEXT_BODY, true).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            isAccessibilityHeading = true
            setPaddingRelative(ui.dp(Tokens.SPACE_2), 0, ui.dp(Tokens.SPACE_2), 0)
        }
    private val clear =
        ui.icon(R.drawable.ic_delete_sweep, context.getString(R.string.emoji_clear_recent_a11y)) {
            if (confirmingClear) {
                removeCallbacks(unarmRunnable)
                history.clearRecent()
                confirmingClear = false
                refresh()
                onHistoryChanged()
            } else {
                confirmingClear = true
                updateClear()
                removeCallbacks(unarmRunnable)
                postDelayed(unarmRunnable, CLEAR_ARM_TIMEOUT_MS)
            }
        }
    private val backspaceButton = createBackspaceButton()

    init {
        orientation = VERTICAL
        setBackgroundColor(ui.background)

        val tabScroll =
            HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                isHorizontalFadingEdgeEnabled = true
                setFadingEdgeLength(ui.dp(Tokens.SPACE_4))
                addView(categories)
            }
        addView(tabScroll, LayoutParams(LayoutParams.MATCH_PARENT, ui.dp(Tokens.TARGET_MIN)))

        grid.numColumns = GridView.AUTO_FIT
        grid.columnWidth = ui.dp(Tokens.TARGET_MIN)
        grid.stretchMode = GridView.STRETCH_COLUMN_WIDTH
        grid.adapter = adapter
        addView(empty, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(grid, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        val bottomBar =
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPaddingRelative(ui.dp(Tokens.SPACE_1), 0, ui.dp(Tokens.SPACE_1), 0)
                addView(backToKeysButton, LayoutParams(ui.dp(Tokens.TARGET_MIN), ui.dp(Tokens.TARGET_MIN)))
                addView(searchButton, LayoutParams(ui.dp(Tokens.TARGET_MIN), ui.dp(Tokens.TARGET_MIN)))
                addView(statusLabel, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
                addView(clear, LayoutParams(ui.dp(Tokens.TARGET_MIN), ui.dp(Tokens.TARGET_MIN)))
                addView(
                    backspaceButton,
                    LayoutParams(ui.dp(Tokens.TARGET_MIN + Tokens.SPACE_2), ui.dp(Tokens.TARGET_MIN)),
                )
            }
        addView(bottomBar, LayoutParams(LayoutParams.MATCH_PARENT, ui.dp(Tokens.TARGET_MIN)))
        refresh()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createBackspaceButton(): ImageButton {
        val label = context.getString(R.string.key_backspace)
        val inset = ui.dp(Tokens.SPACE_1)
        return ui
            .icon(R.drawable.ic_backspace, label) {
                if (!backspaceHandledByTouch) onBackspace()
            }.apply {
                background = InsetDrawable(ui.keyChip(ui.functionSurface), inset, inset, inset, inset)
                setOnTouchListener { view, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            stopBackspaceRepeat()
                            backspaceHeld = true
                            backspaceHandledByTouch = true
                            backspaceRepeats = 0
                            view.isPressed = true
                            onBackspace()
                            postDelayed(repeatBackspaceRunnable, DELETE_HOLD_DELAY_MS)
                            true
                        }

                        MotionEvent.ACTION_MOVE -> {
                            if (backspaceHeld && (event.x < 0f || event.x > view.width || event.y < 0f || event.y > view.height)) {
                                stopBackspaceRepeat()
                                view.isPressed = false
                            }
                            true
                        }

                        MotionEvent.ACTION_UP -> {
                            val inside =
                                backspaceHeld && event.x >= 0f && event.x <= view.width && event.y >= 0f && event.y <= view.height
                            stopBackspaceRepeat()
                            view.isPressed = false
                            if (inside) view.performClick()
                            backspaceHandledByTouch = false
                            true
                        }

                        MotionEvent.ACTION_CANCEL -> {
                            stopBackspaceRepeat()
                            view.isPressed = false
                            backspaceHandledByTouch = false
                            true
                        }

                        else -> {
                            false
                        }
                    }
                }
            }
    }

    private fun stopBackspaceRepeat() {
        backspaceHeld = false
        backspaceRepeats = 0
        removeCallbacks(repeatBackspaceRunnable)
    }

    fun cancelInteractions() {
        stopBackspaceRepeat()
        backspaceButton.isPressed = false
        backspaceHandledByTouch = false
    }

    fun refresh() {
        val latest = Emojis.cached()
        if (latest !== all) {
            all = latest
            byText = all.associateBy { it.text }
        }
        confirmingClear = false
        removeCallbacks(unarmRunnable)
        updateClear()
        buildCategories()
        updateItems()
    }

    private fun updateClear() {
        val onRecent = active == "Recent"
        val hasRecent = !privateMode && history.recent().isNotEmpty()
        clear.visibility = if (onRecent) View.VISIBLE else View.GONE
        ui.setEnabledLook(clear, hasRecent)
        clear.background = ui.ripple(if (confirmingClear) ui.accent else Color.TRANSPARENT)
        clear.imageTintList = ColorStateList.valueOf(if (confirmingClear) ui.onAccent else ui.text)
        clear.tooltipText =
            context.getString(if (confirmingClear) R.string.emoji_confirm_clear_recent else R.string.emoji_clear_recent_tooltip)
        clear.contentDescription =
            context.getString(if (confirmingClear) R.string.emoji_confirm_clear_recent_a11y else R.string.emoji_clear_recent_a11y)
        statusLabel.text =
            when {
                confirmingClear -> context.getString(R.string.emoji_confirm_clear_recent)
                else -> categoryLabel(active)
            }
    }

    private fun buildCategories() {
        val names = listOf("Recent", "Favorites", "All") + all.map { it.category }.filter(String::isNotBlank).distinct()
        if (names != categoryNames) {
            categoryNames = names
            categoryButtons.clear()
            categories.removeAllViews()
            names.forEach { name ->
                val button =
                    tab(categoryIcon(name), categoryLabel(name), active == name) {
                        active = name
                        confirmingClear = false
                        removeCallbacks(unarmRunnable)
                        updateClear()
                        updateCategorySelection()
                        updateItems()
                        grid.setSelection(0)
                    }
                categoryButtons[name] = button
                categories.addView(button, LayoutParams(ui.dp(Tokens.TARGET_MIN), ui.dp(Tokens.TARGET_MIN)))
            }
        } else {
            updateCategorySelection()
        }
    }

    private fun updateCategorySelection() {
        categoryButtons.forEach { (name, button) ->
            val selected = active == name
            button.isSelected = selected
            button.imageTintList = ColorStateList.valueOf(if (selected) ui.onAccent else ui.text)
            button.background = ui.ripple(if (selected) ui.accent else Color.TRANSPARENT)
        }
    }

    private fun tab(
        res: Int,
        name: String,
        selected: Boolean,
        action: () -> Unit,
    ) = ui.icon(res, name, action).apply {
        isSelected = selected
        imageTintList = ColorStateList.valueOf(if (selected) ui.onAccent else ui.text)
        background = ui.ripple(if (selected) ui.accent else Color.TRANSPARENT)
    }

    private fun categoryLabel(name: String) =
        when (name) {
            "Recent" -> context.getString(R.string.emoji_cat_recent)
            "Favorites" -> context.getString(R.string.emoji_cat_favorites)
            "All" -> context.getString(R.string.emoji_cat_all)
            "Smileys & Emotion" -> context.getString(R.string.emoji_cat_smileys)
            "People & Body" -> context.getString(R.string.emoji_cat_people)
            "Animals & Nature" -> context.getString(R.string.emoji_cat_animals)
            "Food & Drink" -> context.getString(R.string.emoji_cat_food)
            "Travel & Places" -> context.getString(R.string.emoji_cat_travel)
            "Activities" -> context.getString(R.string.emoji_cat_activities)
            "Objects" -> context.getString(R.string.emoji_cat_objects)
            "Symbols" -> context.getString(R.string.emoji_cat_symbols)
            "Flags" -> context.getString(R.string.emoji_cat_flags)
            else -> name
        }

    private fun categoryIcon(name: String) =
        when (name) {
            "Recent" -> R.drawable.ic_history
            "Favorites" -> R.drawable.ic_star
            "All" -> R.drawable.ic_apps
            "Smileys & Emotion" -> R.drawable.ic_mood
            "People & Body" -> R.drawable.ic_emoji_people
            "Animals & Nature" -> R.drawable.ic_emoji_nature
            "Food & Drink" -> R.drawable.ic_emoji_food_beverage
            "Travel & Places" -> R.drawable.ic_emoji_transportation
            "Activities" -> R.drawable.ic_emoji_events
            "Objects" -> R.drawable.ic_emoji_objects
            "Symbols" -> R.drawable.ic_emoji_symbols
            "Flags" -> R.drawable.ic_emoji_flags
            else -> R.drawable.ic_sentiment_satisfied
        }

    private fun updateItems() {
        val values =
            when (active) {
                "Favorites" -> if (privateMode) emptyList() else history.favorites().mapNotNull(byText::get)
                "Recent" -> if (privateMode) emptyList() else history.sidePanel().mapNotNull(byText::get)
                "All" -> all
                else -> all.filter { it.category == active }
            }
        empty.text =
            context.getString(
                when {
                    loadFailed -> R.string.emoji_data_unavailable
                    !Emojis.ready -> R.string.emoji_loading
                    privateMode && active == "Recent" -> R.string.emoji_private_recent
                    privateMode && active == "Favorites" -> R.string.emoji_private_favorites
                    active == "Recent" -> R.string.emoji_empty_recent
                    active == "Favorites" -> R.string.emoji_empty_favorites
                    else -> R.string.emoji_empty_category
                },
            )
        empty.visibility = if (values.isEmpty()) View.VISIBLE else View.GONE
        adapter.setItems(values, recentMode = active == "Recent")
    }

    override fun onVisibilityChanged(
        changedView: View,
        visibility: Int,
    ) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != View.VISIBLE) cancelInteractions()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancelInteractions()
        removeCallbacks(unarmRunnable)
    }

    private companion object {
        const val CLEAR_ARM_TIMEOUT_MS = 3_000L
        const val DELETE_HOLD_DELAY_MS = 275L
        const val DELETE_CHARACTER_REPEATS = 5
        const val DELETE_CHARACTER_INITIAL_MS = 80L
        const val DELETE_CHARACTER_STEP_MS = 8L
        const val DELETE_CHARACTER_MIN_MS = 55L
    }
}

private class EmojiCell(
    val container: FrameLayout,
    val glyph: TextView,
    val pinBadge: ImageView,
    val fill: GradientDrawable,
)

private class EmojiAdapter(
    private val ui: BoardUi,
    private val history: EmojiHistory,
    private val mayRecord: () -> Boolean,
    private val onPick: (String) -> Unit,
    private val onStateChanged: () -> Unit,
) : BaseAdapter() {
    private var items = emptyList<Emoji>()
    private var favorites = emptySet<String>()
    private var pinned = emptySet<String>()
    private var recentMode = false

    fun setItems(
        values: List<Emoji>,
        recentMode: Boolean,
    ) {
        items = values
        this.recentMode = recentMode
        favorites = history.favorites().toSet()
        pinned = history.pinned().toSet()
        notifyDataSetChanged()
    }

    override fun getCount() = items.size

    override fun getItem(position: Int) = items[position]

    override fun getItemId(position: Int) = position.toLong()

    private fun createCell(): EmojiCell {
        val ripple = ui.ripple()
        val fill = ripple.getDrawable(0) as GradientDrawable
        val glyph =
            ui.label("", Tokens.KEY_POPUP).apply {
                gravity = Gravity.CENTER
                setPadding(0, ui.dp(Tokens.SPACE_1), 0, ui.dp(Tokens.SPACE_1))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
        val pinBadge =
            ImageView(ui.context).apply {
                setImageResource(R.drawable.ic_push_pin_fill1)
                imageTintList = ColorStateList.valueOf(ui.accentInk)
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                visibility = View.GONE
            }
        val container =
            FrameLayout(ui.context).apply {
                minimumHeight = ui.dp(Tokens.TARGET_MIN)
                minimumWidth = ui.dp(Tokens.TARGET_MIN)
                isClickable = true
                isFocusable = true
                background = ripple
                addView(
                    glyph,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        Gravity.CENTER,
                    ),
                )
                addView(
                    pinBadge,
                    FrameLayout
                        .LayoutParams(
                            ui.dp(Tokens.ICON_BADGE),
                            ui.dp(Tokens.ICON_BADGE),
                            Gravity.TOP or Gravity.END,
                        ).apply {
                            val inset = ui.dp(Tokens.SPACE_1)
                            marginEnd = inset
                            topMargin = inset
                        },
                )
            }
        return EmojiCell(container, glyph, pinBadge, fill).also { container.tag = it }
    }

    override fun getView(
        position: Int,
        convertView: View?,
        parent: ViewGroup,
    ): View {
        val cell = (convertView?.tag as? EmojiCell) ?: createCell()
        val emoji = items[position]
        val isPinned = recentMode && emoji.text in pinned
        val isFavorite = !recentMode && emoji.text in favorites
        cell.glyph.text = emoji.text
        cell.pinBadge.visibility = if (isPinned) View.VISIBLE else View.GONE
        cell.fill.setColor(
            when {
                isPinned -> ui.accentContainer
                isFavorite -> ui.modifier
                else -> Color.TRANSPARENT
            },
        )
        cell.container.contentDescription =
            when {
                isPinned -> ui.context.getString(R.string.emoji_cell_pinned_a11y, emoji.name)
                isFavorite -> ui.context.getString(R.string.emoji_cell_favorite_a11y, emoji.name)
                else -> emoji.name
            }
        val longClickLabel =
            ui.context.getString(
                when {
                    recentMode && isPinned -> R.string.emoji_action_unpin
                    recentMode -> R.string.emoji_action_pin
                    isFavorite -> R.string.emoji_action_unfavorite
                    else -> R.string.emoji_action_favorite
                },
            )
        cell.container.accessibilityDelegate =
            object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: AccessibilityNodeInfo,
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.addAction(
                        AccessibilityNodeInfo.AccessibilityAction(
                            AccessibilityNodeInfo.ACTION_LONG_CLICK,
                            longClickLabel,
                        ),
                    )
                }
            }
        cell.container.tooltipText = "${emoji.name} · $longClickLabel"
        // The service records recent emoji only after the editor accepts the commit.
        cell.container.setOnClickListener { onPick(emoji.text) }
        cell.container.setOnLongClickListener {
            val message: String? =
                if (recentMode) {
                    if (!mayRecord()) {
                        ui.context.getString(R.string.emoji_pins_paused)
                    } else {
                        when (history.togglePinned(emoji.text)) {
                            EmojiHistory.PinResult.PINNED -> {
                                onStateChanged()
                                ui.context.getString(R.string.emoji_pin_added)
                            }

                            EmojiHistory.PinResult.UNPINNED -> {
                                onStateChanged()
                                ui.context.getString(R.string.emoji_pin_removed)
                            }

                            EmojiHistory.PinResult.LIMIT_REACHED -> {
                                ui.context.getString(R.string.emoji_pin_limit, EmojiHistory.MAX_PINNED)
                            }

                            null -> {
                                null
                            }
                        }
                    }
                } else if (!mayRecord()) {
                    ui.context.getString(R.string.emoji_favorites_paused)
                } else {
                    history.toggleFavorite(emoji.text)
                    onStateChanged()
                    ui.context.getString(
                        if (history.isFavorite(emoji.text)) R.string.emoji_favorite_added else R.string.emoji_favorite_removed,
                    )
                }
            if (message != null) Toast.makeText(ui.context, message, Toast.LENGTH_SHORT).show()
            true
        }
        return cell.container
    }
}
