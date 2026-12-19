package com.m57.mboard

import android.content.ActivityNotFoundException
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.inputmethodservice.InputMethodService
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.text.TextDirectionHeuristics
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.m57.mboard.KeyboardView.DeleteRepeat
import java.util.Locale

class MboardService : InputMethodService() {
    private enum class Mode { KEYS, CLIPBOARD, CLIPBOARD_SEARCH, EMOJI, EMOJI_SEARCH, CALCULATOR }

    private var mode = Mode.KEYS
    private val emojiLoader =
        java.util.concurrent.Executors
            .newSingleThreadExecutor()
    private val planExecutor =
        java.util.concurrent.Executors
            .newSingleThreadExecutor()
    private val emojiHandler = android.os.Handler(android.os.Looper.getMainLooper())

    @Volatile private var destroyed = false

    @Volatile private var planRequestId = 0L
    private var stripRevision = 0L
    private var lastPlannedSnapshot: PlanSnapshot? = null

    private data class PlanSnapshot(
        val generation: Long,
        val revision: Long,
        val editToken: Long,
        val editorText: StripPlanner.EditorText,
        val languageCode: String,
        val dialect: Boolean,
        val autoCorrect: Boolean,
        val useLearnedHistory: Boolean,
        val arabizi: Boolean,
        val arabiziReady: Boolean,
        val shifted: Boolean,
        val capsLocked: Boolean,
        val emojiSuggestions: Boolean,
        val privateSession: Boolean,
        val appPrivate: Boolean,
        val phrases: List<String>,
        val touchSignature: Int,
    )

    private fun touchSignature(touches: List<TouchSample?>): Int {
        if (touches.isEmpty()) return 0
        var h = touches.size
        for (t in touches) {
            h = 31 * h +
                if (t == null) {
                    0
                } else {
                    ((t.key.code * 31 + (t.x * 10f).toInt()) * 31 + (t.y * 10f).toInt())
                }
        }
        return h
    }

    private fun invalidateStripPlan() {
        stripRevision++
        lastPlannedSnapshot = null
    }

    private var emojiLoadFailed = false
    private var keyboard: KeyboardView? = null
    private var clipPanel: ClipboardPanel? = null
    private var emojiPanel: EmojiPanel? = null
    private var keyboardSurface: OneHandSurface? = null
    private var auxiliary: LinearLayout? = null
    private var panelBody: FrameLayout? = null
    private var toolbar: LinearLayout? = null
    private var toolbarScroll: HorizontalScrollView? = null
    private var searchBar: LinearLayout? = null
    private var searchBackButton: ImageButton? = null
    private var searchQueryView: TextView? = null
    private var searchClearButton: ImageButton? = null
    private var keyboardRoot: View? = null
    private lateinit var ui: BoardUi
    private lateinit var settings: BoardSettings
    private lateinit var clips: ClipStore
    private lateinit var phrases: PhraseStore
    private lateinit var emojiHistory: EmojiHistory
    private lateinit var words: WordSuggestions
    private lateinit var userWords: UserWords
    private lateinit var stripPlanner: StripPlanner
    private val predictionTrail = PredictionTrail()

    private data class PressDeleteSnapshot(
        val before: String,
        val caret: Int,
        val composing: Boolean,
    )

