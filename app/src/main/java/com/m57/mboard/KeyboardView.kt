package com.m57.mboard

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import java.util.Locale
import kotlin.math.abs

/** Single-owner gestures: a key tap or a space-bar cursor scrub, never two. */
class KeyboardView(
    context: Context,
    private val onKey: (String) -> Unit,
    private val onCursorMove: (Int) -> Unit = {},
    private val onDeleteSwipe: (Int) -> Unit = {},
    private val onDeleteSwipeEnd: (Boolean) -> Unit = {},
    private val canRepeatWords: () -> Boolean,
    private val onRepeatDelete: (preferWord: Boolean) -> DeleteRepeat,
    private val onCursorScrubEnd: () -> Unit = {},
) : View(context) {
    enum class DeleteRepeat { CHARACTER, CHARACTER_ONLY, WORD, STOP }

    private val ui = BoardUi(context)
    private val settings = BoardSettings(context)
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val density = resources.displayMetrics.density
    private val gap = Tokens.KEY_GAP * density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val rowHeight get() = rowHeightDp * density
    var rowHeightDp: Int = settings.rowHeightDp
        set(value) {
            if (field == value) return
            cancelTouch()
            field = value
            geometryHeight = -1
            if (touchReady) access.resetLayout()
            requestLayout()
            invalidate()
        }
    var showNumberRow: Boolean = settings.numberRow
        set(value) {
            if (field == value) return
            cancelTouch()
            field = value
            cachedRowsKey = null
            geometryLayout = null
            if (touchReady) access.resetLayout()
            requestLayout()
            invalidate()
        }
    var showPreview: Boolean = settings.keyPreview
        set(value) {
            if (field == value) return
            field = value
            if (!value) setPopup(null)
            invalidate()
        }
    var splitWide: Boolean = settings.splitWide
        set(value) {
            if (field == value) return
            cancelTouch()
            field = value
            geometryWidth = -1
            if (touchReady) access.resetLayout()
            invalidate()
        }
    private val splitActive: Boolean
        get() = splitWide && !layout.grid && width >= Tokens.SPLIT_MIN_WIDTH * density

    private data class Cell(
        val rect: RectF,
        val key: String,
        val kind: KeyKind,
        val row: Int,
    )

    var onTouchKey: ((String, TouchSample) -> Unit)? = null
    private var touchGeometry = TouchSample.Geometry(emptyMap())
    private var nextLetterWeights: Map<Char, Float> = emptyMap()
    private val cells = mutableListOf<Cell>()
    private var geometryLayout: Layout? = null
    private var geometryWidth = -1
    private var geometryHeight = -1

    /** Subtle border-only next-letter weights for active letter layouts; empty in password/non-letter modes. */
    fun setNextLetterWeights(weights: Map<Char, Float>) {
        nextLetterWeights = weights
    }

    var layout = Languages.ALL.first().layout
        set(value) {
            if (field == value) return
            cancelTouch()
            field = value
            nextLetterWeights = emptyMap()
            geometryLayout = null
            if (touchReady) access.resetLayout()
            requestLayout()
            invalidate()
        }
    var shifted = false
        set(value) {
            field = value
            invalidate()
        }
    var capsLocked = false
        set(value) {
            field = value
            invalidate()
        }

    /** Drawable resource id; zero draws enterLabel (calculator/custom editor actions). */
    var enterIcon: Int = R.drawable.ic_keyboard_return
        set(value) {
            field = value
            enterDrawable = if (value == 0) null else icon(value)
            invalidate()
        }
    private var enterDrawable: Drawable? = icon(enterIcon)
    var enterLabel: String = context.getString(R.string.key_enter)
        set(value) {
            field = value
            invalidate()
        }
    var language = Languages.ALL.first()
        set(value) {
            if (field == value) return
            cancelTouch()
            field = value
            nextLetterWeights = emptyMap()
            geometryLayout = null
            if (touchReady) access.resetLayout()
            invalidate()
        }

    /** Requested body pixels for the current window; independent of the previous orientation's layout. */
    val keysHeight: Int get() = desiredKeysHeight

    // Parents can constrain the requested height. Draw and hit-test within the pixels actually laid out.
    private val drawnKeysHeight: Int
        get() = if (height > 0) (height - paddingBottom).coerceAtLeast(0) else keysHeight

    private val desiredKeysHeight: Int
        get() {
            val rowCount = if (showNumberRow) 5 else 4
            val configured = rowHeight * rowCount + gap
            val metrics = context.getSystemService(android.view.WindowManager::class.java).currentWindowMetrics
            val bounds = metrics.bounds
            if (bounds.width() <= bounds.height()) return configured.toInt()
            // Configuration.screenHeightDp can lag rotation and does not describe usable window pixels.
            // Exclude system bars/cutouts, but never the IME itself (that would make sizing recursive).
            val insets =
                metrics.windowInsets.getInsetsIgnoringVisibility(
                    android.view.WindowInsets.Type
                        .systemBars() or
                        android.view.WindowInsets.Type
                            .displayCutout(),
                )
            val usableHeight = bounds.height() - insets.top - insets.bottom
            val available = usableHeight * Tokens.LANDSCAPE_HEIGHT_FRACTION - (Tokens.TOOLBAR_HEIGHT + Tokens.STRIP_HEIGHT) * density
            val minimum = Tokens.KEY_ROW_MIN * density * rowCount + gap
            return minOf(configured, maxOf(minimum, available)).toInt()
        }
    private var cachedRowsKey: Pair<Layout, Language>? = null
    private var cachedRows: List<List<KeySpec>> = emptyList()

    private val rows: List<List<KeySpec>>
        get() {
            val key = layout to language
            if (cachedRowsKey == key) return cachedRows
            val visible = if (!showNumberRow && layout.letters) layout.rows.drop(1) else layout.rows
            val computed =
                visible.map { row ->
                    row.map { spec ->
                        val mapped = language.punctuation[spec.code]
                        if (mapped != null) spec.copy(code = mapped) else spec
                    }
                }
            cachedRowsKey = key
            cachedRows = computed
            return computed
        }

    // Shorter symbol/keypad layouts fill the same IME body instead of leaving a dead bottom band.
    private val activeRowHeight get() = (drawnKeysHeight - gap) / rows.size
    private val altStrip = RectF()
    private val focusBounds = RectF()
    private val previewBubble = RectF()
    private val previewLabelBounds = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val icons =
        mapOf(
            "globe" to icon(R.drawable.ic_language),
            "shift" to icon(R.drawable.ic_shift),
            "shifted" to icon(R.drawable.ic_shift_fill1),
            "locked" to icon(R.drawable.ic_shift_lock_fill1),
            "delete" to icon(R.drawable.ic_backspace),
            "pad" to icon(R.drawable.ic_dialpad),
        )
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var origin: Cell? = null
    private var current: Cell? = null
    private var movedToOtherKey = false
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f

    // Sliding left from backspace marks whole words; release deletes them, sliding back un-marks.
    private var deleteSwiping = false
    private var deleteSteps = 0
    private var deleteRepeated = false
    private var repeatWords = false
    private var characterRepeats = 0
    private var wordRepeatStartedAt: Long? = null
    val isRepeatingDelete: Boolean get() = deleteRepeated && current?.key == Keys.BACKSPACE && origin == current
    var cursorScrubEnabled = true
        set(value) {
            if (field == value) return
            cancelTouch()
            field = value
        }
    var isCursorScrubbing = false
        private set
    private val cursorDrag = CursorDrag()
    private var popup: Cell? = null
    private var alts = emptyList<String>()
    private var altRects = emptyList<RectF>()
    private var altSelected = 0
    private var altOriginX = 0f
    private val hidePopup =
        Runnable {
            popup = null
            invalidate()
        }

    // Released keys ease back to rest instead of snapping, which reads as smoother during fast typing.
    private val releasedAt = HashMap<Cell, Long>()
    private var previewStart = 0L

    private fun now() = android.os.SystemClock.uptimeMillis()

    private fun setPopup(cell: Cell?) {
        if (cell != null && cell != popup) previewStart = now()
        popup = cell
    }

    private fun animationsEnabled() = android.animation.ValueAnimator.areAnimatorsEnabled()

    private fun fadeOut(cell: Cell?) {
        if (animationsEnabled() && cell != null) releasedAt[cell] = now()
    }

    private fun pressAmount(
        cell: Cell,
        active: Boolean,
    ): Float {
        if (active) return 1f
        if (!animationsEnabled()) {
            releasedAt.clear()
            return 0f
        }
        val at = releasedAt[cell] ?: return 0f
        val t = (now() - at) / Tokens.MOTION_FAST.toFloat()
        if (t >= 1f) {
            releasedAt.remove(cell)
            return 0f
        }
        return 1f - t * t
    }

    private val hold =
        Runnable {
            val base = origin ?: return@Runnable
            if (current != base || pointer == MotionEvent.INVALID_POINTER_ID) return@Runnable
            if (base.key == Keys.SPACE) {
                if (cursorScrubEnabled) beginCursorScrub(lastX)
            } else {
                showAlternates(base)
            }
        }
    private val repeatDelete =
        object : Runnable {
            override fun run() {
                if (pointer == MotionEvent.INVALID_POINTER_ID || current?.key != Keys.BACKSPACE || origin?.key != Keys.BACKSPACE) return
                deleteRepeated = true
                val preferWord = repeatWords && characterRepeats == DELETE_CHARACTER_REPEATS
                val result = onRepeatDelete(preferWord)
                if (result == DeleteRepeat.STOP || !isRepeatingDelete) return
                if (result == DeleteRepeat.CHARACTER_ONLY || (preferWord && result != DeleteRepeat.WORD)) repeatWords = false

                val now = now()
                val interval =
                    if (result == DeleteRepeat.WORD) {
                        val start = wordRepeatStartedAt ?: now.also { wordRepeatStartedAt = it }
                        ramp(now - start, DELETE_WORD_RAMP_MS, DELETE_WORD_INITIAL_MS, DELETE_WORD_MIN_MS)
                    } else {
                        characterRepeats = (characterRepeats + 1).coerceAtMost(DELETE_CHARACTER_REPEATS)
                        if (repeatWords && characterRepeats == DELETE_CHARACTER_REPEATS) {
                            // Leave time to lift before the first larger edit, even if the editor was slow.
                            maxOf(DELETE_WORD_PAUSE_MS, DELETE_WORD_TARGET_MS - (now - deleteStart))
                        } else {
                            (DELETE_CHARACTER_INITIAL_MS - (characterRepeats - 1) * DELETE_CHARACTER_STEP_MS)
                                .coerceAtLeast(DELETE_CHARACTER_MIN_MS)
                        }
                    }
                // Never catch up with a burst of deletes after an editor or the main thread stalls.
                postDelayed(this, interval)
            }
        }
    private var deleteStart = 0L

    private fun ramp(
        elapsed: Long,
        span: Long,
        from: Long,
        to: Long,
    ): Long = from + (to - from) * elapsed.coerceIn(0L, span) / span

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), resolveSize(desiredKeysHeight + paddingBottom, heightMeasureSpec))
    }

    override fun onSizeChanged(
        w: Int,
        h: Int,
        oldw: Int,
        oldh: Int,
    ) {
        cancelTouch()
        geometryWidth = -1
        if (touchReady) access.resetLayout()
    }

    private fun splitRow(row: List<KeySpec>): Pair<List<KeySpec>, List<KeySpec>> {
        val spaceIndex = row.indexOfFirst { it.kind == KeyKind.SPACE }
        if (spaceIndex >= 0) {
            val halfSpace = KeySpec.space(row[spaceIndex].weight / 2f)
            return (row.subList(0, spaceIndex) + halfSpace) to (listOf(halfSpace) + row.subList(spaceIndex + 1, row.size))
        }
        val mid = (row.size + 1) / 2
        return row.subList(0, mid) to row.subList(mid, row.size)
    }

    private fun geometry() {
        if (geometryWidth == width && geometryHeight == drawnKeysHeight && geometryLayout == layout) return
        cells.clear()
        releasedAt.clear()
        if (width <= 0) return
        val visibleRows = rows
        val maxUnits = visibleRows.maxOf { row -> row.sumOf { it.weight.toDouble() } }.toFloat()
        val split = splitActive
        visibleRows.forEachIndexed { rowIndex, row ->
            val units = row.sumOf { it.weight.toDouble() }.toFloat()
            val top = rowIndex * activeRowHeight + gap
            val bottom = (rowIndex + 1) * activeRowHeight
            if (split) {
                val contentWidth = minOf(width - Tokens.SPLIT_GAP_MIN * density, Tokens.CONTENT_MAX_WIDTH * density)
                val unit = contentWidth / (if (layout.stretch) units else maxUnits)
                val (leftHalf, rightHalf) = splitRow(row)
                var x = 0f
                leftHalf.forEach { spec ->
                    val size = spec.weight * unit
                    cells.add(Cell(RectF(x + gap / 2, top, x + size - gap / 2, bottom), spec.code, spec.kind, rowIndex))
                    x += size
                }
                val rightUnits = rightHalf.sumOf { it.weight.toDouble() }.toFloat()
                x = width - rightUnits * unit
                rightHalf.forEach { spec ->
                    val size = spec.weight * unit
                    cells.add(Cell(RectF(x + gap / 2, top, x + size - gap / 2, bottom), spec.code, spec.kind, rowIndex))
                    x += size
                }
            } else {
                val contentWidth =
                    if (resources.configuration.orientation ==
                        android.content.res.Configuration.ORIENTATION_LANDSCAPE
                    ) {
                        minOf(width.toFloat(), Tokens.CONTENT_MAX_WIDTH * density)
                    } else {
                        width.toFloat()
                    }
                val unit = contentWidth / (if (layout.stretch || layout.grid) units else maxUnits)
                var x = (width - units * unit) / 2
                row.forEach { spec ->
                    val size = spec.weight * unit
                    cells.add(Cell(RectF(x + gap / 2, top, x + size - gap / 2, bottom), spec.code, spec.kind, rowIndex))
                    x += size
                }
            }
        }
        touchGeometry =
            TouchSample.Geometry(
                cells
                    .mapNotNull { cell ->
                        val key =
                            when {
                                cell.key == Keys.SPACE -> {
                                    ' '
                                }

                                cell.kind == KeyKind.CHAR -> {
                                    cell.key
                                        .singleOrNull()
                                        ?.lowercaseChar()
                                        ?.takeIf(Char::isLetter)
                                }

                                else -> {
                                    null
                                }
                            } ?: return@mapNotNull null
                        key to
                            TouchSample.Bounds(cell.rect.centerX(), cell.rect.centerY(), cell.rect.width(), cell.rect.height())
                    }.toMap(),
            )
        geometryWidth = width
        geometryHeight = drawnKeysHeight
        geometryLayout = layout
    }

    override fun onDraw(canvas: Canvas) {
        geometry()
        // Ancestors disable clipChildren so top-row popups can overflow; drawColor would paint over the toolbar and strip.
        paint.style = Paint.Style.FILL
        paint.color = ui.background
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        val radius = Tokens.RADIUS_KEY * density
        val edge = Tokens.KEY_OUTLINE_WIDTH * density
        cells.forEach { cell ->
            val cursorKey = isCursorScrubbing && cell.key == Keys.SPACE
            val active = cell == current && pointer != MotionEvent.INVALID_POINTER_ID
            val special = cell.kind == KeyKind.FUNCTION
            val shiftLocked = cell.key == Keys.SHIFT && capsLocked
            val shiftActive = cell.key == Keys.SHIFT && (shifted || capsLocked)
            val base =
                when {
                    cursorKey -> ui.accentContainer
                    shiftLocked -> ui.accent
                    shiftActive -> ui.accentContainer
                    special -> ui.functionSurface
                    else -> ui.surface
                }
            val amount = pressAmount(cell, active)
            // The edge sits under the key and the pressed key sinks onto it, like a real keycap.
            paint.color = ui.keyEdge
            canvas.drawRoundRect(cell.rect.left, cell.rect.top + edge, cell.rect.right, cell.rect.bottom + edge, radius, radius, paint)
            paint.color = ui.mix(base, ui.pressed(base), amount)
            val sink = edge * amount
            canvas.save()
            canvas.translate(0f, sink)
            canvas.drawRoundRect(cell.rect, radius, radius, paint)
            if (ui.needsOutline(base)) {
                paint.color = ui.keyEdge
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = Tokens.KEY_OUTLINE_WIDTH * density
                canvas.drawRoundRect(cell.rect, radius, radius, paint)
                paint.style = Paint.Style.FILL
            }
            val foreground =
                when {
                    shiftLocked -> ui.onAccent
                    cursorKey || shiftActive -> ui.accentInk
                    else -> ui.text
                }
            val drawable =
                when (cell.key) {
                    Keys.GLOBE -> {
                        icons["globe"]
                    }

                    Keys.SHIFT -> {
                        icons[
                            if (capsLocked) {
                                "locked"
                            } else if (shifted) {
                                "shifted"
                            } else {
                                "shift"
                            },
                        ]
                    }

                    Keys.BACKSPACE -> {
                        icons["delete"]
                    }

                    Keys.PAD -> {
                        icons["pad"]
                    }

                    Keys.ENTER -> {
                        enterDrawable
                    }

                    else -> {
                        null
                    }
                }
            if (drawable !=
                null
            ) {
                drawIcon(canvas, drawable, cell.rect, foreground)
            } else {
                drawLabel(canvas, label(cell.key), cell.rect, foreground)
            }
            canvas.restore()
        }
        if (releasedAt.isNotEmpty()) postInvalidateOnAnimation()
        // Accessibility's virtual focus is independent of the pressed key.
        access.focusedBounds()?.let { bounds ->
            paint.color = ui.controlAccent
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = Tokens.FOCUS_WIDTH * density
            canvas.drawRoundRect(bounds, radius, radius, paint)
            paint.style = Paint.Style.FILL
        }
        if (isFocused) {
            paint.color = ui.accentInk
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = Tokens.FOCUS_WIDTH * density
            focusBounds.set(density, density, width - density, height - density)
            canvas.drawRoundRect(focusBounds, radius, radius, paint)
            paint.style = Paint.Style.FILL
        }
        popup?.takeIf { showPreview && alts.isEmpty() }?.let { drawPreview(canvas, it, radius) }
        if (alts.isNotEmpty()) {
            altStrip.set(altRects.first().left, altRects.first().top, altRects.last().right, altRects.last().bottom)
            paint.color = ui.keyEdge
            canvas.drawRoundRect(altStrip.left, altStrip.top + 2 * edge, altStrip.right, altStrip.bottom + 2 * edge, radius, radius, paint)
            paint.color = ui.raised
            canvas.drawRoundRect(
                altStrip,
                radius,
                radius,
                paint,
            )
            paint.color = ui.keyEdge
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = Tokens.KEY_OUTLINE_WIDTH * density
            canvas.drawRoundRect(altStrip, radius, radius, paint)
            paint.style = Paint.Style.FILL
            alts.forEachIndexed { i, value ->
                if (i == altSelected) {
                    paint.color = ui.accent
                    canvas.drawRoundRect(altRects[i], radius, radius, paint)
                }
                drawLabel(canvas, value, altRects[i], if (i == altSelected) ui.onAccent else ui.text, Tokens.KEY_POPUP)
            }
        }
    }

    private fun label(key: String) =
        when (key) {
            Keys.LETTERS -> {
                language.lettersLabel
            }

            Keys.SYMBOLS -> {
                language.symbolsLabel
            }

            Keys.SPACE -> {
                if (isCursorScrubbing) context.getString(R.string.key_move_cursor) else language.label
            }

            Keys.ENTER -> {
                enterLabel
            }

            else -> {
                if (shifted || capsLocked) key.uppercase(Locale.ROOT) else key
            }
        }

    private fun drawLabel(
        canvas: Canvas,
        value: String,
        rect: RectF,
        foreground: Int,
        size: Float? = null,
    ) {
        textPaint.color = foreground
        textPaint.textSize = (size ?: if (value.length > 2) Tokens.KEY_LABEL_LONG else Tokens.KEY_LABEL) * density
        val available = (rect.width() - Tokens.SPACE_2 * density).coerceAtLeast(1f)
        val measured = textPaint.measureText(value)
        if (measured > available) textPaint.textSize *= available / measured
        // Isolate neutral operator labels from the Arabic layout without changing key codes.
        val display = if (value == Keys.MORE_SYMBOLS || value == language.symbolsLabel) "\u2066$value\u2069" else value
        canvas.drawText(display, rect.centerX(), rect.centerY() - (textPaint.ascent() + textPaint.descent()) / 2, textPaint)
    }

    private fun drawIcon(
        canvas: Canvas,
        drawable: Drawable,
        rect: RectF,
        foreground: Int,
    ) {
        val size = minOf(Tokens.ICON * density, rect.width() - gap, rect.height() - gap).toInt()
        drawable.setTint(foreground)
        drawable.setBounds(
            (rect.centerX() - size / 2).toInt(),
            (rect.centerY() - size / 2).toInt(),
            (rect.centerX() + size / 2).toInt(),
            (
                rect.centerY() +
                    size / 2
            ).toInt(),
        )
        drawable.draw(canvas)
    }

    private fun icon(res: Int): Drawable = resources.getDrawable(res, context.theme).mutate()

    private fun drawPreview(
        canvas: Canvas,
        cell: Cell,
        radius: Float,
    ) {
        val rect = cell.rect
        val topAllowance = -(Tokens.TOOLBAR_HEIGHT * density)
        previewBubble.set(
            rect.left - rect.width() * .2f,
            (rect.top - activeRowHeight * .55f).coerceAtLeast(topAllowance),
            rect.right + rect.width() * .2f,
            rect.bottom,
        )
        previewBubble.offset((-previewBubble.left).coerceAtLeast(0f), 0f)
        previewBubble.offset(-(previewBubble.right - width).coerceAtLeast(0f), 0f)
        // A short ease-out grow from the key gives the bubble motion without delaying the letter.
        val t = if (animationsEnabled()) ((now() - previewStart) / Tokens.MOTION_INSTANT.toFloat()).coerceIn(0f, 1f) else 1f
        val eased = 1f - (1f - t) * (1f - t)
        val scale = .82f + .18f * eased
        canvas.save()
        canvas.scale(scale, scale, previewBubble.centerX(), rect.bottom)
        paint.color = ui.keyEdge
        canvas.drawRoundRect(
            previewBubble.left,
            previewBubble.top + 2 * density,
            previewBubble.right,
            previewBubble.bottom + density,
            radius,
            radius,
            paint,
        )
        paint.color = ui.raised
        canvas.drawRoundRect(previewBubble, radius, radius, paint)
        paint.color = ui.keyEdge
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = Tokens.KEY_OUTLINE_WIDTH * density
        canvas.drawRoundRect(previewBubble, radius, radius, paint)
        paint.style = Paint.Style.FILL
        previewLabelBounds.set(previewBubble.left, previewBubble.top, previewBubble.right, previewBubble.top + rowHeight * .65f)
        drawLabel(canvas, label(cell.key), previewLabelBounds, ui.text, Tokens.KEY_POPUP)
        canvas.restore()
        if (t < 1f) postInvalidateOnAnimation()
    }

    private fun keyAt(
        x: Float,
        y: Float,
        applyGravity: Boolean = false,
    ): Cell? {
        geometry()
        if (x < 0 || x >= width || y < 0 || y >= drawnKeysHeight) return null
        val row = (y / activeRowHeight).toInt().coerceAtMost(rows.lastIndex)
        // Gaps are part of the closest key's target, but only within the same row.
        val candidates = cells.filter { it.row == row }
        val geometric =
            candidates.firstOrNull { x >= it.rect.left && x <= it.rect.right }
                ?: candidates.minByOrNull { minOf(abs(it.rect.left - x), abs(it.rect.right - x)) }?.takeUnless {
                    splitActive && minOf(abs(it.rect.left - x), abs(it.rect.right - x)) > gap
                }
                ?: return null
        return if (applyGravity) applyKeyGravity(geometric, x, y) else geometric
    }

    /**
     * Border-only dynamic hitbox assist on initial touch-down: never overrides the center 60% of a key,
     * never changes visual layout, and only pulls a border tap toward an adjacent letter with an
     * overwhelmingly higher next-letter probability for the active prefix.
     */
    private fun applyKeyGravity(
        hit: Cell,
        x: Float,
        y: Float,
    ): Cell {
        val weights = nextLetterWeights
        if (weights.isEmpty() || layout != language.layout || hit.kind != KeyKind.CHAR) return hit
        val hitChar =
            hit.key
                .singleOrNull()
                ?.lowercaseChar()
                ?.takeIf(Char::isLetter) ?: return hit
        val coreInsetX = hit.rect.width() * KEY_GRAVITY_CORE_INSET_X
        val coreInsetY = hit.rect.height() * KEY_GRAVITY_CORE_INSET_Y
        if (x >= hit.rect.left + coreInsetX && x <= hit.rect.right - coreInsetX &&
            y >= hit.rect.top + coreInsetY && y <= hit.rect.bottom - coreInsetY
        ) {
            return hit
        }
        val hitProb = weights[hitChar] ?: 0f
        val maxShiftX = minOf(hit.rect.width() * KEY_GRAVITY_MAX_SHIFT_X, KEY_GRAVITY_MAX_SHIFT_X_DP * density)
        val maxShiftY = minOf(hit.rect.height() * KEY_GRAVITY_MAX_SHIFT_Y, KEY_GRAVITY_MAX_SHIFT_Y_DP * density)
        if (maxShiftX <= 0f || maxShiftY <= 0f) return hit

        var bestCell: Cell? = null
        var bestScore = 0f
        for (cell in cells) {
            if (cell == hit || cell.kind != KeyKind.CHAR || abs(cell.row - hit.row) > 1) continue
            val ch =
                cell.key
                    .singleOrNull()
                    ?.lowercaseChar()
                    ?.takeIf(Char::isLetter) ?: continue
            val prob = weights[ch] ?: 0f
            if (prob < KEY_GRAVITY_MIN_PROB) continue
            if (hitProb >= KEY_GRAVITY_LOW_HIT_PROB && prob < hitProb * KEY_GRAVITY_MIN_RATIO) continue
            val dx =
                when {
                    x < cell.rect.left -> cell.rect.left - x
                    x > cell.rect.right -> x - cell.rect.right
                    else -> 0f
                }
            val dy =
                when {
                    y < cell.rect.top -> cell.rect.top - y
                    y > cell.rect.bottom -> y - cell.rect.bottom
                    else -> 0f
                }
            if (dx > maxShiftX || dy > maxShiftY) continue
            val nx = dx / maxShiftX
            val ny = dy / maxShiftY
            if (nx * nx + ny * ny > 1f) continue
            val score = prob / (1f + nx + ny)
            if (score > bestScore) {
                bestScore = score
                bestCell = cell
            }
        }
        return bestCell ?: hit
    }

    /** Keep the pressed key sticky across tiny lift-off micro-drift while still allowing deliberate slides. */
    private fun withinKeyHysteresis(
        active: Cell,
        x: Float,
        y: Float,
    ): Boolean {
        val marginX = minOf(active.rect.width() * KEY_HYSTERESIS_FRACTION, KEY_HYSTERESIS_MAX_DP * density)
        val marginY = minOf(active.rect.height() * KEY_HYSTERESIS_FRACTION, KEY_HYSTERESIS_MAX_DP * density)
        if (x >= active.rect.left - marginX && x <= active.rect.right + marginX &&
            y >= active.rect.top - marginY && y <= active.rect.bottom + marginY
        ) {
            return true
        }
        if (active == origin && !movedToOtherKey) {
            val dx = x - downX
            val dy = y - downY
            val dragLimit = minOf(active.rect.width() * KEY_ORIGIN_DRAG_FRACTION, touchSlop * 0.85f)
            if (dx * dx + dy * dy <= dragLimit * dragLimit) return true
        }
        return false
    }

    private fun showAlternates(base: Cell) {
        val extra = language.alternatesFor(base.key) ?: return
        alts = (listOf(base.key) + extra).map { if (shifted || capsLocked) it.uppercase(Locale.ROOT) else it }
        val cellWidth = minOf(maxOf(base.rect.width(), Tokens.STRIP_HEIGHT * density), width.toFloat() / alts.size)
        val left = (base.rect.centerX() - cellWidth / 2).coerceIn(0f, (width - cellWidth * alts.size).coerceAtLeast(0f))
        val stripHeight = minOf(activeRowHeight, Tokens.TARGET_MIN * density)
        val top = (base.rect.top - stripHeight - gap).coerceAtLeast(-(Tokens.TOOLBAR_HEIGHT * density))
        altRects = alts.indices.map { RectF(left + it * cellWidth, top, left + (it + 1) * cellWidth, top + stripHeight) }
        altSelected = 0
        altOriginX = lastX
        setPopup(null)
        invalidate()
    }

    private fun updatePressed(cell: Cell?) {
        if (cell == current) return
        removeCallbacks(hold)
        removeCallbacks(repeatDelete)
        fadeOut(current)
        current = cell
        setPopup(cell?.takeIf { it.kind == KeyKind.CHAR })
        invalidate()
    }

    fun cancelTouch() {
        removeCallbacks(hold)
        removeCallbacks(repeatDelete)
        removeCallbacks(hidePopup)
        if (deleteSwiping) {
            deleteSwiping = false
            deleteSteps = 0
            onDeleteSwipeEnd(false)
        }
        if (pointer != MotionEvent.INVALID_POINTER_ID) fadeOut(current)
        pointer = MotionEvent.INVALID_POINTER_ID
        origin = null
        current = null
        movedToOtherKey = false
        popup = null
        alts = emptyList()
        altRects = emptyList()
        deleteRepeated = false
        if (isCursorScrubbing) {
            isCursorScrubbing = false
            onCursorScrubEnd()
        }
        invalidate()
    }

    private val access by lazy {
        KeyboardAccessibility(this, {
            geometry()
            cells.map { AccessibleKey(it.rect, it.key, accessibleLabel(it.key), language.alternatesFor(it.key) != null) }
        }, onKey, { key ->
            val values =
                (listOf(key) + language.alternatesFor(key).orEmpty()).map {
                    if (shifted ||
                        capsLocked
                    ) {
                        it.uppercase(Locale.ROOT)
                    } else {
                        it
                    }
                }
            android.widget.PopupMenu(context, this).apply {
                values.forEach { menu.add(it) }
                setOnMenuItemClickListener { item ->
                    onKey(item.title.toString())
                    true
                }
                show()
            }
        })
    }

    private fun accessibleLabel(key: String) =
        when (key) {
            Keys.SHIFT -> {
                context.getString(
                    if (capsLocked) {
                        R.string.key_caps_lock_on
                    } else if (shifted) {
                        R.string.key_shift_on
                    } else {
                        R.string.key_shift
                    },
                )
            }

            Keys.GLOBE -> {
                context.getString(R.string.key_change_language)
            }

            Keys.BACKSPACE -> {
                context.getString(R.string.key_backspace)
            }

            Keys.ENTER -> {
                enterLabel
            }

            Keys.SPACE -> {
                context.getString(R.string.key_space)
            }

            Keys.SYMBOLS -> {
                context.getString(R.string.key_numbers_symbols)
            }

            Keys.MORE_SYMBOLS -> {
                context.getString(R.string.key_more_symbols)
            }

            Keys.PAD -> {
                context.getString(R.string.key_number_pad)
            }

            Keys.LETTERS -> {
                context.getString(R.string.key_letters)
            }

            else -> {
                label(key)
            }
        }

    override fun getAccessibilityNodeProvider(): android.view.accessibility.AccessibilityNodeProvider? = if (touchReady) access else null

    override fun dispatchHoverEvent(event: MotionEvent): Boolean = access.hover(event) || super.dispatchHoverEvent(event)

    private var touchReady = false

    init {
        touchReady = true
    }

    override fun onDetachedFromWindow() {
        cancelTouch()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (touchReady &&
            visibility != VISIBLE
        ) {
            cancelTouch()
        }
    }

    override fun onVisibilityChanged(
        changedView: View,
        visibility: Int,
    ) {
        super.onVisibilityChanged(changedView, visibility)
        if (touchReady &&
            visibility != VISIBLE
        ) {
            cancelTouch()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                beginTouch(event.x, event.y, event.getPointerId(0))
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // Roll over to the new finger only after committing the prior ordinary tap.
                // Its later UP is ignored, so fast two-thumb typing never emits it twice.
                if (!isCursorScrubbing && alts.isEmpty()) {
                    if (pointer != MotionEvent.INVALID_POINTER_ID) release(lastX, lastY)
                    beginTouch(event.getX(event.actionIndex), event.getY(event.actionIndex), event.getPointerId(event.actionIndex))
                }
            }

            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(pointer)
                if (index < 0) {
                    cancelTouch()
                    return true
                }
                val x = event.getX(index)
                val y = event.getY(index)
                lastX = x
                lastY = y
                when {
                    alts.isNotEmpty() -> {
                        // Staying over the original key keeps the base selected even if the strip was clamped.
                        val nextAlt =
                            if (abs(x - altOriginX) < touchSlop && y >= (origin?.rect?.top ?: 0f)) {
                                0
                            } else {
                                ((x - altRects.first().left) / altRects.first().width()).toInt().coerceIn(0, alts.lastIndex)
                            }
                        if (nextAlt != altSelected) {
                            altSelected = nextAlt
                            invalidate()
                        }
                    }

                    origin?.key == Keys.BACKSPACE && (deleteSwiping || startsDeleteSwipe(x)) -> {
                        if (!deleteSwiping) {
                            deleteSwiping = true
                            removeCallbacks(repeatDelete)
                            invalidate()
                        }
                        val steps = ((downX - x) / (DELETE_SWIPE_STEP_DP * density)).toInt().coerceAtLeast(0)
                        if (steps != deleteSteps) {
                            deleteSteps = steps
                            onDeleteSwipe(steps)
                        }
                    }

                    origin?.key == Keys.BACKSPACE -> {
                        // Tolerate thumb drift, but leaving backspace stops the repeat and never types a neighbor.
                        val bounds = origin?.rect
                        if (bounds != null &&
                            (
                                x < bounds.left - touchSlop || x > bounds.right + touchSlop ||
                                    y < bounds.top - touchSlop || y > bounds.bottom + touchSlop
                            )
                        ) {
                            updatePressed(null)
                        }
                    }

                    origin?.key == Keys.SPACE -> {
                        trackSpaceMotion(event, index)
                    }

                    else -> {
                        val active = current
                        val target = keyAt(x, y)
                        if (active != null && target != active) {
                            val keepCurrent =
                                if (target == null) {
                                    x >= -touchSlop && x <= width + touchSlop &&
                                        y >= -touchSlop && y <= drawnKeysHeight + touchSlop
                                } else {
                                    withinKeyHysteresis(active, x, y)
                                }
                            if (!keepCurrent) {
                                movedToOtherKey = true
                                updatePressed(target)
                            }
                        } else if (active == null && target != null) {
                            movedToOtherKey = true
                            updatePressed(target)
                        }
                    }
                }
            }

            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                val index = event.actionIndex
                if (event.getPointerId(index) == pointer) {
                    if (origin?.key == Keys.SPACE) trackSpaceMotion(event, index)
                    release(event.getX(index), event.getY(index))
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                cancelTouch()
            }
        }
        return true
    }

    private fun beginCursorScrub(anchorX: Float) {
        removeCallbacks(hold)
        isCursorScrubbing = true
        cursorDrag.start(anchorX / density)
        setPopup(null)
        performHapticFeedback(HapticFeedbackConstants.GESTURE_START)
        invalidate()
    }

    private fun trackSpaceMotion(
        event: MotionEvent,
        index: Int,
    ) {
        if (!cursorScrubEnabled) return
        var steps = 0

        fun sample(
            x: Float,
            y: Float,
        ) {
            if (!isCursorScrubbing) {
                val dx = x - downX
                val dy = abs(y - downY)
                val threshold = touchSlop * 1.5f
                if (dy > touchSlop && dy >= abs(dx)) removeCallbacks(hold)
                if (abs(dx) <= threshold || abs(dx) <= dy) return
                // Consume only the dead zone, not the rest of the sample that crossed it.
                beginCursorScrub(downX + if (dx > 0f) threshold else -threshold)
            }
            val delta = cursorDrag.move(x / density)
            if ((steps > 0 && delta < 0) || (steps < 0 && delta > 0)) {
                // Don't net opposite steps: the editor may have clamped the first run at an edge.
                onCursorMove(steps)
                steps = 0
            }
            steps += delta
        }

        for (i in 0 until event.historySize) sample(event.getHistoricalX(index, i), event.getHistoricalY(index, i))
        sample(event.getX(index), event.getY(index))
        if (steps != 0) onCursorMove(steps)
    }

    private fun performKeyFeedback(key: String) {
        if (settings.hapticFeedback) {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
        if (settings.keySound) {
            val effect =
                when (key) {
                    Keys.BACKSPACE -> AudioManager.FX_KEYPRESS_DELETE
                    Keys.SPACE -> AudioManager.FX_KEYPRESS_SPACEBAR
                    Keys.ENTER -> AudioManager.FX_KEYPRESS_RETURN
                    else -> AudioManager.FX_KEYPRESS_STANDARD
                }
            audioManager?.playSoundEffect(effect)
        }
    }

    private fun startsDeleteSwipe(x: Float) = !deleteRepeated && downX - x > DELETE_SWIPE_START_DP * density

    private fun beginTouch(
        x: Float,
        y: Float,
        id: Int,
    ) {
        cancelTouch()
        pointer = id
        downX = x
        downY = y
        lastX = x
        lastY = y
        movedToOtherKey = false
        origin = keyAt(x, y, applyGravity = true)
        current = origin
        setPopup(origin?.takeIf { it.kind == KeyKind.CHAR })
        val key = origin?.key
        if (key != null) performKeyFeedback(key)
        if ((key == Keys.SPACE && cursorScrubEnabled) || (key != null && language.alternatesFor(key) != null)) {
            postDelayed(hold, Tokens.MOTION_HOLD)
        }
        if (key == Keys.BACKSPACE) {
            deleteStart = now()
            repeatWords = canRepeatWords()
            characterRepeats = 0
            wordRepeatStartedAt = null
            onKey(Keys.BACKSPACE)
            if (pointer == id && current?.key == Keys.BACKSPACE) postDelayed(repeatDelete, DELETE_HOLD_DELAY_MS)
        }
        invalidate()
    }

    private fun release(
        x: Float,
        y: Float,
    ) {
        if (deleteSwiping) {
            val commit = deleteSteps > 0
            deleteSwiping = false
            deleteSteps = 0
            cancelTouch()
            onDeleteSwipeEnd(commit)
            return
        }
        val base = origin
        val picked = current
        val landedDownX = downX
        val landedDownY = downY
        val stayedOnOrigin = picked != null && picked == base && !movedToOtherKey
        val alternate = alts.getOrNull(altSelected)
        val wasScrubbing = isCursorScrubbing
        val releasedCell = keyAt(x, y)
        val preview = popup
        cancelTouch()
        when {
            alternate != null -> {
                onKey(alternate)
            }

            wasScrubbing || base?.key == Keys.BACKSPACE -> {
                Unit
            }

            base?.key == Keys.SPACE && (releasedCell?.key == Keys.SPACE || withinKeyHysteresis(base, x, y)) -> {
                onKey(Keys.SPACE)
            }

            releasedCell != null && picked != null && picked.key != Keys.SPACE -> {
                val letter = picked.key.singleOrNull()?.lowercaseChar()
                val callback = onTouchKey
                val sampleX = if (stayedOnOrigin) landedDownX * LANDING_WEIGHT + x * (1f - LANDING_WEIGHT) else x
                val sampleY = if (stayedOnOrigin) landedDownY * LANDING_WEIGHT + y * (1f - LANDING_WEIGHT) else y
                if (picked.kind == KeyKind.CHAR && letter != null && letter.isLetter() &&
                    (releasedCell.key == picked.key || stayedOnOrigin) &&
                    sampleX.isFinite() && sampleY.isFinite() && callback != null
                ) {
                    callback(picked.key, TouchSample(letter, sampleX, sampleY, touchGeometry))
                } else {
                    onKey(picked.key)
                }
                if (showPreview && preview != null) {
                    popup = preview
                    postDelayed(hidePopup, if (animationsEnabled()) Tokens.MOTION_FAST else 0L)
                }
            }
        }
    }

    private companion object {
        const val DELETE_HOLD_DELAY_MS = 275L
        const val DELETE_CHARACTER_REPEATS = 5
        const val DELETE_CHARACTER_INITIAL_MS = 80L
        const val DELETE_CHARACTER_STEP_MS = 8L
        const val DELETE_CHARACTER_MIN_MS = 55L
        const val DELETE_WORD_TARGET_MS = 800L
        const val DELETE_WORD_PAUSE_MS = 170L
        const val DELETE_WORD_INITIAL_MS = 140L
        const val DELETE_WORD_MIN_MS = 75L
        const val DELETE_WORD_RAMP_MS = 1_600L
        const val DELETE_SWIPE_START_DP = 20
        const val DELETE_SWIPE_STEP_DP = 28
        const val KEY_HYSTERESIS_FRACTION = 0.22f
        const val KEY_HYSTERESIS_MAX_DP = 10f
        const val KEY_ORIGIN_DRAG_FRACTION = 0.35f
        const val LANDING_WEIGHT = 0.75f
        const val KEY_GRAVITY_CORE_INSET_X = 0.20f
        const val KEY_GRAVITY_CORE_INSET_Y = 0.16f
        const val KEY_GRAVITY_MAX_SHIFT_X = 0.20f
        const val KEY_GRAVITY_MAX_SHIFT_X_DP = 9f
        const val KEY_GRAVITY_MAX_SHIFT_Y = 0.14f
        const val KEY_GRAVITY_MAX_SHIFT_Y_DP = 6f
        const val KEY_GRAVITY_MIN_PROB = 0.15f
        const val KEY_GRAVITY_LOW_HIT_PROB = 0.02f
        const val KEY_GRAVITY_MIN_RATIO = 4.0f
    }
}
