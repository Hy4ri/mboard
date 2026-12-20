package com.m57.mboard

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Paste-first 2-column clipboard browser with Pinned/Recent sections, Manage batch mode, and full-text preview. */
class ClipboardPanel(
    context: Context,
    private val store: ClipStore,
    private val onPaste: (String) -> Unit,
    private val onSearch: () -> Unit,
    private val onOpenSettings: () -> Unit,
) : FrameLayout(context) {
    private val ui = BoardUi(context)
    private val settings = BoardSettings(context)

    private val browseContainer =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.background)
        }
    private val header = ui.panelHeader(context.getString(R.string.clip_panel_title))

    private val statusText =
        ui.label("", Tokens.TEXT_CAPTION, true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
    private val statusSettingsButton =
        ui.button(context.getString(R.string.toolbar_settings)) { onOpenSettings() }.apply {
            val inset = ui.dp(Tokens.SPACE_1)
            background = InsetDrawable(ui.ripple(ui.surface), inset, inset, inset, inset)
        }
    private val statusBanner =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(ui.dp(Tokens.SPACE_3), ui.dp(Tokens.SPACE_1), ui.dp(Tokens.SPACE_2), ui.dp(Tokens.SPACE_1))
            visibility = View.GONE
            addView(statusText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(statusSettingsButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, ui.dp(Tokens.TARGET_MIN)))
        }

    private val list =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(
                ui.dp(Tokens.SPACE_3),
                ui.dp(Tokens.SPACE_1),
                ui.dp(Tokens.SPACE_3),
                ui.dp(Tokens.SPACE_2),
            )
        }
    private val scroller = ScrollView(context).apply { addView(list) }

    private val managePinButton =
        ui.button(context.getString(R.string.clip_action_pin)) { applyManagePin() }
    private val manageDeleteButton =
        ui.button(context.getString(R.string.action_delete)) { applyManageDelete() }
    private val manageBar =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ui.raised)
            setPaddingRelative(ui.dp(Tokens.SPACE_3), ui.dp(Tokens.SPACE_1), ui.dp(Tokens.SPACE_3), ui.dp(Tokens.SPACE_1))
            visibility = View.GONE
            addView(managePinButton, LinearLayout.LayoutParams(0, ui.dp(Tokens.TARGET_MIN), 1f))
            addView(View(context), LinearLayout.LayoutParams(ui.dp(Tokens.SPACE_2), 1))
            addView(manageDeleteButton, LinearLayout.LayoutParams(0, ui.dp(Tokens.TARGET_MIN), 1f))
        }

    private val undoLabel =
        ui.label("", Tokens.TEXT_BODY).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
    private val undoButton =
        ui.button(context.getString(R.string.action_undo)) { restoreDeleted() }.apply {
            setTextColor(ui.accentInk)
            background = ui.ripple(Color.TRANSPARENT)
        }
    private val undoRow =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ui.raised)
            minimumHeight = ui.dp(Tokens.TARGET_MIN)
            setPaddingRelative(ui.dp(Tokens.SPACE_3), ui.dp(Tokens.SPACE_1), ui.dp(Tokens.SPACE_2), ui.dp(Tokens.SPACE_1))
            visibility = View.GONE
            addView(undoLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(undoButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, ui.dp(Tokens.TARGET_MIN)))
        }

    private val searchButton =
        ui.icon(R.drawable.ic_search, context.getString(R.string.clip_search_hint)) {
            if (cachedClips.isNotEmpty()) onSearch()
        }
    private val manageButton =
        ui.icon(R.drawable.ic_checklist, context.getString(R.string.clip_manage)) {
            if (cachedClips.isNotEmpty()) enterManageMode()
        }
    private val clearButton =
        ui.icon(R.drawable.ic_delete_sweep, context.getString(R.string.clip_clear_unpinned_a11y)) {
            onClearTapped()
        }
    private val doneButton =
        ui.button(context.getString(R.string.action_done)) { exitManageMode() }.apply {
            val inset = ui.dp(Tokens.SPACE_1)
            background = InsetDrawable(ui.ripple(ui.surface), inset, inset, inset, inset)
        }

    private val previewContainer =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.background)
            visibility = View.GONE
        }
    private val previewMetaLabel =
        ui.label("", Tokens.TEXT_BODY, true).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            isAccessibilityHeading = true
        }
    private val previewPinButton =
        ui.icon(R.drawable.ic_push_pin, context.getString(R.string.clip_pin)) { togglePreviewPin() }
    private val previewDeleteButton =
        ui.icon(R.drawable.ic_delete, context.getString(R.string.clip_delete)) { deletePreviewClip() }.apply {
            imageTintList = ColorStateList.valueOf(ui.danger)
        }
    private val previewBody =
        ui.label("", Tokens.TEXT_BODY).apply {
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            setPaddingRelative(ui.dp(Tokens.SPACE_4), ui.dp(Tokens.SPACE_2), ui.dp(Tokens.SPACE_4), ui.dp(Tokens.SPACE_3))
        }
    private val previewScroller = ScrollView(context).apply { addView(previewBody) }
    private val previewPasteButton =
        ui.button(context.getString(R.string.toolbar_paste), primary = true) {
            val clip = previewClip ?: return@button
            closePreview()
            onPaste(clip.text)
        }

    private var cachedClips: List<Clip> = emptyList()
    private var managing = false
    private var lastHeaderManaging: Boolean? = null
    private val selectedTexts = LinkedHashSet<String>()
    private var previewClip: Clip? = null
    private var deletedBatch: List<Clip> = emptyList()
    private var confirmingClear = false
    private val unarmRunnable =
        Runnable {
            if (confirmingClear) {
                confirmingClear = false
                updateHeader()
            }
        }
    private val undoDismissRunnable =
        Runnable {
            if (deletedBatch.isNotEmpty()) {
                deletedBatch = emptyList()
                updateUndoRow()
            }
        }

    var historyPaused = false

    init {
        setBackgroundColor(ui.background)
        browseContainer.addView(header, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, ui.dp(Tokens.PANEL_HEADER)))
        browseContainer.addView(statusBanner, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        browseContainer.addView(scroller, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        browseContainer.addView(manageBar, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        browseContainer.addView(undoRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val previewHeader =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = ui.dp(Tokens.PANEL_HEADER)
                setPaddingRelative(ui.dp(Tokens.SPACE_1), 0, ui.dp(Tokens.SPACE_1), 0)
                addView(
                    ui.icon(R.drawable.ic_arrow_back, context.getString(R.string.clip_preview_back)) { closePreview() },
                    LinearLayout.LayoutParams(ui.dp(Tokens.TARGET_MIN), ui.dp(Tokens.TARGET_MIN)),
                )
                addView(
                    previewMetaLabel,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                        marginStart = ui.dp(Tokens.SPACE_1)
                        marginEnd = ui.dp(Tokens.SPACE_1)
                    },
                )
                addView(previewPinButton, LinearLayout.LayoutParams(ui.dp(Tokens.TARGET_MIN), ui.dp(Tokens.TARGET_MIN)))
                addView(View(context), LinearLayout.LayoutParams(ui.dp(Tokens.SPACE_2), 1))
                addView(previewDeleteButton, LinearLayout.LayoutParams(ui.dp(Tokens.TARGET_MIN), ui.dp(Tokens.TARGET_MIN)))
            }
        val previewFooter =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPaddingRelative(ui.dp(Tokens.SPACE_3), ui.dp(Tokens.SPACE_1), ui.dp(Tokens.SPACE_3), ui.dp(Tokens.SPACE_2))
                addView(previewPasteButton, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, ui.dp(Tokens.TARGET_MIN)))
            }
        previewContainer.addView(previewHeader, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, ui.dp(Tokens.PANEL_HEADER)))
        previewContainer.addView(previewScroller, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        previewContainer.addView(previewFooter, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val fill = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        addView(browseContainer, fill)
        addView(previewContainer, LayoutParams(fill))
    }

    fun refresh() = refresh(true)

    /** Closes preview or exits Manage mode before the host closes the clipboard panel. */
    fun handleBack(): Boolean {
        if (previewClip != null) {
            closePreview()
            return true
        }
        if (managing) {
            exitManageMode()
            return true
        }
        return false
    }

    private fun refresh(opening: Boolean) {
        if (opening) {
            confirmingClear = false
            removeCallbacks(unarmRunnable)
            managing = false
            selectedTexts.clear()
            previewClip = null
            previewContainer.visibility = View.GONE
            browseContainer.visibility = View.VISIBLE
        }
        val scroll = scroller.scrollY
        cachedClips = store.all()
        val liveTexts = cachedClips.mapTo(HashSet()) { it.text }
        selectedTexts.retainAll(liveTexts)
        if (cachedClips.isEmpty() && managing) {
            managing = false
            selectedTexts.clear()
        }
        previewClip?.let { current ->
            val updated = cachedClips.firstOrNull { it.text == current.text }
            if (updated == null) {
                closePreview()
            } else {
                previewClip = updated
                renderPreview(updated)
            }
        }
        if (confirmingClear && cachedClips.none { !it.pinned }) {
            confirmingClear = false
            removeCallbacks(unarmRunnable)
        }

        updateHeader()
        updateBanner()
        updateManageBar()
        updateUndoRow()
        rebuildList()
        scroller.post { scroller.scrollTo(0, scroll) }
    }

    private fun onClearTapped() {
        val hasUnpinned = cachedClips.any { !it.pinned }
        if (!hasUnpinned) return
        if (confirmingClear) {
            removeCallbacks(unarmRunnable)
            confirmingClear = false
            clearUndo()
            store.clearUnpinned()
            refresh(false)
        } else {
            confirmingClear = true
            removeCallbacks(unarmRunnable)
            postDelayed(unarmRunnable, CLEAR_ARM_TIMEOUT_MS)
            updateHeader()
        }
    }

    private fun enterManageMode() {
        confirmingClear = false
        removeCallbacks(unarmRunnable)
        managing = true
        selectedTexts.clear()
        updateHeader()
        updateManageBar()
        rebuildList()
    }

    private fun exitManageMode() {
        managing = false
        selectedTexts.clear()
        updateHeader()
        updateManageBar()
        rebuildList()
    }

    private fun applyManagePin() {
        if (selectedTexts.isEmpty()) return
        val selectedClips = cachedClips.filter { it.text in selectedTexts }
        val shouldPin = selectedClips.any { !it.pinned }
        if (!store.setPinned(selectedTexts, shouldPin)) {
            Toast.makeText(context, R.string.clip_pin_limit, Toast.LENGTH_SHORT).show()
            return
        }
        exitManageMode()
        refresh(false)
    }

    private fun applyManageDelete() {
        if (selectedTexts.isEmpty()) return
        val removed = store.removeAll(selectedTexts)
        managing = false
        selectedTexts.clear()
        if (removed.isNotEmpty()) showUndo(removed)
        refresh(false)
    }

    private fun openPreview(clip: Clip) {
        confirmingClear = false
        removeCallbacks(unarmRunnable)
        previewClip = clip
        renderPreview(clip)
        browseContainer.visibility = View.GONE
        previewContainer.visibility = View.VISIBLE
        previewScroller.post { previewScroller.scrollTo(0, 0) }
    }

    private fun closePreview() {
        previewClip = null
        previewContainer.visibility = View.GONE
        browseContainer.visibility = View.VISIBLE
    }

    private fun renderPreview(clip: Clip) {
        val status = if (clip.pinned) context.getString(R.string.clip_badge_pinned) else formatRelativeTime(clip.time)
        val chars = context.resources.getQuantityString(R.plurals.clip_meta_chars, clip.text.length, clip.text.length)
        previewMetaLabel.text = context.getString(R.string.clip_preview_meta, status, chars)
        previewPinButton.setImageResource(if (clip.pinned) R.drawable.ic_push_pin_fill1 else R.drawable.ic_push_pin)
        previewPinButton.imageTintList = ColorStateList.valueOf(if (clip.pinned) ui.accentInk else ui.text)
        val pinDesc = context.getString(if (clip.pinned) R.string.clip_unpin else R.string.clip_pin)
        previewPinButton.contentDescription = pinDesc
        previewPinButton.tooltipText = pinDesc
        previewBody.text = clip.text
    }

    private fun togglePreviewPin() {
        val clip = previewClip ?: return
        if (!store.togglePin(clip.text)) {
            Toast.makeText(context, R.string.clip_pin_limit, Toast.LENGTH_SHORT).show()
            return
        }
        refresh(false)
    }

    private fun deletePreviewClip() {
        val clip = previewClip ?: return
        store.remove(clip.text)
        closePreview()
        showUndo(listOf(clip))
        refresh(false)
    }

    private fun showUndo(removed: List<Clip>) {
        deletedBatch = removed
        removeCallbacks(undoDismissRunnable)
        postDelayed(undoDismissRunnable, UNDO_TIMEOUT_MS)
        updateUndoRow()
    }

    private fun clearUndo() {
        deletedBatch = emptyList()
        removeCallbacks(undoDismissRunnable)
        updateUndoRow()
    }

    private fun restoreDeleted() {
        val batch = deletedBatch
        clearUndo()
        if (batch.isEmpty()) return
        if (!store.restoreAll(batch)) {
            Toast.makeText(context, R.string.clip_restore_failed, Toast.LENGTH_SHORT).show()
        }
        refresh(false)
    }

    private fun updateHeader() {
        val total = cachedClips.size
        val hasClips = total > 0
        val hasUnpinned = cachedClips.any { !it.pinned }
        if (managing) {
            val count = selectedTexts.size
            header.title.text =
                if (count == 0) {
                    context.getString(R.string.clip_select_prompt)
                } else {
                    context.resources.getQuantityString(R.plurals.clip_selected_count, count, count)
                }
            if (lastHeaderManaging != true) {
                header.setActions(listOf(doneButton))
                lastHeaderManaging = true
            }
            return
        }

        header.title.text =
            when {
                confirmingClear -> context.getString(R.string.clip_confirm_clear_prompt)
                hasClips -> context.getString(R.string.clip_header_title_count, total)
                else -> context.getString(R.string.clip_panel_title)
            }
        ui.setEnabledLook(searchButton, hasClips)
        ui.setEnabledLook(manageButton, hasClips)
        ui.setEnabledLook(clearButton, hasUnpinned)

        val dangerOn = Tokens.bestOn(ui.danger)
        clearButton.background = ui.ripple(if (confirmingClear) ui.danger else Color.TRANSPARENT)
        clearButton.imageTintList = ColorStateList.valueOf(if (confirmingClear) dangerOn else ui.text)
        val clearDesc =
            context.getString(
                when {
                    confirmingClear -> R.string.clip_confirm_clear_a11y
                    hasUnpinned -> R.string.clip_clear_unpinned_a11y
                    else -> R.string.clip_nothing_to_clear
                },
            )
        clearButton.contentDescription = clearDesc
        clearButton.tooltipText =
            context.getString(
                when {
                    confirmingClear -> R.string.clip_confirm_clear_prompt
                    hasUnpinned -> R.string.clip_clear_unpinned
                    else -> R.string.clip_nothing_to_clear
                },
            )
        if (lastHeaderManaging != false) {
            header.setActions(listOf(searchButton, manageButton, clearButton))
            lastHeaderManaging = false
        }
    }

    private fun updateBanner() {
        val savingOn = settings.clipboardHistory
        val bannerRes =
            when {
                cachedClips.isEmpty() -> null
                !savingOn -> R.string.clip_banner_saving_off
                historyPaused -> R.string.clip_banner_private_paused
                else -> null
            }
        if (bannerRes != null) {
            statusText.text = context.getString(bannerRes)
            statusSettingsButton.visibility = if (!savingOn) View.VISIBLE else View.GONE
            statusBanner.visibility = View.VISIBLE
        } else {
            statusBanner.visibility = View.GONE
        }
    }

    private fun updateManageBar() {
        if (!managing) {
            manageBar.visibility = View.GONE
            return
        }
        manageBar.visibility = View.VISIBLE
        val hasSelection = selectedTexts.isNotEmpty()
        val selectedClips = cachedClips.filter { it.text in selectedTexts }
        val allPinned = hasSelection && selectedClips.all { it.pinned }
        managePinButton.text = context.getString(if (allPinned) R.string.clip_action_unpin else R.string.clip_action_pin)
        ui.setEnabledLook(managePinButton, hasSelection)
        ui.setEnabledLook(manageDeleteButton, hasSelection)
        manageDeleteButton.setTextColor(if (hasSelection) ui.danger else ui.text)
    }

    private fun updateUndoRow() {
        if (deletedBatch.isEmpty()) {
            undoRow.visibility = View.GONE
            return
        }
        val count = deletedBatch.size
        undoLabel.text = context.resources.getQuantityString(R.plurals.clip_deleted_count, count, count)
        undoRow.visibility = View.VISIBLE
    }

    private fun rebuildList() {
        list.removeAllViews()
        val savingOn = settings.clipboardHistory
        if (cachedClips.isEmpty()) {
            val emptyRes =
                when {
                    !savingOn -> R.string.clip_empty_saving_off
                    historyPaused -> R.string.clip_empty_private_paused
                    else -> R.string.clip_empty_state
                }
            val emptyBox =
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(ui.dp(Tokens.SPACE_3), ui.dp(Tokens.SPACE_5), ui.dp(Tokens.SPACE_3), ui.dp(Tokens.SPACE_4))
                    addView(
                        ui.label(context.getString(emptyRes), Tokens.TEXT_ROW, true).apply {
                            gravity = Gravity.CENTER
                        },
                    )
                    if (!savingOn) {
                        addView(
                            ui.button(context.getString(R.string.toolbar_settings)) { onOpenSettings() },
                            LinearLayout
                                .LayoutParams(
                                    LinearLayout.LayoutParams.WRAP_CONTENT,
                                    ui.dp(Tokens.TARGET_MIN),
                                ).apply { topMargin = ui.dp(Tokens.SPACE_3) },
                        )
                    }
                }
            list.addView(emptyBox, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            return
        }

        val pinned = cachedClips.filter { it.pinned }
        val recent = cachedClips.filterNot { it.pinned }
        if (pinned.isNotEmpty()) {
            list.addView(sectionHeading(R.string.clip_section_pinned, topSpace = Tokens.SPACE_1))
            addGridRows(pinned)
        }
        if (recent.isNotEmpty()) {
            val topSpace = if (pinned.isNotEmpty()) Tokens.SPACE_2 else Tokens.SPACE_1
            list.addView(sectionHeading(R.string.clip_section_recent, topSpace = topSpace))
            addGridRows(recent)
        }
    }

    private fun sectionHeading(
        titleRes: Int,
        topSpace: Int,
    ): TextView =
        ui.label(context.getString(titleRes), Tokens.TEXT_CAPTION, true).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isAccessibilityHeading = true
            setPaddingRelative(ui.dp(Tokens.SPACE_1), ui.dp(topSpace), ui.dp(Tokens.SPACE_1), ui.dp(Tokens.SPACE_1))
        }

    private fun addGridRows(clips: List<Clip>) {
        val gap = ui.dp(Tokens.SPACE_2)
        clips.chunked(2).forEach { pair ->
            val row =
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    isBaselineAligned = false
                }
            val firstParams =
                LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                    marginEnd = gap / 2
                }
            val secondParams =
                LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                    marginStart = gap - gap / 2
                }
            row.addView(bubble(pair[0]), firstParams)
            if (pair.size > 1) {
                row.addView(bubble(pair[1]), secondParams)
            } else {
                row.addView(View(context), secondParams)
            }
            list.addView(
                row,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = gap
                },
            )
        }
    }

    private fun bubble(clip: Clip): LinearLayout {
        val preview = formatPreview(clip.text, PREVIEW_CHARS)
        val checkBadge =
            ImageView(context).apply {
                setImageResource(R.drawable.ic_check)
                imageTintList = ColorStateList.valueOf(ui.accentInk)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                visibility = View.GONE
            }
        val hintText = formatContentHint(clip.text)
        val hintView =
            ui.label(hintText, Tokens.TEXT_CAPTION, true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
        val metaRow =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL or Gravity.END
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                if (hintText.isNotEmpty()) {
                    addView(
                        hintView,
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
                    )
                }
                addView(
                    checkBadge,
                    LinearLayout.LayoutParams(ui.dp(Tokens.ICON_SMALL), ui.dp(Tokens.ICON_SMALL)).apply {
                        marginStart = ui.dp(Tokens.SPACE_1)
                    },
                )
            }

        val bodyView =
            ui.label(preview, Tokens.TEXT_BODY).apply {
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.START or Gravity.TOP
                textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
        val bodyRow =
            if (clip.pinned) {
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                    isBaselineAligned = false
                    addView(bodyView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    addView(
                        ImageView(context).apply {
                            setImageResource(R.drawable.ic_push_pin_fill1)
                            imageTintList = ColorStateList.valueOf(ui.accentInk)
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        },
                        LinearLayout.LayoutParams(ui.dp(Tokens.ICON_BADGE), ui.dp(Tokens.ICON_BADGE)).apply {
                            marginStart = ui.dp(Tokens.SPACE_1)
                            topMargin = ui.dp(Tokens.SPACE_1)
                        },
                    )
                }
            } else {
                bodyView
            }

        val card =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                isClickable = true
                isFocusable = true
                minimumHeight = ui.dp(BUBBLE_MIN_HEIGHT_DP)
                setPaddingRelative(
                    ui.dp(Tokens.SPACE_3),
                    ui.dp(Tokens.SPACE_2),
                    ui.dp(Tokens.SPACE_3),
                    ui.dp(Tokens.SPACE_2),
                )
                addView(
                    bodyRow,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
                )
                addView(
                    View(context),
                    LinearLayout.LayoutParams(0, 0, 1f),
                )
                addView(
                    metaRow,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = ui.dp(Tokens.SPACE_1)
                    },
                )
            }

        fun syncCard() {
            val selected = managing && clip.text in selectedTexts
            card.isSelected = selected
            card.background = cardBackground(clip.pinned, selected)
            checkBadge.visibility = if (selected) View.VISIBLE else View.GONE
            hintView.visibility = if (!selected && hintText.isNotEmpty()) View.VISIBLE else View.GONE
            metaRow.visibility = if (selected || hintText.isNotEmpty()) View.VISIBLE else View.GONE
            val snippet = preview.take(80)
            card.contentDescription =
                if (managing) {
                    context.getString(R.string.clip_select_a11y, snippet)
                } else if (clip.pinned) {
                    context.getString(R.string.clip_paste_pinned_a11y, snippet)
                } else {
                    context.getString(R.string.clip_paste_a11y, snippet)
                }
            card.stateDescription =
                if (managing) {
                    context.getString(if (selected) R.string.clip_state_selected else R.string.clip_state_not_selected)
                } else {
                    null
                }
        }

        syncCard()

        card.setOnClickListener {
            if (managing) {
                if (!selectedTexts.add(clip.text)) selectedTexts.remove(clip.text)
                syncCard()
                updateHeader()
                updateManageBar()
            } else {
                confirmingClear = false
                removeCallbacks(unarmRunnable)
                updateHeader()
                onPaste(clip.text)
            }
        }
        card.setOnLongClickListener {
            if (managing) {
                if (!selectedTexts.add(clip.text)) selectedTexts.remove(clip.text)
                syncCard()
                updateHeader()
                updateManageBar()
            } else {
                openPreview(clip)
            }
            true
        }
        return card
    }

    private fun cardBackground(
        pinned: Boolean,
        selected: Boolean,
    ): RippleDrawable {
        val fill = if (selected || pinned) ui.accentContainer else ui.surface
        val body =
            GradientDrawable().apply {
                setColor(fill)
                cornerRadius = ui.dp(Tokens.RADIUS_CONTROL).toFloat()
                when {
                    selected -> setStroke(ui.dp(Tokens.FOCUS_WIDTH), ui.accentInk)
                    pinned -> setStroke(ui.dp(Tokens.KEY_OUTLINE_WIDTH), ui.mix(ui.accentInk, ui.surface, PIN_STROKE_MIX))
                    ui.needsOutline(ui.surface) -> setStroke(ui.dp(Tokens.KEY_OUTLINE_WIDTH), ui.keyEdge)
                }
            }
        return RippleDrawable(
            ColorStateList.valueOf((ui.accent and 0x00FFFFFF) or (Tokens.RIPPLE_ALPHA shl 24)),
            body,
            ui.shape(Color.WHITE, Tokens.RADIUS_CONTROL),
        )
    }

    private fun formatRelativeTime(timestampMs: Long): String {
        val elapsedMs = (System.currentTimeMillis() - timestampMs).coerceAtLeast(0L)
        val minutes = (elapsedMs / 60_000L).toInt()
        if (minutes < 1) return context.getString(R.string.clip_time_now)
        if (minutes < 60) return context.getString(R.string.clip_time_minutes, minutes)
        val hours = minutes / 60
        if (hours < 24) return context.getString(R.string.clip_time_hours, hours)
        val days = hours / 24
        return context.getString(R.string.clip_time_days, days)
    }

    private fun formatContentHint(text: String): String {
        val trimmed = text.trim()
        if (!trimmed.contains('\n') &&
            (trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) &&
            trimmed.none(Char::isWhitespace)
        ) {
            return context.getString(R.string.clip_badge_url)
        }
        val lines = trimmed.lines().count { it.isNotBlank() }
        if (lines >= 2) {
            return context.resources.getQuantityString(R.plurals.clip_meta_lines, lines, lines)
        }
        if (text.length > PREVIEW_CHARS) {
            return context.resources.getQuantityString(R.plurals.clip_meta_chars, text.length, text.length)
        }
        return ""
    }

    override fun onVisibilityChanged(
        changedView: View,
        visibility: Int,
    ) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) {
            clearUndo()
            confirmingClear = false
            removeCallbacks(unarmRunnable)
            if (managing) {
                managing = false
                selectedTexts.clear()
            }
            if (previewClip != null) closePreview()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(unarmRunnable)
        removeCallbacks(undoDismissRunnable)
    }

    companion object {
        private const val BUBBLE_MIN_HEIGHT_DP = 68
        private const val PREVIEW_CHARS = 120
        private const val CLEAR_ARM_TIMEOUT_MS = 3000L
        private const val UNDO_TIMEOUT_MS = 4000L
        private const val PIN_STROKE_MIX = 0.55f

        /** Collapses leading/blank lines for display only; the raw clip text is always pasted untouched. */
        fun formatPreview(
            text: String,
            maxChars: Int = PREVIEW_CHARS,
            singleLine: Boolean = false,
        ): String {
            val normalized =
                if (singleLine) {
                    text.trim().replace(Regex("\\s+"), " ")
                } else {
                    text
                        .lines()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .joinToString("\n")
                }.ifEmpty { text.trim() }
            if (normalized.length <= maxChars) return normalized
            val end =
                if (maxChars > 0 && Character.isHighSurrogate(normalized[maxChars - 1])) {
                    maxChars - 1
                } else {
                    maxChars
                }
            return normalized.substring(0, end).trimEnd() + "…"
        }
    }
}