    // Backspace fires on touch-down; a swipe that follows puts back the exact slice the editor deleted.
    private var pressDeleteSnapshot: PressDeleteSnapshot? = null
    private var swipeCursor = -1
    private var swipeBefore: String? = null
    private var swipeLength = 0
    private lateinit var clipboard: ClipboardManager
    private var language = Languages.ALL.first()
    private var visualKey = ""
    private var query = ""
    private var lastShift = 0L
    private lateinit var input: InputController
    private var privateSession = false
    private var privateSessionPackage: String? = null
    private var lastClipStamp = 0L
    private var fieldPolicy = SuggestionPolicy.classify(0)
    private val appPrivate get() = fieldPolicy.noPersonalizedLearning
    private val historyPaused get() = privateSession || fieldPolicy.password || appPrivate
    private var editorGeneration = 0L
    private var editToken = 0L
    private var lastReadEditorText: StripPlanner.EditorText? = null
    private var staleEditorText: StripPlanner.EditorText? = null
    private var staleEditUntil = 0L
    private var suggestionStrip: SuggestionStrip? = null
    private val suggestionHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val refreshSuggestions =
        Runnable {
            if (!destroyed && mode == Mode.KEYS && isInputViewShown) updateAuxiliary()
        }
    private val refreshAfterDeleteRepeat =
        Runnable {
            if (!destroyed && isInputViewShown && keyboard?.isCursorScrubbing != true) {
                updateCapitalization()
                updateAuxiliary()
            }
        }
    private val refreshAfterCursorScrub =
        Runnable {
            if (!destroyed && mode == Mode.KEYS && isInputViewShown && keyboard?.isCursorScrubbing != true) {
                updateCapitalization()
                updateAuxiliary()
            }
        }
    private var defaultLayout = language.layout
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { recordClip() }
    private val settingsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key -> settingsChanged(key) }

    override fun onCreate() {
        Log.i(
            "mboard.startup",
            "service onCreate start: elapsedRealtime=${SystemClock.elapsedRealtime()} uptimeMillis=${SystemClock.uptimeMillis()}",
        )
        super.onCreate()
        settings = BoardSettings(this)
        language = settings.language
        clips = ClipStore(this)
        phrases = PhraseStore(this)
        emojiHistory = EmojiHistory(this)
        words = WordSuggestions(this)
        userWords = UserWords.shared(this)
        stripPlanner = StripPlanner(words, { userWords }, predictionTrail, rejectedCorrections)
        input = InputController(editorPort, stripPlanner, predictionTrail, rejectedCorrections, inputHost)
        clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.addPrimaryClipChangedListener(clipListener)
        settings.registerListener(settingsListener)
        emojiLoader.execute {
            val failed =
                try {
                    Emojis.all(applicationContext)
                    false
                } catch (_: java.io.IOException) {
                    true
                }
            if (!destroyed) {
                emojiHandler.post {
                    if (!destroyed) {
                        emojiLoadFailed = failed
                        emojiPanel?.loadFailed = failed
                        emojiPanel?.refresh()
                        if (mode == Mode.EMOJI_SEARCH) updateAuxiliary()
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        destroyed = true
        planRequestId++
        emojiLoader.shutdownNow()
        planExecutor.shutdownNow()
        emojiHandler.removeCallbacksAndMessages(null)
        keyboard?.cancelTouch()
        emojiPanel?.cancelInteractions()
        TrackpadService.connected?.dismiss()
        clipboard.removePrimaryClipChangedListener(clipListener)
        settings.unregisterListener(settingsListener)
        suggestionHandler.removeCallbacksAndMessages(null)
        userWords.save()
        words.close()
        super.onDestroy()
    }

    private fun settingsChanged(key: String?) {
        if (key == BoardSettings.ENABLED_LANGUAGES && !settings.isLanguageEnabled(language)) {
            applyLanguage(settings.language)
        }
        val previous = keyboard ?: return
        if (!isInputViewShown) return // onStartInputView applies hidden-view changes before it is shown again.
        if (visualKey != settings.visualKey()) {
            val previousMode = mode
            val previousLayout = previous.layout
            val previousShift = previous.shifted
            val previousCaps = previous.capsLocked
            val previousQuery = query
            setInputView(onCreateInputView())
            setMode(previousMode)
            query = previousQuery
            keyboard?.layout = previousLayout
            keyboard?.shifted = previousShift
            keyboard?.capsLocked = previousCaps
        } else {
            applyLiveSettings()
        }
        if (key == "capitalize" && !settings.autoCapitalize && keyboard?.capsLocked != true) keyboard?.shifted = false
        if (key == "suggestions" && settings.suggestions) {
            loadWords()
        }
        invalidateStripPlan()
        updateAuxiliary()
    }

    private fun applyLiveSettings() {
        val kv = keyboard ?: return
        kv.showPreview = settings.keyPreview && !fieldPolicy.maskedPassword
        kv.rowHeightDp = settings.rowHeightDp
        kv.showNumberRow = settings.numberRow
        kv.splitWide = settings.splitWide
        keyboardSurface?.setMode(settings.oneHandMode)
        if (mode == Mode.CLIPBOARD) clipPanel?.refresh()
        panelBody?.let { body ->
            val clipboardOpen = mode == Mode.CLIPBOARD || mode == Mode.EMOJI
            val height = kv.keysHeight + if (clipboardOpen && stripNeeded()) ui.dp(Tokens.STRIP_HEIGHT) else 0
            if (body.layoutParams != null && body.layoutParams.height != height) {
                body.layoutParams = body.layoutParams.apply { this.height = height }
            }
        }
    }

    private fun clearStaleEditorText() {
        staleEditorText = null
        staleEditUntil = 0L
    }

    private fun markEditorMutated(trackStale: Boolean = true) {
        editToken++
        keyboard?.setNextLetterWeights(emptyMap())
        val prior = lastReadEditorText
        if (trackStale && prior?.before != null) {
            staleEditorText = prior
            staleEditUntil = SystemClock.uptimeMillis() + STALE_EDIT_WINDOW_MS
        } else {
            clearStaleEditorText()
        }
    }

    private fun resetEditorState() {
        input.finishComposing()
        input.reset()
        predictionTrail.reset()
        pressDeleteSnapshot = null
        swipeCursor = -1
        swipeBefore = null
        swipeLength = 0
        editorGeneration++
        editToken++
        lastReadEditorText = null
        clearStaleEditorText()
        planRequestId++
        invalidateStripPlan()
        suggestionStrip?.render(emptyList(), "", editorGeneration, getString(R.string.strip_no_editor), editToken = editToken)
        suggestionHandler.removeCallbacks(refreshSuggestions)
        suggestionHandler.removeCallbacks(refreshAfterDeleteRepeat)
        keyboard?.cancelTouch()
        keyboard?.setNextLetterWeights(emptyMap())
        suggestionHandler.removeCallbacks(refreshAfterCursorScrub)
        query = ""
    }

    override fun onFinishInput() {
        resetEditorState()
        input.forgetSpace()
        lastShift = 0L
        super.onFinishInput()
    }

    override fun onEvaluateFullscreenMode() = false

    private fun markCurrentClipSeen() {
        try {
            val stamp = clipboard.primaryClipDescription?.timestamp ?: return
            if (stamp != 0L) lastClipStamp = stamp
        } catch (_: SecurityException) {
            // Clipboard metadata may not be accessible while unfocused.
        }
    }

    private fun recordClip() {
        // Notifications also arrive while a living IME is hidden: never collect in the background.
        if (!isInputViewShown) return
        try {
            val desc = clipboard.primaryClipDescription ?: return
            val stamp = desc.timestamp
            if (stamp == lastClipStamp) return
            if (historyPaused || !settings.clipboardHistory ||
                desc.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true
            ) {
                // Mark private, sensitive, or disabled copies as seen so leaving private mode never sweeps them in later.
                lastClipStamp = stamp
                return
            }
            val clip = clipboard.primaryClip ?: return
            if (clip.itemCount == 0 || clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true) {
                lastClipStamp = clip.description.timestamp
                return
            }
            // Each copy is saved once: a clip the user deleted from history is not re-added on the next open.
            val clipStamp = clip.description.timestamp
            if (clipStamp == lastClipStamp) return
            lastClipStamp = clipStamp
            // Do not resolve arbitrary content URIs to read their contents.
            val text = clip.getItemAt(0).text?.toString() ?: return
            clips.add(text)
            if (mode == Mode.CLIPBOARD) clipPanel?.refresh()
            if (mode == Mode.CLIPBOARD_SEARCH) updateAuxiliary()
        } catch (_: SecurityException) {
            // Access may be revoked between the notification and the read.
        }
    }

    private fun syncPrivacyState() {
        val paused = historyPaused
        clipPanel?.historyPaused = paused
        emojiPanel?.recordingEnabled = !paused
        emojiPanel?.privateMode = paused
        if (mode == Mode.CLIPBOARD) clipPanel?.refresh()
        if (mode == Mode.EMOJI) emojiPanel?.refresh()
        keyboardSurface?.refreshEmoji()
    }

    override fun onCreateInputView(): View {
        ui = BoardUi(this)
        visualKey = settings.visualKey()
        val kv =
            KeyboardView(this, ::onKey, ::moveCursor, ::deleteSwipe, ::deleteSwipeEnd, ::canRepeatWords, ::repeatDelete) {
                suggestionHandler.removeCallbacks(refreshAfterCursorScrub)
                suggestionHandler.postDelayed(refreshAfterCursorScrub, CURSOR_REFRESH_MS)
            }
        kv.onTouchKey = ::onKey
        keyboard = kv
        kv.language = language
        kv.layout = defaultLayout
        kv.showPreview = settings.keyPreview && !fieldPolicy.maskedPassword
        clipPanel =
            ClipboardPanel(
                this,
                clips,
                onPaste = ::paste,
                onSearch = { setMode(Mode.CLIPBOARD_SEARCH) },
                onOpenSettings = ::openSettings,
            ).apply { historyPaused = this@MboardService.historyPaused }
        emojiPanel =
            EmojiPanel(
                this,
                onBackToKeys = { setMode(Mode.KEYS) },
                onSearch = { setMode(Mode.EMOJI_SEARCH) },
                onPick = ::pasteEmoji,
                onBackspace = ::backspaceFromEmojiPanel,
                onRepeatBackspace = ::repeatBackspaceFromEmojiPanel,
            ) { keyboardSurface?.refreshEmoji() }.apply {
                loadFailed = emojiLoadFailed
                recordingEnabled = !historyPaused
                privateMode = historyPaused
            }
        toolbar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        toolbarScroll =
            HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                isHorizontalFadingEdgeEnabled = true
                setFadingEdgeLength(ui.dp(Tokens.SPACE_5))
                addView(toolbar)
            }
        searchBar = buildSearchBar().apply { visibility = View.GONE }
        auxiliary =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        suggestionStrip = SuggestionStrip(this, ::acceptSuggestion)
        val body =
            FrameLayout(this).apply {
                clipChildren = false
                clipToPadding = false
            }
        panelBody = body
        val fill = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        val topBar =
            FrameLayout(this).apply {
                addView(toolbarScroll, FrameLayout.LayoutParams(fill))
                addView(searchBar, FrameLayout.LayoutParams(fill))
            }
        keyboardSurface =
            OneHandSurface(
                this,
                kv,
                settings.oneHandMode,
                settings.dialPadEdge,
                settings.emojiEdge,
                ::onKey,
                { if (historyPaused) emptyList() else emojiHistory.sidePanel() },
                ::pasteEmoji,
                { setMode(Mode.EMOJI) },
            ) { settings.oneHandMode = it }
        body.addView(keyboardSurface, fill)
        body.addView(clipPanel, FrameLayout.LayoutParams(fill))
        body.addView(emojiPanel, FrameLayout.LayoutParams(fill))
        val root =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
                setBackgroundColor(ui.background)
                addView(topBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ui.dp(Tokens.TOOLBAR_HEIGHT)))
                addView(auxiliary, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ui.dp(Tokens.STRIP_HEIGHT)))
                addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, kv.keysHeight))
                setOnApplyWindowInsetsListener { target, insets ->
                    val bars = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
                    if (target.paddingBottom != bars.bottom || target.paddingLeft != bars.left || target.paddingRight != bars.right) {
                        target.setPadding(bars.left, 0, bars.right, bars.bottom)
                    }
                    insets
                }
                // The first insets pass can run before this listener sees real bars, leaving the bottom row
                // cropped until a touch forces another pass. Ask again on attach and after the first layout.
                addOnAttachStateChangeListener(
                    object : View.OnAttachStateChangeListener {
                        override fun onViewAttachedToWindow(v: View) {
                            v.requestApplyInsets()
                            v.post { v.requestApplyInsets() }
                        }

                        override fun onViewDetachedFromWindow(v: View) = Unit
                    },
                )
            }
        keyboardRoot = root
        setMode(Mode.KEYS)
        return root
    }

    private fun rebuildToolbar() {
        val bar = toolbar ?: return
        bar.removeAllViews()
        val password = fieldPolicy.password

        // Fixed slots, never inserted or shifted. Active = accent container behind an accent-ink glyph.
        fun slot(
            res: Int,
            label: String,
            active: Boolean = false,
            keepsTrackpad: Boolean = false,
            action: () -> Unit,
        ) {
            bar.addView(
                ui
                    .icon(res, label) {
                        if (!keepsTrackpad) TrackpadService.connected?.dismiss()
                        action()
                    }.apply {
                        isSelected = active
                        imageTintList = ColorStateList.valueOf(if (active) ui.accentInk else ui.text)
                        background = ui.ripple(if (active) ui.accentContainer else Color.TRANSPARENT)
                        if (active) stateDescription = getString(R.string.state_open)
                    },
                LinearLayout.LayoutParams(ui.dp(Tokens.TARGET_MIN), ui.dp(Tokens.TOOLBAR_HEIGHT)),
            )
        }
        slot(R.drawable.ic_paste, getString(R.string.toolbar_paste)) { pasteClipboard() }
        slot(
            R.drawable.ic_content_paste,
            getString(R.string.toolbar_clipboard_history),
            mode == Mode.CLIPBOARD || mode == Mode.CLIPBOARD_SEARCH,
        ) {
            toggleClipboard()
        }
        slot(R.drawable.ic_mood, getString(R.string.toolbar_emoji), mode == Mode.EMOJI || mode == Mode.EMOJI_SEARCH) {
            toggleEmoji()
        }
        slot(R.drawable.ic_calculate, getString(R.string.toolbar_calculator), mode == Mode.CALCULATOR) {
            togglePanel(Mode.CALCULATOR)
        }
        slot(
            R.drawable.ic_trackpad,
            getString(R.string.trackpad_title),
            active = TrackpadService.connected?.isShowing == true,
            keepsTrackpad = true,
        ) { openTrackpad() }
        val shieldOn = historyPaused
        val privacyLabel =
            getString(
                when {
                    password -> R.string.shield_password
                    appPrivate -> R.string.shield_app_private
                    privateSession -> R.string.shield_on
                    else -> R.string.shield_off
                },
            )
        slot(R.drawable.ic_privacy, privacyLabel, shieldOn) {
            if (!password && !appPrivate) {
                val turningOff = privateSession
                if (turningOff) markCurrentClipSeen()
                privateSession = !privateSession
                privateSessionPackage = if (privateSession) currentInputEditorInfo?.packageName else null
                input.forgetTouchEvidence()
                predictionTrail.reset()
                rejectedCorrections.clear()
                invalidateStripPlan()
                syncPrivacyState()
                if (!historyPaused && settings.suggestions) loadWords()
                rebuildToolbar()
                updateAuxiliary()
                message(if (privateSession) R.string.shield_toast_on else R.string.shield_toast_off)
            } else if (privateSession) {
                privateSession = false
                privateSessionPackage = null
                rebuildToolbar()
                message(R.string.shield_toast_manual_off_field_private)
            } else {
                message(if (password) R.string.shield_toast_password else R.string.shield_toast_app_private)
            }
        }
        slot(R.drawable.ic_settings, getString(R.string.toolbar_settings)) { openSettings() }
        slot(R.drawable.ic_keyboard_hide, getString(R.string.toolbar_hide_keyboard)) { requestHideSelf(0) }
    }

    private fun openTrackpad() {
        val service = TrackpadService.connected
        if (service == null) {
            message(R.string.trackpad_enable)
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: ActivityNotFoundException) {
                Log.w("mboard.trackpad", "Accessibility settings unavailable", e)
                message(R.string.trackpad_unavailable)
            }
            return
        }
        if (service.isShowing) {
            service.dismiss()
            return
        }
        val root = keyboardRoot ?: return
        val body = panelBody ?: return
        val keyHeight = keyboard?.keysHeight ?: return
        val owner = currentInputEditorInfo?.packageName
        if (owner.isNullOrBlank() || root.display?.displayId != android.view.Display.DEFAULT_DISPLAY) {
            message(R.string.trackpad_unavailable)
            return
        }
        val location = IntArray(2)
        body.getLocationOnScreen(location)
        val bottom = location[1] + body.height
        val bounds = Rect(location[0], bottom - keyHeight, location[0] + body.width, bottom)
        // Keep the toolbar in place, even if the previously open panel covered the suggestion strip.
        setMode(Mode.KEYS)
        val showing =
            service.show(
                owner,
                bounds,
                keyboardTop = {
                    val current = keyboardRoot
                    if (isInputViewShown && current?.isAttachedToWindow == true) {
                        current.getLocationOnScreen(location)
                        location[1]
                    } else {
                        null
                    }
                },
                onDismiss = ::refreshTrackpadChrome,
                returnToTyping = {
                    if (!destroyed && !isInputViewShown && currentInputEditorInfo?.packageName == owner) {
                        requestShowSelf(0)
                    }
                },
            )
        if (showing) refreshTrackpadChrome() else message(R.string.trackpad_unavailable)
    }

    private fun refreshTrackpadChrome() {
        if (destroyed) return
        rebuildToolbar()
        updateAuxiliary()
    }

    override fun onWindowShown() {
        super.onWindowShown()
        TrackpadService.connected?.setKeyboardVisible(true)
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        TrackpadService.connected?.setKeyboardVisible(false)
    }

    private fun openSettings() = startActivity(Intent(this, SetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    private fun togglePanel(next: Mode) = setMode(if (mode == next) Mode.KEYS else next)

    /** The clipboard icon owns both clipboard modes: the open one is closed by the same tap. */
    private fun toggleClipboard() = setMode(if (mode == Mode.CLIPBOARD || mode == Mode.CLIPBOARD_SEARCH) Mode.KEYS else Mode.CLIPBOARD)

    /** The emoji icon owns both emoji modes: the open one is closed by the same tap. */
    private fun toggleEmoji() = setMode(if (mode == Mode.EMOJI || mode == Mode.EMOJI_SEARCH) Mode.KEYS else Mode.EMOJI)

    private fun setMode(next: Mode) {
        suggestionHandler.removeCallbacks(refreshSuggestions)
        suggestionHandler.removeCallbacks(refreshAfterDeleteRepeat)
        keyboard?.cancelTouch()
        if (next != Mode.EMOJI) emojiPanel?.cancelInteractions()
        suggestionHandler.removeCallbacks(refreshAfterCursorScrub)
        val previous = mode
        if (previous != next) {
            input.finishComposing()
            planRequestId++
            invalidateStripPlan()
        }
        mode = next
        keyboard?.cursorScrubEnabled = next == Mode.KEYS
        input.forgetSpace()
        val isSearchOrCalc = next == Mode.EMOJI_SEARCH || next == Mode.CLIPBOARD_SEARCH || next == Mode.CALCULATOR
        val wasSearchOrCalc = previous == Mode.EMOJI_SEARCH || previous == Mode.CLIPBOARD_SEARCH || previous == Mode.CALCULATOR
        if (isSearchOrCalc) {
            if (previous != next) query = ""
            keyboard?.layout = if (next == Mode.CALCULATOR) Layout.CALC else language.layout
            keyboard?.shifted = false
            keyboard?.capsLocked = false
        } else if (wasSearchOrCalc) {
            keyboard?.layout = defaultLayout
        }
        applyEnter(next)
        val keysVisible = next in setOf(Mode.KEYS, Mode.EMOJI_SEARCH, Mode.CLIPBOARD_SEARCH, Mode.CALCULATOR)
        // Browse panels own their header and fill the keys plus strip area, keeping the keyboard height constant.
        val clipboardOpen = next == Mode.CLIPBOARD || next == Mode.EMOJI
        auxiliary?.visibility = if (clipboardOpen || (next == Mode.KEYS && !keyStripVisible())) View.GONE else View.VISIBLE
        panelBody?.let { body ->
            // Panels replace the hidden strip too, so opening one never shrinks the keyboard and small boards keep room.
            // Number pads have no strip row to replace, so their panels keep the pad's own height.
            val height = (keyboard?.keysHeight ?: 0) + if (clipboardOpen && stripNeeded()) ui.dp(Tokens.STRIP_HEIGHT) else 0
            if (body.layoutParams != null && body.layoutParams.height != height) {
                body.layoutParams = body.layoutParams.apply { this.height = height }
            }
        }
        keyboardSurface?.visibility = if (keysVisible) View.VISIBLE else View.INVISIBLE
        if (keysVisible) keyboardSurface?.refreshEmoji()
        keyboard?.visibility = if (keysVisible) View.VISIBLE else View.INVISIBLE
        val searching = next == Mode.EMOJI_SEARCH || next == Mode.CLIPBOARD_SEARCH
        toolbarScroll?.visibility = if (searching) View.GONE else View.VISIBLE
        searchBar?.visibility = if (searching) View.VISIBLE else View.GONE
        if (searching) updateSearchBar()
        clipPanel?.visibility = if (next == Mode.CLIPBOARD) View.VISIBLE else View.GONE
        emojiPanel?.visibility = if (next == Mode.EMOJI) View.VISIBLE else View.GONE
        clipPanel?.historyPaused = historyPaused
        if (next == Mode.CLIPBOARD) clipPanel?.refresh()
        emojiPanel?.recordingEnabled = !historyPaused
        emojiPanel?.privateMode = historyPaused
        if (next == Mode.EMOJI) emojiPanel?.refresh()
        rebuildToolbar()
        updateAuxiliary()
    }

    /** Back from a panel (emoji, clipboard, calculator) returns to the keys instead of hiding the keyboard. */
    override fun onKeyDown(
        keyCode: Int,
        event: android.view.KeyEvent,
    ): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && isInputViewShown && (mode != Mode.KEYS || TrackpadService.connected?.isShowing == true)) {
            event.startTracking()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(
        keyCode: Int,
        event: android.view.KeyEvent,
    ): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && isInputViewShown && event.isTracking && !event.isCanceled) {
            val trackpad = TrackpadService.connected
            if (trackpad?.isShowing == true) {
                trackpad.dismiss()
                return true
            }
            if (mode == Mode.CLIPBOARD && clipPanel?.handleBack() == true) {
                return true
            }
            if (mode == Mode.CLIPBOARD_SEARCH) {
                setMode(Mode.CLIPBOARD)
                return true
            }
            if (mode == Mode.EMOJI_SEARCH) {
                setMode(Mode.EMOJI)
                return true
            }
            if (mode != Mode.KEYS) {
                setMode(Mode.KEYS)
                return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onStartInput(
        info: EditorInfo?,
        restarting: Boolean,
    ) {
        super.onStartInput(info, restarting)
        input.reset(clearFallback = true)
        predictionTrail.reset()
        pressDeleteSnapshot = null
        editorGeneration++
        editToken++
        lastReadEditorText = null
        clearStaleEditorText()
        planRequestId++
        invalidateStripPlan()
        if (!restarting) rejectedCorrections.clear()
        val nextPackage = info?.packageName
        if (privateSession && !restarting &&
            (privateSessionPackage == null || (nextPackage != null && nextPackage != privateSessionPackage))
        ) {
            markCurrentClipSeen()
            privateSession = false
            privateSessionPackage = null
        }
        fieldPolicy = SuggestionPolicy.classify(info?.inputType ?: 0, info?.imeOptions ?: 0)
        if (!settings.isLanguageEnabled(language)) {
            language = settings.language
            keyboard?.language = language
        }
        keyboard?.showPreview = settings.keyPreview && !fieldPolicy.maskedPassword
        defaultLayout = if (fieldPolicy.numeric) Layout.NUMBER else language.layout
        input.forgetSpace()
        lastShift = 0L
        query = ""
        keyboard?.cancelTouch()
        suggestionHandler.removeCallbacks(refreshAfterCursorScrub)
        if (toolbar != null) setMode(Mode.KEYS)
    }

    override fun onStartInputView(
        info: EditorInfo?,
        restarting: Boolean,
    ) {
        super.onStartInputView(info, restarting)
        if (visualKey != settings.visualKey()) setInputView(onCreateInputView()) else applyLiveSettings()
        keyboard?.showPreview = settings.keyPreview && !fieldPolicy.maskedPassword
        keyboard?.layout = defaultLayout
        keyboard?.capsLocked = false
        keyboard?.shifted = false
        applyEnter(mode, info)
        setMode(Mode.KEYS)
        syncPrivacyState()
        updateCapitalization()
        if (settings.suggestions) loadWords()
        // Copying usually happens while the keyboard is hidden: pick that clip up once mboard is on screen.
        suggestionHandler.post { if (!destroyed) recordClip() }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        val store = userWords
        if (!destroyed) planExecutor.execute { store.save() }
        resetEditorState()
        super.onFinishInputView(finishingInput)
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        var cachedEditorText: StripPlanner.EditorText? = null

        fun readOnce(): StripPlanner.EditorText = cachedEditorText ?: readEditorText().also { cachedEditorText = it }
        // A caret jump (tap elsewhere) means backspace no longer refers to the correction.
        input.caretMoved(oldSelStart, newSelStart, newSelEnd, candidatesStart, candidatesEnd) {
            stripPlanner.context(readOnce())
        }
        if (mode == Mode.KEYS && keyboard?.isCursorScrubbing != true && !suggestionHandler.hasCallbacks(refreshAfterCursorScrub)) {
            if (keyboard?.isRepeatingDelete == true) {
                scheduleDeleteRefresh()
            } else {
                suggestionHandler.removeCallbacks(refreshAfterDeleteRepeat)
                suggestionHandler.removeCallbacks(refreshSuggestions)
                updateCapitalization()
                updateAuxiliary(cachedEditorText)
            }
        }
    }

    private fun loadWords() {
        val generation = editorGeneration
        val requestedLanguage = language
        val store = userWords
        if (!destroyed && !historyPaused) planExecutor.execute { store.preload(requestedLanguage) }
        words.load(requestedLanguage) {
            if (!destroyed && requestedLanguage.script == Script.LATIN && !historyPaused) {
                planExecutor.execute {
                    if (!destroyed) {
                        val pruned =
                            store.pruneLikelyTyposOnce(requestedLanguage) { token ->
                                words.isLikelyTypo(token, requestedLanguage)
                            }
                        if (pruned > 0) {
                            suggestionHandler.post {
                                if (!destroyed && generation == editorGeneration && requestedLanguage == language &&
                                    mode == Mode.KEYS && isInputViewShown
                                ) {
                                    invalidateStripPlan()
                                    updateAuxiliary()
                                }
                            }
                        }
                    }
                }
            }
            if (!destroyed && generation == editorGeneration && requestedLanguage == language &&
                mode == Mode.KEYS && isInputViewShown
            ) {
                invalidateStripPlan()
                updateAuxiliary()
            }
        }
        if (settings.arabiziSuggestions && requestedLanguage.arabiziEnabled) {
            words.loadArabizi {
                if (!destroyed && generation == editorGeneration && requestedLanguage == language &&
                    mode == Mode.KEYS && isInputViewShown
                ) {
                    invalidateStripPlan()
                    updateAuxiliary()
                }
            }
        }
        updateAuxiliary()
    }

    /** What the Enter key shows: a drawable (0 = draw [label] as text) and the action word for accessibility. */
    private class EnterKey(
        val icon: Int,
        val label: String,
    )

    private fun applyEnter(
        mode: Mode,
        info: EditorInfo? = currentInputEditorInfo,
    ) {
        val key =
            when (mode) {
                Mode.CALCULATOR -> EnterKey(0, "=")
                Mode.EMOJI_SEARCH, Mode.CLIPBOARD_SEARCH -> EnterKey(R.drawable.ic_check, getString(R.string.key_pick))
                else -> enterKey(info)
            }
        keyboard?.enterIcon = key.icon
        keyboard?.enterLabel = key.label
    }

    private fun enterKey(info: EditorInfo?): EnterKey {
        val plain = EnterKey(R.drawable.ic_keyboard_return, getString(R.string.key_enter))
        if (info == null || info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0) return plain
        info.actionLabel
            ?.toString()
            ?.takeIf { it.isNotBlank() }
            ?.let { return EnterKey(R.drawable.ic_keyboard_return, it) }
        return when (info.imeOptions and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_GO -> EnterKey(R.drawable.ic_arrow_forward, getString(R.string.key_go))
            EditorInfo.IME_ACTION_SEARCH -> EnterKey(R.drawable.ic_search, getString(R.string.key_search))
            EditorInfo.IME_ACTION_SEND -> EnterKey(R.drawable.ic_send, getString(R.string.key_send))
            EditorInfo.IME_ACTION_NEXT -> EnterKey(R.drawable.ic_last_page, getString(R.string.key_next))
            EditorInfo.IME_ACTION_DONE -> EnterKey(R.drawable.ic_check, getString(R.string.key_done))
            EditorInfo.IME_ACTION_PREVIOUS -> EnterKey(R.drawable.ic_first_page, getString(R.string.key_previous))
            else -> plain
        }
    }

    override fun onCurrentInputMethodSubtypeChanged(newSubtype: android.view.inputmethod.InputMethodSubtype?) {
        super.onCurrentInputMethodSubtypeChanged(newSubtype)
        val tag = newSubtype?.languageTag?.substringBefore('-')?.lowercase(Locale.ROOT) ?: return
        val target = Languages.ALL.firstOrNull { it.code == tag } ?: return
        if (settings.isLanguageEnabled(target) && target != language) {
            applyLanguage(target)
        }
    }

    private fun applyLanguage(target: Language) {
        input.finishComposing()
        editToken++
        clearStaleEditorText()
        language = target
        settings.language = language
        if (defaultLayout != Layout.NUMBER) defaultLayout = language.layout
        keyboard?.capsLocked = false
        keyboard?.shifted = false
        keyboard?.language = language
        keyboard?.layout =
            when (mode) {
                Mode.CALCULATOR -> Layout.CALC
                Mode.EMOJI_SEARCH, Mode.CLIPBOARD_SEARCH -> language.layout
                else -> defaultLayout
            }
        if (mode == Mode.KEYS && settings.suggestions && isInputViewShown) loadWords()
        invalidateStripPlan()
        updateAuxiliary()
    }

    private fun toggleLanguage() {
        val next = Languages.next(language, settings.enabledLanguages)
        if (next == language) return
        applyLanguage(next)
    }

    private fun updateCapitalization() {
        val kv = keyboard ?: return
        if (mode != Mode.KEYS || kv.layout != language.layout || !language.cased || kv.capsLocked ||
            fieldPolicy.password
        ) {
            return
        }
        if (settings.autoCapitalize) {
            kv.shifted =
                (currentInputConnection?.getCursorCapsMode(currentInputEditorInfo?.inputType ?: 0) ?: 0) != 0
        }
    }

    private fun readEditorText(): StripPlanner.EditorText = input.readText().also { lastReadEditorText = it }

    private fun prefixContext(): StripPlanner.CaretContext = input.context()

    private fun stripPolicy(): StripPlanner.StripPolicy =
        StripPlanner.StripPolicy(
            language = language,
            dialect = settings.dialectEnabled(language.dialect),
            suggestionsEnabled = settings.suggestions,
            autoCorrect = settings.autoCorrect,
            useLearnedHistory = !historyPaused,
            touchesFor = { context -> if (touchEvidenceAllowed()) input.touchSamples(context) else emptyList() },
            arabizi = settings.arabiziSuggestions,
            numeric = fieldPolicy.numeric,
            password = fieldPolicy.password,
            shifted = keyboard?.shifted == true,
            capsLocked = keyboard?.capsLocked == true,
        )

    private fun statusText(status: StripPlanner.StripStatus): String =
        when (status) {
            StripPlanner.StripStatus.NUMBER_FIELD -> getString(R.string.strip_number_field)
            StripPlanner.StripStatus.SUGGESTIONS_OFF -> getString(R.string.strip_suggestions_off)
            StripPlanner.StripStatus.LOADING_DICTIONARY -> getString(R.string.strip_loading_dictionary, language.localizedName(this))
            StripPlanner.StripStatus.DICTIONARY_FAILED -> getString(R.string.strip_dictionary_failed)
            StripPlanner.StripStatus.SUGGESTIONS_UNAVAILABLE -> getString(R.string.strip_suggestions_unavailable)
            StripPlanner.StripStatus.PREPARING -> getString(R.string.strip_preparing)
            StripPlanner.StripStatus.STATIC_SUGGESTIONS -> getString(R.string.strip_static_suggestions)
            StripPlanner.StripStatus.SAVED_ADDRESSES -> getString(R.string.strip_saved_addresses)
            StripPlanner.StripStatus.NO_EDITOR -> getString(R.string.strip_no_editor)
            StripPlanner.StripStatus.SELECTION_ACTIVE -> getString(R.string.strip_selection_active)
            StripPlanner.StripStatus.NO_SURROUNDING_TEXT -> getString(R.string.strip_no_surrounding_text)
            StripPlanner.StripStatus.WORD_TOO_LONG -> getString(R.string.strip_word_too_long)
            StripPlanner.StripStatus.IDLE_HINT -> getString(R.string.strip_idle_hint)
            StripPlanner.StripStatus.NO_MATCH -> getString(R.string.strip_no_match)
        }

    private fun renderSuggestions(
        bar: LinearLayout,
        prefetchedEditorText: StripPlanner.EditorText? = null,
    ) {
        val strip = suggestionStrip ?: return
        if (bar.childCount != 1 || bar.getChildAt(0) !== strip) {
            bar.removeAllViews()
            bar.addView(strip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT))
        }
        val policy = stripPolicy()
        val state = words.state(language)
        val fastPath = policy.numeric || !policy.suggestionsEnabled || state != WordSuggestions.State.READY || policy.password
        val addresses = if (!fastPath && policy.useLearnedHistory) savedAddresses() else null
        if (fastPath || (addresses != null && addresses.matches.isNotEmpty())) {
            planRequestId++
            lastPlannedSnapshot = null
            keyboard?.setNextLetterWeights(emptyMap())
            val plan =
                stripPlanner.plan(
                    policy = policy,
                    readEditor = { prefetchedEditorText ?: readEditorText() },
                    readAddresses = { addresses ?: savedAddresses() },
                    readPhrases = phrases::all,
                    emojiForWord = if (settings.emojiSuggestions) Emojis::forWord else null,
                )
            val status = statusText(plan.status)
            strip.render(
                plan.suggestions,
                plan.word,
                editorGeneration,
                if (plan.shieldNote) shieldNote(status) else status,
                editToken = editToken,
                highlightFirst = plan.highlightFirst,
                addresses = plan.addresses,
            )
            return
        }
        val editorText = prefetchedEditorText ?: readEditorText()
        val stale = staleEditorText
        if (stale != null) {
            val now = SystemClock.uptimeMillis()
            if (editorText != stale) {
                clearStaleEditorText()
            } else if (now < staleEditUntil) {
                val remaining = (staleEditUntil - now).coerceAtLeast(1L)
                if (!suggestionHandler.hasCallbacks(refreshSuggestions)) {
                    suggestionHandler.postDelayed(refreshSuggestions, remaining)
                }
                return
            } else {
                clearStaleEditorText()
            }
        }
        val phrasesList = if (policy.useLearnedHistory) phrases.all() else emptyList()
        val emojiSuggestions = settings.emojiSuggestions
        val context = stripPlanner.context(editorText)
        val touches = if (touchEvidenceAllowed()) input.touchSamples(context) else emptyList()
        val token = editToken
        val snapshot =
            PlanSnapshot(
                generation = editorGeneration,
                revision = stripRevision,
                editToken = token,
                editorText = editorText,
                languageCode = language.code,
                dialect = policy.dialect,
                autoCorrect = policy.autoCorrect,
                useLearnedHistory = policy.useLearnedHistory,
                arabizi = policy.arabizi,
                arabiziReady = words.arabiziReady(),
                shifted = policy.shifted,
                capsLocked = policy.capsLocked,
                emojiSuggestions = emojiSuggestions,
                privateSession = privateSession,
                appPrivate = appPrivate,
                phrases = phrasesList,
                touchSignature = touchSignature(touches),
            )
        if (snapshot == lastPlannedSnapshot) return
        lastPlannedSnapshot = snapshot
        val requestId = ++planRequestId
        val snapshotPolicy = policy.copy(touchesFor = { touches })
        val generation = editorGeneration
        val emojiFn = if (emojiSuggestions) Emojis::forWord else null
        val isPassword = fieldPolicy.password
        val isAppPrivate = appPrivate
        val isPrivate = privateSession
        planExecutor.execute {
            if (destroyed || requestId != planRequestId) return@execute
            val plan =
                stripPlanner.plan(
                    context = context,
                    policy = snapshotPolicy,
                    readAddresses = { null },
                    readPhrases = { phrasesList },
                    emojiForWord = emojiFn,
                )
            val letterWeights =
                if (!isPassword && snapshotPolicy.suggestionsEnabled &&
                    context.suffix.isEmpty() && context.prefix.isNotEmpty() && context.prefix.all(Char::isLetter)
                ) {
                    words.nextLetterWeights(context.prefix, snapshotPolicy.language, snapshotPolicy.dialect)
                } else {
                    emptyMap()
                }
            if (destroyed || requestId != planRequestId) return@execute
            val status = statusText(plan.status)
            val renderedStatus =
                if (plan.shieldNote) {
                    when {
                        isPassword -> getString(R.string.strip_note_password, status)
                        isAppPrivate -> getString(R.string.strip_note_app_private, status)
                        isPrivate -> getString(R.string.strip_note_shield, status)
                        else -> status
                    }
                } else {
                    status
                }
            suggestionHandler.post {
                if (destroyed || requestId != planRequestId || token != editToken || mode != Mode.KEYS) return@post
                keyboard?.setNextLetterWeights(letterWeights)
                strip.render(
                    plan.suggestions,
                    plan.word,
                    generation,
                    renderedStatus,
                    editToken = token,
                    highlightFirst = plan.highlightFirst,
                    addresses = plan.addresses,
                )
            }
        }
    }

    /** The strip status says why history is off whenever the shield, a password field, or an incognito app is active. */
    private fun shieldNote(message: String) =
        when {
            fieldPolicy.password -> getString(R.string.strip_note_password, message)
            appPrivate -> getString(R.string.strip_note_app_private, message)
            privateSession -> getString(R.string.strip_note_shield, message)
            else -> message
        }

    private val rejectedCorrections: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap
            .newKeySet()

    private val editorPort =
        object : EditorPort {
            private val ic get() = currentInputConnection
            override val connected get() = ic != null

            override fun hasSelection() = !ic?.getSelectedText(0).isNullOrEmpty()

            override fun textBefore(count: Int) = ic?.getTextBeforeCursor(count, 0)?.toString()

            override fun textAfter(count: Int) = ic?.getTextAfterCursor(count, 0)?.toString()

            override fun surroundingText(
                beforeLength: Int,
                afterLength: Int,
            ): StripPlanner.EditorText {
                val connection = ic ?: return StripPlanner.EditorText(null, null, hasEditor = false)
                val surrounding =
                    connection.getSurroundingText(beforeLength, afterLength, 0)
                        ?: return StripPlanner.EditorText(null, null)
                val start = surrounding.selectionStart
                val end = surrounding.selectionEnd
                if (start != end) return StripPlanner.EditorText(null, null, hasSelection = true)
                val text = surrounding.text
                if (start < 0 || start > text.length) return StripPlanner.EditorText(null, null)
                return StripPlanner.EditorText(
                    before = text.subSequence(0, start).toString(),
                    after = text.subSequence(start, text.length).toString(),
                )
            }

            override fun commit(
                text: String,
                caretAfter: Boolean,
            ) = ic?.commitText(text, if (caretAfter) 1 else 0) ?: false

            override fun setComposing(text: String) = ic?.setComposingText(text, 1) ?: false

            override fun finishComposing() = ic?.finishComposingText() ?: false

            override fun deleteSurrounding(
                before: Int,
                after: Int,
            ) = ic?.deleteSurroundingText(before, after) ?: false

            override fun beginBatch() {
                ic?.beginBatchEdit()
            }

            override fun endBatch() {
                ic?.endBatchEdit()
            }
        }

    private val inputHost =
        object : InputController.Host {
            override val language get() = this@MboardService.language
            override val autoCorrectActive get() = mode == Mode.KEYS && keyboard?.let { it.layout == language.layout } == true
            override val doubleSpacePeriod get() = settings.doubleSpacePeriod && !fieldPolicy.password
            override val composingEnabled get() =
                settings.composingText && fieldPolicy.allowComposing &&
                    mode == Mode.KEYS && keyboard?.let { it.layout == language.layout } == true

            override fun policy() = stripPolicy()

            override fun learningAllowed() = this@MboardService.learningAllowed()

            override fun now() = SystemClock.uptimeMillis()
        }

    /**
     * PIN, number, phone and date pads take digits, not words: they drop the strip row entirely.
     * Anything that must still reach those fields from the strip (a copied code to quick-paste)
     * returns true here so the row comes back for it. The toolbar Paste button is unaffected.
     */
    private fun stripNeeded(): Boolean = !fieldPolicy.numeric

    private fun keyStripVisible() = stripNeeded() && TrackpadService.connected?.isShowing != true

    private fun updateAuxiliary(prefetchedEditorText: StripPlanner.EditorText? = null) {
        if (keyboard?.isCursorScrubbing == true) return
        val bar = auxiliary ?: return
        if (mode == Mode.KEYS) {
            val visible = keyStripVisible()
            val targetVisibility = if (visible) View.VISIBLE else View.GONE
            if (bar.visibility != targetVisibility) bar.visibility = targetVisibility
            if (!visible) {
                if (TrackpadService.connected?.isShowing == true && bar.childCount > 0) bar.removeAllViews()
                planRequestId++
                lastPlannedSnapshot = null
                return
            }
            val targetHeight = ui.dp(Tokens.STRIP_HEIGHT)
            if (bar.layoutParams.height != targetHeight) {
                bar.layoutParams = bar.layoutParams.apply { height = targetHeight }
            }
            renderSuggestions(bar, prefetchedEditorText)
            return
        }
        bar.removeAllViews()
        val targetHeight =
            ui.dp(
                if (mode == Mode.CALCULATOR || mode == Mode.EMOJI_SEARCH || mode == Mode.CLIPBOARD_SEARCH) {
                    Tokens.PANEL_HEADER
                } else {
                    Tokens.STRIP_HEIGHT
                },
            )
        if (bar.layoutParams.height != targetHeight) {
            bar.layoutParams = bar.layoutParams.apply { height = targetHeight }
        }
        when (mode) {
            Mode.CALCULATOR -> {
                val answer = Calculator.calculate(query)
                val header = ui.panelHeader(query.ifBlank { getString(R.string.calc_placeholder) })
                header.title.apply {
                    setTextColor(if (query.isBlank()) ui.muted else ui.text)
                    ellipsize = android.text.TextUtils.TruncateAt.START
                    tooltipText = query
                }
                val result =
                    ui.button(answer?.let { "= $it" } ?: getString(R.string.calc_no_result)) { answer?.let(::paste) }.apply {
                        ui.setEnabledLook(this, answer != null)
                        background = ui.keyChip(ui.surface)
                        setTextColor(if (answer != null) ui.accentInk else ui.muted)
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        contentDescription =
                            answer?.let { getString(R.string.calc_insert_result_a11y, it) }
                                ?: getString(R.string.calc_no_result_a11y)
                        tooltipText = answer ?: getString(R.string.calc_type_valid_tooltip)
                    }
                header.setActions(listOf(result))
                bar.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ui.dp(Tokens.PANEL_HEADER)))
            }

            Mode.CLIPBOARD_SEARCH -> {
                updateSearchBar()
                val matches = clips.search(query).take(25)
                if (matches.isEmpty()) {
                    val status =
                        getString(
                            if (query.isNotBlank()) R.string.emoji_no_matches else R.string.clip_search_no_clips,
                        )
                    bar.addView(
                        ui.label(status, Tokens.TEXT_BODY, true).apply {
                            gravity = Gravity.CENTER_VERTICAL
                            setPaddingRelative(ui.dp(Tokens.SPACE_4), 0, ui.dp(Tokens.SPACE_4), 0)
                        },
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT),
                    )
                } else {
                    val row =
                        LinearLayout(this).apply {
                            gravity = Gravity.CENTER_VERTICAL
                            setPaddingRelative(ui.dp(Tokens.SPACE_2), 0, ui.dp(Tokens.SPACE_2), 0)
                        }
                    val gap = ui.dp(Tokens.SPACE_1)
                    matches.forEachIndexed { index, clip ->
                        val preview = ClipboardPanel.formatPreview(clip.text, maxChars = 32, singleLine = true)
                        row.addView(
                            ui.button(preview) { paste(clip.text) }.apply {
                                maxLines = 1
                                ellipsize = android.text.TextUtils.TruncateAt.END
                                textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                                val selectedFirst = index == 0 && query.isNotBlank()
                                val fill = if (selectedFirst || clip.pinned) ui.accentContainer else ui.surface
                                background =
                                    android.graphics.drawable.InsetDrawable(
                                        ui.ripple(fill),
                                        0,
                                        gap,
                                        0,
                                        gap,
                                    )
                                contentDescription =
                                    getString(
                                        if (clip.pinned) R.string.clip_paste_pinned_a11y else R.string.clip_paste_a11y,
                                        preview,
                                    )
                            },
                            LinearLayout
                                .LayoutParams(
                                    LinearLayout.LayoutParams.WRAP_CONTENT,
                                    LinearLayout.LayoutParams.MATCH_PARENT,
                                ).apply {
                                    if (index > 0) marginStart = ui.dp(Tokens.SPACE_2)
                                },
                        )
                    }
                    bar.addView(
                        HorizontalScrollView(this).apply {
                            isHorizontalScrollBarEnabled = false
                            isHorizontalFadingEdgeEnabled = true
                            setFadingEdgeLength(ui.dp(Tokens.SPACE_4))
                            addView(row)
                        },
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT),
                    )
                }
            }

            Mode.EMOJI_SEARCH -> {
                updateSearchBar()
                val matches = emojiSearchResults()
                if (matches.isEmpty()) {
                    val status =
                        getString(
                            when {
                                emojiLoadFailed -> R.string.emoji_unavailable
                                !Emojis.ready -> R.string.emoji_loading
                                query.isNotBlank() -> R.string.emoji_no_matches
                                else -> R.string.emoji_type_to_search
                            },
                        )
                    bar.addView(
                        ui.label(status, Tokens.TEXT_BODY, true).apply {
                            gravity = Gravity.CENTER_VERTICAL
                            setPaddingRelative(ui.dp(Tokens.SPACE_4), 0, ui.dp(Tokens.SPACE_4), 0)
                        },
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT),
                    )
                } else {
                    val row =
                        LinearLayout(this).apply {
                            gravity = Gravity.CENTER_VERTICAL
                            setPaddingRelative(ui.dp(Tokens.SPACE_1), 0, ui.dp(Tokens.SPACE_1), 0)
                        }
                    matches.forEachIndexed { index, emoji ->
                        row.addView(
                            ui.button(emoji.text) { pasteEmoji(emoji.text) }.apply {
                                textSize = Tokens.TEXT_EMOJI
                                minWidth = ui.dp(Tokens.TARGET_MIN)
                                minimumWidth = ui.dp(Tokens.TARGET_MIN)
                                setPadding(ui.dp(Tokens.SPACE_2), 0, ui.dp(Tokens.SPACE_2), 0)
                                includeFontPadding = false
                                // The first result is what the Pick key inserts, so it is visibly selected.
                                background =
                                    ui.ripple(if (index == 0 && query.isNotBlank()) ui.accentContainer else Color.TRANSPARENT)
                                contentDescription = emoji.name
                                setOnLongClickListener {
                                    if (!historyPaused) emojiHistory.toggleFavorite(emoji.text)
                                    message(
                                        if (historyPaused) {
                                            R.string.emoji_favorites_paused
                                        } else if (emojiHistory.isFavorite(emoji.text)) {
                                            R.string.emoji_favorite_added
                                        } else {
                                            R.string.emoji_favorite_removed
                                        },
                                    )
                                    true
                                }
                            },
                            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT),
                        )
                    }
                    bar.addView(
                        HorizontalScrollView(this).apply {
                            isHorizontalScrollBarEnabled = false
                            isHorizontalFadingEdgeEnabled = true
                            setFadingEdgeLength(ui.dp(Tokens.SPACE_4))
                            addView(row)
                        },
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT),
                    )
                }
            }

            // Keys: the persistent strip above. Clipboard and emoji browsing hide this row; their panels own the header.
            else -> {
                Unit
            }
        }
    }

    /** In email fields: the text typed so far and saved email phrases that complete it. */
    private fun savedAddresses(): StripPlanner.SavedAddresses? {
        if (fieldPolicy.reason != SuggestionPolicy.Reason.ADDRESS || !settings.suggestions) return null
        // Browser omniboxes use URI variation: they need word predictions, not an email-only strip.
        val variation = (currentInputEditorInfo?.inputType ?: 0) and android.text.InputType.TYPE_MASK_VARIATION
        if (variation != android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS &&
            variation != android.text.InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
        ) {
            return null
        }
        val ic = currentInputConnection ?: return null
        val surrounding = ic.getSurroundingText(100, 0, 0) ?: return null
        if (surrounding.selectionStart != surrounding.selectionEnd) return null
        val start = surrounding.selectionStart
        if (start < 0 || start > surrounding.text.length) return null
        val typed =
            surrounding.text
                .subSequence(0, start)
                .toString()
                .takeLastWhile { !it.isWhitespace() && it != ',' }
        val matches =
            phrases
                .all()
                .filter { '@' in it && it.none(Char::isWhitespace) && it.length > typed.length && it.startsWith(typed, ignoreCase = true) }
                .take(3)
        return StripPlanner.SavedAddresses(typed, matches)
    }

    /** Pinned + recent emoji while the query is empty, ranked matches once typing starts. */
    private fun emojiSearchResults(): List<Emoji> {
        if (query.isNotBlank()) return Emojis.search(this, query).take(40)
        if (historyPaused) return emptyList()
        val catalogue = Emojis.cached().associateBy { it.text }
        return emojiHistory.sidePanel().take(40).map { catalogue[it] ?: Emoji(it, it) }
    }

    /** Full-width search bar shared by emoji search and clipboard search. */
    private fun buildSearchBar(): LinearLayout {
        val bar =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(ui.background)
            }
        val backButton =
            ui.icon(R.drawable.ic_arrow_back, getString(R.string.emoji_browse_all)) {
                setMode(if (mode == Mode.CLIPBOARD_SEARCH) Mode.CLIPBOARD else Mode.EMOJI)
            }
        searchBackButton = backButton
        bar.addView(
            backButton,
            LinearLayout.LayoutParams(ui.dp(Tokens.TARGET_MIN), LinearLayout.LayoutParams.MATCH_PARENT),
        )
        val pillShape =
            ui.shape(ui.surface, Tokens.RADIUS_PILL).apply {
                setStroke(ui.dp(Tokens.KEY_OUTLINE_WIDTH), ui.accentInk)
            }
        val queryView =
            ui.label("", Tokens.TEXT_BODY, true).apply {
                maxLines = 1
                gravity = Gravity.CENTER_VERTICAL
                setPaddingRelative(ui.dp(Tokens.SPACE_2), 0, ui.dp(Tokens.SPACE_1), 0)
            }
        searchQueryView = queryView
        val clearButton =
            ui
                .icon(R.drawable.ic_close, getString(R.string.emoji_clear_search)) {
                    query = ""
                    updateAuxiliary()
                }.apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    minimumWidth = 0
                    minimumHeight = 0
                    val inset = ui.dp((Tokens.TARGET_MIN - Tokens.ICON_SMALL) / 2)
                    setPadding(
                        inset,
                        (ui.dp(Tokens.TOOLBAR_HEIGHT) - ui.dp(Tokens.ICON_SMALL)) / 2,
                        inset,
                        (ui.dp(Tokens.TOOLBAR_HEIGHT) - ui.dp(Tokens.ICON_SMALL)) / 2,
                    )
                    visibility = View.GONE
                }
        searchClearButton = clearButton
        val field =
            LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                background =
                    android.graphics.drawable.InsetDrawable(
                        pillShape,
                        0,
                        ui.dp(Tokens.SPACE_1),
                        0,
                        ui.dp(Tokens.SPACE_1),
                    )
                setPaddingRelative(ui.dp(Tokens.SPACE_3), 0, 0, 0)
                addView(
                    ImageView(this@MboardService).apply {
                        setImageResource(R.drawable.ic_search)
                        imageTintList = ColorStateList.valueOf(ui.muted)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LinearLayout.LayoutParams(ui.dp(Tokens.ICON_SMALL), ui.dp(Tokens.ICON_SMALL)),
                )
                addView(queryView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
                addView(clearButton, LinearLayout.LayoutParams(ui.dp(Tokens.TARGET_MIN), LinearLayout.LayoutParams.MATCH_PARENT))
            }
        bar.addView(
            field,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f),
        )
        bar.addView(
            ui.icon(R.drawable.ic_keyboard, getString(R.string.emoji_back_to_keyboard)) { setMode(Mode.KEYS) },
            LinearLayout.LayoutParams(ui.dp(Tokens.TARGET_MIN), LinearLayout.LayoutParams.MATCH_PARENT),
        )
        updateSearchBar()
        return bar
    }

    private fun updateSearchBar() {
        val label = searchQueryView ?: return
        val clipboardMode = mode == Mode.CLIPBOARD_SEARCH
        val backDesc = getString(if (clipboardMode) R.string.clip_browse_all else R.string.emoji_browse_all)
        searchBackButton?.contentDescription = backDesc
        searchBackButton?.tooltipText = backDesc
        val empty = query.isEmpty()
        val hintRes = if (clipboardMode) R.string.clip_search_hint else R.string.emoji_search_hint
        val text =
            if (empty) {
                android.text.SpannableString(getString(hintRes))
            } else {
                android.text.SpannableString("$query|").apply {
                    setSpan(android.text.style.ForegroundColorSpan(ui.accent), query.length, query.length + 1, 0)
                }
            }
        label.setTextColor(if (empty) ui.muted else ui.text)
        label.text = text
        // The typed end stays visible; the hint reads from its start.
        label.ellipsize = if (empty) android.text.TextUtils.TruncateAt.END else android.text.TextUtils.TruncateAt.START
        label.contentDescription =
            if (empty) {
                getString(if (clipboardMode) R.string.clip_search_empty_a11y else R.string.emoji_search_empty_a11y)
            } else {
                getString(if (clipboardMode) R.string.clip_search_query_a11y else R.string.emoji_search_query_a11y, query)
            }
        searchClearButton?.visibility = if (empty) View.GONE else View.VISIBLE
    }

    private fun acceptSuggestion(
        word: String,
        expected: String,
        generation: Long,
        token: Long,
    ) {
        if (generation != editorGeneration || token != editToken || mode != Mode.KEYS || !settings.suggestions ||
            keyboard?.isCursorScrubbing == true || suggestionHandler.hasCallbacks(refreshAfterCursorScrub)
        ) {
            return
        }
        input.forgetPickedSpace()
        if (fieldPolicy.password) {
            if (expected.isEmpty() && word in words.commonWords(language)) {
                markEditorMutated(trackStale = false)
                currentInputConnection?.commitText(word, 1)
                updateAuxiliary()
            }
            return
        }
        if (fieldPolicy.reason == SuggestionPolicy.Reason.ADDRESS) {
            val ic = currentInputConnection ?: return
            val addresses = savedAddresses()
            if (addresses != null && word in addresses.matches) {
                if (addresses.typed != expected) return updateAuxiliary()
                markEditorMutated(trackStale = false)
                val done = if (expected.isEmpty()) ic.commitText(word, 1) else input.replaceBeforeCursor(expected, word)
                if (!done) message(R.string.msg_app_rejected_address)
                updateAuxiliary()
                return
            }
        }
        val ic = currentInputConnection ?: return
        val context = prefixContext()
        if (context.word != expected || (expected.isEmpty() && !context.idle)) {
            updateAuxiliary()
            return
        }
        // An emoji replaces the typed word: "fire" → "🔥 ".
        if (expected.isNotEmpty() && Emojis.isEmoji(word)) {
            markEditorMutated()
            if (input.replaceWord(context, word + if (context.textAfterWord) "" else " ")) {
                if (!historyPaused) emojiHistory.record(word)
            } else {
                clearStaleEditorText()
                message(R.string.msg_app_rejected_emoji)
            }
            input.forgetSpace()
            invalidateStripPlan()
            updateAuxiliary()
            suggestionHandler.removeCallbacks(refreshSuggestions)
            suggestionHandler.postDelayed(refreshSuggestions, 30L)
            return
        }
        markEditorMutated()
        if (!input.accept(word, context)) {
            clearStaleEditorText()
            message(R.string.msg_app_rejected_completion)
        } else if (keyboard?.capsLocked != true) {
            keyboard?.shifted = false
        }
        invalidateStripPlan()
        updateAuxiliary()
        // Some editors publish surrounding text after commitText returns, just like ordinary typing.
        suggestionHandler.removeCallbacks(refreshSuggestions)
        suggestionHandler.postDelayed(refreshSuggestions, 30L)
    }

    private fun pasteClipboard() {
        input.forgetPickedSpace()
        predictionTrail.reset()
        val raw =
            try {
                val clip = clipboard.primaryClip
                // Read plain text only: never resolve content URIs via coerceToText.
                if (clip != null && clip.itemCount > 0) clip.getItemAt(0).text?.toString() else null
            } catch (_: SecurityException) {
                null
            }
        if (mode == Mode.CALCULATOR || mode == Mode.EMOJI_SEARCH || mode == Mode.CLIPBOARD_SEARCH) {
            if (!raw.isNullOrEmpty()) {
                if (query.length + raw.length <= 200) query += raw
                updateAuxiliary()
            } else {
                message(R.string.msg_nothing_to_paste)
            }
            return
        }
        if (!raw.isNullOrEmpty()) {
            paste(raw)
            return
        }
        input.finishComposing()
        val ic = currentInputConnection
        if (ic?.performContextMenuAction(android.R.id.paste) == true) {
            markEditorMutated()
            input.forgetSpace()
            if (mode == Mode.KEYS) updateAuxiliary()
        } else {
            message(R.string.msg_nothing_to_paste)
        }
    }

    private fun paste(text: String) {
        input.finishComposing()
        input.forgetPickedSpace()
        predictionTrail.reset()
        markEditorMutated()
        if (currentInputConnection?.commitText(text, 1) == false) {
            clearStaleEditorText()
            message(R.string.msg_app_rejected_text)
        }
        input.forgetSpace()
        if (mode == Mode.KEYS) updateAuxiliary()
    }

    private fun pasteEmoji(text: String) {
        input.finishComposing()
        markEditorMutated(trackStale = false)
        if (currentInputConnection?.commitText(text, 1) == true && !historyPaused) {
            emojiHistory.record(text)
            keyboardSurface?.refreshEmoji()
        }
        input.forgetSpace()
    }

    private fun backspaceFromEmojiPanel() {
        val ic = currentInputConnection ?: return
        pressDeleteSnapshot = null
        markEditorMutated(trackStale = false)
        input.forgetCorrection()
        input.forgetPickedSpace()
        input.forgetSpace()
        lastShift = 0L
        predictionTrail.reset()
        if (fieldPolicy.password) {
            sendKey(ic, KeyEvent.KEYCODE_DEL)
            return
        }
        val surrounding = ic.getSurroundingText(1, 0, 0)
        val hasSelection =
            if (surrounding != null) {
                surrounding.selectionStart != surrounding.selectionEnd
            } else {
                !ic.getSelectedText(0).isNullOrEmpty()
            }
        input.finishComposing()
        if (hasSelection) {
            ic.commitText("", 1)
        } else {
            sendKey(ic, KeyEvent.KEYCODE_DEL)
        }
    }

    private fun repeatBackspaceFromEmojiPanel(): Boolean {
        val ic = currentInputConnection ?: return false
        pressDeleteSnapshot = null
        markEditorMutated(trackStale = false)
        input.forgetCorrection()
        input.forgetPickedSpace()
        input.forgetSpace()
        lastShift = 0L
        predictionTrail.reset()
        input.finishComposing()
        return repeatEditorDelete(ic, word = false) != DeleteRepeat.STOP
    }

    private fun onInternalKey(key: String) {
        val kv = keyboard ?: return
        when (key) {
            Keys.BACKSPACE -> {
                if (query.isNotEmpty()) query = query.substring(0, query.offsetByCodePoints(query.length, -1))
            }

            Keys.ENTER -> {
                when (mode) {
                    Mode.CALCULATOR -> Calculator.calculate(query)?.let(::paste)
                    Mode.CLIPBOARD_SEARCH -> clips.search(query).firstOrNull()?.let { paste(it.text) }
                    else -> Emojis.search(this, query).firstOrNull()?.let { pasteEmoji(it.text) }
                }
            }

            Keys.SHIFT -> {
                kv.shifted = !kv.shifted
            }

            Keys.GLOBE -> {
                toggleLanguage()
            }

            Keys.SYMBOLS -> {
                kv.layout = Layout.SYMBOLS
            }

            Keys.MORE_SYMBOLS -> {
                kv.layout = Layout.SYMBOLS_MORE
            }

            Keys.PAD -> {
                kv.layout = Layout.NUMPAD
            }

            Keys.LETTERS -> {
                kv.layout = language.layout
            }

            else -> {
                if (query.length + key.length <= 200) {
                    query += if (kv.shifted) key.uppercase(Locale.ROOT) else key
                    kv.shifted = false
                }
            }
        }
        updateAuxiliary()
    }

    private fun canRepeatWords(): Boolean =
        mode == Mode.EMOJI_SEARCH || mode == Mode.CLIPBOARD_SEARCH ||
            (mode == Mode.KEYS && !fieldPolicy.password && !fieldPolicy.numeric && currentInputEditorInfo?.inputType != InputType.TYPE_NULL)

    private fun scheduleDeleteRefresh() {
        // Throttle rather than debounce: the strip still updates during a sustained hold.
        if (!suggestionHandler.hasCallbacks(refreshAfterDeleteRepeat)) {
            suggestionHandler.postDelayed(refreshAfterDeleteRepeat, DELETE_REPEAT_REFRESH_MS)
        }
    }

    private fun repeatDelete(preferWord: Boolean): DeleteRepeat {
        val word = preferWord && canRepeatWords()
        val result =
            when (mode) {
                Mode.EMOJI_SEARCH, Mode.CLIPBOARD_SEARCH, Mode.CALCULATOR -> {
                    if (query.isEmpty()) return DeleteRepeat.STOP
                    if (word) {
                        query = query.dropLast(repeatWordDeleteLength(query))
                        DeleteRepeat.WORD
                    } else {
                        query = query.substring(0, query.offsetByCodePoints(query.length, -1))
                        DeleteRepeat.CHARACTER
                    }
                }

                Mode.KEYS -> {
                    val ic = currentInputConnection ?: return DeleteRepeat.STOP
                    input.finishComposing()
                    repeatEditorDelete(ic, word)
                }

                else -> {
                    return DeleteRepeat.STOP
                }
            }
        if (result != DeleteRepeat.STOP) {
            pressDeleteSnapshot = null
            if (mode == Mode.KEYS) markEditorMutated(trackStale = false)
            input.forgetCorrection()
            input.forgetTouchEvidence()
            input.forgetPickedSpace()
            input.forgetSpace()
            lastShift = 0L
            predictionTrail.reset()
            scheduleDeleteRefresh()
        }
        return result
    }

    private fun repeatEditorDelete(
        ic: InputConnection,
        word: Boolean,
    ): DeleteRepeat {
        // Leave password and raw-key editors to native backspace without reading their text.
        val before =
            if (fieldPolicy.password || currentInputEditorInfo?.inputType == InputType.TYPE_NULL) {
                null
            } else {
                if (!ic.getSelectedText(0).isNullOrEmpty()) return DeleteRepeat.STOP
                ic.getTextBeforeCursor(if (word) DELETE_WORD_LOOKBACK else 2, 0)
            }
        if (before != null) {
            if (before.isEmpty()) return DeleteRepeat.STOP
            if (word) {
                // A bounded editor response can start halfway through a surrogate pair.
                val tail = if (before[0].isLowSurrogate()) before.subSequence(1, before.length) else before
                if (tail.isNotEmpty()) {
                    val count = repeatWordDeleteLength(tail.toString())
                    return if (ic.deleteSurroundingText(count, 0)) DeleteRepeat.WORD else DeleteRepeat.STOP
                }
            }
        }
        if (!sendKey(ic, KeyEvent.KEYCODE_DEL)) return DeleteRepeat.STOP
        // If the editor hides its text, don't pause or try to switch into word mode later in this hold.
        return if (before == null || word) DeleteRepeat.CHARACTER_ONLY else DeleteRepeat.CHARACTER
    }

    private fun onKey(key: String) = onKey(key, null)

    private fun onKey(
        key: String,
        touch: TouchSample?,
    ) {
        if (suggestionHandler.hasCallbacks(refreshAfterDeleteRepeat)) {
            suggestionHandler.removeCallbacks(refreshAfterDeleteRepeat)
            updateCapitalization()
        }
        predictionTrail.reset()
        if (mode == Mode.EMOJI_SEARCH || mode == Mode.CLIPBOARD_SEARCH || mode == Mode.CALCULATOR) return onInternalKey(key)
        val ic = currentInputConnection ?: return
        val kv = keyboard ?: return
        val pickedTail = input.beginKey(key, key in setOf(Keys.SHIFT, Keys.SYMBOLS, Keys.MORE_SYMBOLS, Keys.LETTERS, Keys.PAD))
        pressDeleteSnapshot = null
        if (key == Keys.BACKSPACE && input.lastCorrection != null && ic.getSelectedText(0).isNullOrEmpty() &&
            input.undoCorrection() != null
        ) {
            markEditorMutated()
            lastShift = 0L
            invalidateStripPlan()
            updateAuxiliary()
            suggestionHandler.removeCallbacks(refreshSuggestions)
            suggestionHandler.postDelayed(refreshSuggestions, 30L)
            return
        }
        if (key != Keys.SHIFT) input.forgetCorrection()
        if (key in InputController.SEPARATORS) {
            val text =
                when {
                    key == Keys.SPACE -> " "
                    kv.shifted -> key.uppercase(Locale.ROOT)
                    else -> key
                }
            markEditorMutated()
            input.separator(text, key, pickedTail, allowAutoCorrect = !fieldPolicy.password)
            if (key != Keys.SPACE && !kv.capsLocked) kv.shifted = false
            if (!fieldPolicy.password) invalidateStripPlan()
        } else {
            when (key) {
                Keys.SHIFT -> {
                    val now = SystemClock.uptimeMillis()
                    when {
                        kv.capsLocked -> {
                            kv.capsLocked = false
                            kv.shifted = false
                        }

                        lastShift != 0L && now - lastShift <= 350 -> {
                            kv.capsLocked = true
                            kv.shifted = true
                        }

                        else -> {
                            kv.shifted = !kv.shifted
                        }
                    }
                    lastShift = if (kv.capsLocked) 0L else now
                }

                Keys.BACKSPACE -> {
                    pressDeleteSnapshot = null
                    if (fieldPolicy.password) {
                        markEditorMutated(trackStale = false)
                        sendKey(ic, KeyEvent.KEYCODE_DEL)
                    } else {
                        val surrounding = ic.getSurroundingText(DELETE_PRESS_LOOKBACK, 0, 0)
                        val hasSelection =
                            if (surrounding != null) {
                                surrounding.selectionStart != surrounding.selectionEnd
                            } else {
                                !ic.getSelectedText(0).isNullOrEmpty()
                            }
                        if (hasSelection) {
                            markEditorMutated()
                            input.forgetTouchEvidence()
                            input.finishComposing()
                            ic.commitText("", 1)
                        } else {
                            val before =
                                if (surrounding != null && surrounding.selectionStart in 1..surrounding.text.length) {
                                    surrounding.text.subSequence(0, surrounding.selectionStart).toString()
                                } else if (surrounding == null) {
                                    ic.getTextBeforeCursor(DELETE_PRESS_LOOKBACK, 0)?.toString()
                                } else {
                                    null
                                }
                            val caret =
                                if (surrounding != null && surrounding.offset >= 0 && surrounding.selectionStart >= 0) {
                                    surrounding.offset + surrounding.selectionStart
                                } else {
                                    -1
                                }
                            markEditorMutated(trackStale = !before.isNullOrEmpty())
                            val deletedComposing = input.backspaceComposing()
                            val deleted = deletedComposing || sendKey(ic, KeyEvent.KEYCODE_DEL)
                            if (deleted && !deletedComposing) {
                                input.popTouchEvidence()
                            } else if (!deleted) {
                                input.forgetTouchEvidence()
                            }
                            if (deleted && !before.isNullOrEmpty()) {
                                pressDeleteSnapshot = PressDeleteSnapshot(before, caret, deletedComposing)
                            }
                        }
                    }
                }

                Keys.ENTER -> {
                    markEditorMutated(trackStale = false)
                    val info = currentInputEditorInfo
                    val action = info?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
                    val noAction = (info?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0
                    val hasCustomAction = !noAction && !info?.actionLabel.isNullOrBlank()
                    val hasStandardAction = !noAction && !hasCustomAction && action > EditorInfo.IME_ACTION_NONE
                    val insertsNewline = !hasCustomAction && !hasStandardAction
                    val allowEnterAutoCorrect =
                        !fieldPolicy.password && !fieldPolicy.numeric && fieldPolicy.reason == SuggestionPolicy.Reason.AVAILABLE &&
                            (insertsNewline || action == EditorInfo.IME_ACTION_SEND || action == EditorInfo.IME_ACTION_DONE)
                    if (insertsNewline) {
                        if (input.commitBeforeEnter(allowEnterAutoCorrect, separator = "\n") == null) {
                            ic.commitText("\n", 1)
                        }
                    } else {
                        input.commitBeforeEnter(allowEnterAutoCorrect, separator = "")
                        if (hasCustomAction) {
                            if (!ic.performEditorAction(info!!.actionId)) message(R.string.msg_app_ignored_action)
                        } else {
                            if (!ic.performEditorAction(action)) message(R.string.msg_app_ignored_action)
                        }
                    }
                }

                Keys.GLOBE -> {
                    toggleLanguage()
                }

                Keys.SYMBOLS -> {
                    input.finishComposing()
                    kv.layout = Layout.SYMBOLS
                }

                Keys.MORE_SYMBOLS -> {
                    input.finishComposing()
                    kv.layout = Layout.SYMBOLS_MORE
                }

                Keys.PAD -> {
                    input.finishComposing()
                    kv.layout = Layout.NUMPAD
                }

                Keys.LETTERS -> {
                    input.finishComposing()
                    kv.layout = language.layout
                }

                else -> {
                    markEditorMutated()
                    input.character(
                        if (kv.shifted) key.uppercase(Locale.ROOT) else key,
                        key,
                        pickedTail,
                        touch = touch?.takeIf { touchEvidenceAllowed() },
                    )
                    if (!kv.capsLocked) kv.shifted = false
                }
            }
        }
        if (key != Keys.SHIFT) lastShift = 0L
        updateAuxiliary()
        // Re-read once after editors publish an asynchronously committed surrounding-text update.
        suggestionHandler.removeCallbacks(refreshSuggestions)
        suggestionHandler.postDelayed(refreshSuggestions, 30L)
    }

    /** Transient in-memory tap positions are never persisted; disable only in password/numeric or non-letter layouts. */
    private fun touchEvidenceAllowed(): Boolean =
        !fieldPolicy.password && !fieldPolicy.numeric && mode == Mode.KEYS && keyboard?.layout == language.layout

    /** One recording guard for learned words, pairs and correction rejections. */
    private fun learningAllowed(): Boolean =
        settings.learnWords && !historyPaused && fieldPolicy.reason == SuggestionPolicy.Reason.AVAILABLE &&
            keyboard?.layout == language.layout && mode == Mode.KEYS

    private fun lastGraphemeCluster(text: String): String {
        if (text.isEmpty()) return ""
        val iterator =
            android.icu.text.BreakIterator
                .getCharacterInstance()
        iterator.setText(text)
        val end = iterator.last()
        val start = iterator.previous()
        return if (start >= 0 && start < end) {
            text.substring(start, end)
        } else {
            text.substring(text.offsetByCodePoints(text.length, -1))
        }
    }

    /** Slide left from backspace: [steps] whole words get selected so the user sees what release deletes. */
    private fun deleteSwipe(steps: Int) {
        if (fieldPolicy.password) return
        val ic = currentInputConnection ?: return
        if (swipeCursor < 0 && swipeBefore == null) {
            input.finishComposing()
            val snapshot = pressDeleteSnapshot
            pressDeleteSnapshot = null
            val surrounding = ic.getSurroundingText(400, 0, 0)
            var beforeText =
                if (surrounding != null && surrounding.selectionStart in 0..surrounding.text.length) {
                    surrounding.text.subSequence(0, surrounding.selectionStart).toString()
                } else {
                    ic.getTextBeforeCursor(400, 0)?.toString() ?: ""
                }
            var cursor =
                if (surrounding != null && surrounding.offset >= 0 && surrounding.selectionStart >= 0) {
                    surrounding.offset + surrounding.selectionStart
                } else {
                    ic
                        .getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)
                        ?.let { it.startOffset + it.selectionStart } ?: -1
                }
            if (snapshot != null) {
                val restore =
                    when {
                        snapshot.caret >= 0 && cursor >= 0 -> {
                            val deletedLen = snapshot.caret - cursor
                            if (deletedLen in 1..snapshot.before.length) {
                                snapshot.before.substring(snapshot.before.length - deletedLen)
                            } else {
                                null
                            }
                        }

                        !beforeText.endsWith(snapshot.before) -> {
                            if (snapshot.composing) {
                                snapshot.before.substring(snapshot.before.offsetByCodePoints(snapshot.before.length, -1))
                            } else {
                                lastGraphemeCluster(snapshot.before)
                            }
                        }

                        else -> {
                            null
                        }
                    }
                if (!restore.isNullOrEmpty() && ic.commitText(restore, 1)) {
                    markEditorMutated(trackStale = false)
                    beforeText += restore
                    if (cursor >= 0) cursor += restore.length
                }
            }
            swipeBefore = beforeText
            swipeCursor = cursor
        }
        var text = swipeBefore.orEmpty()
        var length = 0
        repeat(steps) {
            val run = wordDeleteLength(text)
            length += run
            text = text.dropLast(run)
        }
        swipeLength = length
        if (swipeCursor >= 0) ic.setSelection((swipeCursor - length).coerceAtLeast(0), swipeCursor)
    }

    private fun deleteSwipeEnd(commit: Boolean) {
        val ic = currentInputConnection
        val cursor = swipeCursor
        val length = swipeLength
        val started = swipeBefore != null
        swipeCursor = -1
        swipeBefore = null
        swipeLength = 0
        if (ic == null || !started) return
        if (commit && length > 0) markEditorMutated()
        when {
            commit && length > 0 && cursor >= 0 -> ic.commitText("", 1)
            commit && length > 0 -> ic.deleteSurroundingText(length, 0)
            cursor >= 0 -> ic.setSelection(cursor, cursor)
        }
        input.forgetCorrection()
        input.forgetSpace()
        updateAuxiliary()
    }

    /** Line breaks get their own repeat tick instead of disappearing with the preceding word. */
    private fun repeatWordDeleteLength(text: String): Int {
        val lineStart = maxOf(text.lastIndexOf('\n'), text.lastIndexOf('\r')) + 1
        if (lineStart < text.length) return wordDeleteLength(text.substring(lineStart))
        return if (text.endsWith("\r\n")) 2 else 1
    }

    /** UTF-16 length of trailing whitespace plus the word (or punctuation/emoji run) before it. */
    private fun wordDeleteLength(text: String): Int {
        val spaces = text.length - text.trimEnd().length
        val rest = text.dropLast(spaces)
        val last = rest.lastOrNull() ?: return spaces
        val run =
            if (StripPlanner.wordChar(last)) {
                rest.takeLastWhile(StripPlanner::wordChar)
            } else {
                rest.takeLastWhile { !StripPlanner.wordChar(it) && !it.isWhitespace() }
            }
        return spaces + run.length
    }

    private fun sendKey(
        ic: InputConnection,
        code: Int,
    ): Boolean {
        val now = SystemClock.uptimeMillis()
        val down = ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        val up = ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
        return down && up
    }

    private fun moveCursor(steps: Int) {
        if (mode != Mode.KEYS) return
        val ic = currentInputConnection ?: return
        val right = steps > 0
        val arrow = if (right) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
        input.finishComposing()
        input.forgetSpace()
        input.reset()
        editToken++
        keyboard?.setNextLetterWeights(emptyMap())
        clearStaleEditorText()
        predictionTrail.reset()
        repeat(kotlin.math.abs(steps).coerceAtMost(MAX_CURSOR_STEPS_PER_EVENT)) {
            if (fieldPolicy.password) {
                // Masked fields use the existing logical guard without fetching extra password text.
                val next = (if (right) ic.getTextAfterCursor(1, 0) else ic.getTextBeforeCursor(1, 0))
                if (next.isNullOrEmpty() || !sendKey(ic, arrow)) return
                return@repeat
            }
            val around = ic.getSurroundingText(1, 1, 0) ?: return
            val start = minOf(around.selectionStart, around.selectionEnd)
            val end = maxOf(around.selectionStart, around.selectionEnd)
            if (start < 0 || end > around.text.length) return
            if (start == end && (start == 0 || end == around.text.length)) {
                if (around.text.isEmpty()) return
                val caret = around.offset.toLong() + start
                if (!canMoveInFromCursorEdge(ic, start == 0, caret.takeIf { around.offset >= 0 }, right)) return
            }
            // The editor owns visual navigation through shaped text, line wraps and bidi runs,
            // including the first visual caret stop when moving inward from a document edge.
            if (!sendKey(ic, arrow)) return
        }
    }

    private fun canMoveInFromCursorEdge(
        ic: InputConnection,
        atStart: Boolean,
        caret: Long?,
        right: Boolean,
    ): Boolean {
        val text =
            (if (atStart) ic.getTextAfterCursor(CURSOR_EDGE_CONTEXT, 0) else ic.getTextBeforeCursor(CURSOR_EDGE_CONTEXT, 0))
                ?: return false
        if (text.isEmpty()) return false
        val newline = if (atStart) text.indexOf('\n') else text.lastIndexOf('\n')
        val paragraphStart = if (atStart) 0 else newline + 1
        val paragraphEnd = if (atStart && newline >= 0) newline else text.length
        val length = paragraphEnd - paragraphStart
        val ltrDefault = TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(text, paragraphStart, length)
        val rtlDefault = TextDirectionHeuristics.FIRSTSTRONG_RTL.isRtl(text, paragraphStart, length)

        // Text before/after is in storage order, not screen order. At the edge, only send
        // an inward arrow. If the paragraph's first strong character could be outside
        // the window, don't risk sending a focus-traversal key.
        if (newline < 0 &&
            if (atStart) {
                text.length >= CURSOR_EDGE_CONTEXT && ltrDefault != rtlDefault
            } else {
                caret?.let { it > text.length } ?: (text.length >= CURSOR_EDGE_CONTEXT)
            }
        ) {
            return false
        }
        val rtl = if (resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL) rtlDefault else ltrDefault
        return right == (atStart != rtl)
    }

    private fun message(res: Int) = Toast.makeText(this, res, Toast.LENGTH_SHORT).show()

    private companion object {
        const val DELETE_REPEAT_REFRESH_MS = 90L
        const val DELETE_WORD_LOOKBACK = 64
        const val DELETE_PRESS_LOOKBACK = 32
        const val CURSOR_EDGE_CONTEXT = 2_048
        const val CURSOR_REFRESH_MS = 16L
        const val STALE_EDIT_WINDOW_MS = 100L
        const val MAX_CURSOR_STEPS_PER_EVENT = 32
    }
}
