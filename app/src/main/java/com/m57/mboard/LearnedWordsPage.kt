package com.m57.mboard

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.util.Locale
import java.util.concurrent.ExecutorService

/** Settings subpage for reviewing, searching, respelling, and deleting learned words per language. */
class LearnedWordsPage(
    private val activity: Activity,
    private val settings: BoardSettings,
    private val ui: BoardUi,
    private val components: SettingsUi,
    private val storeExecutor: ExecutorService,
    initialLanguage: Language,
    private val onLanguageSelected: (Language) -> Unit,
    private val initialQuery: String = "",
    private val onQueryChanged: (String) -> Unit = {},
    private val dialogContext: () -> Context,
    private val showDialog: (AlertDialog, Boolean) -> Unit,
    private val confirm: (String, String, () -> Unit) -> Unit,
    private val toast: (String) -> Unit,
    private val isAlive: () -> Boolean,
) {
    private var selectedLanguage: Language = initialLanguage
    private val tabCounts = HashMap<Language, Int>()
    private val tabButtons = HashMap<Language, Button>()
    private var allEntries: List<UserWords.Entry> = emptyList()
    private var filteredEntries: List<UserWords.Entry> = emptyList()
    private var query = initialQuery.trim()
    private var loading = true
    private var loadToken = 0

    private lateinit var statusView: TextView
    private lateinit var listView: ListView
    private lateinit var adapter: WordAdapter

    fun mount(column: LinearLayout) {
        val tabsRow =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
        Languages.ALL.forEachIndexed { index, lang ->
            val btn =
                ui
                    .button(tabLabel(lang), primary = false) {
                        if (selectedLanguage != lang) {
                            selectedLanguage = lang
                            onLanguageSelected(lang)
                            updateTabs()
                            loadLanguage(lang)
                        }
                    }.apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(ui.dp(Tokens.SPACE_3), ui.dp(Tokens.SPACE_2), ui.dp(Tokens.SPACE_3), ui.dp(Tokens.SPACE_2))
                    }
            tabButtons[lang] = btn
            val lp =
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index > 0) marginStart = ui.dp(Tokens.SPACE_2)
                }
            tabsRow.addView(btn, lp)
        }
        column.addView(
            tabsRow,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = ui.dp(Tokens.SPACE_2)
            },
        )
        updateTabs()

        if (!settings.learnWords) {
            components.add(column, components.note(activity.getString(R.string.learned_words_off_note)))
        }

        val search =
            EditText(activity).apply {
                hint = activity.getString(R.string.learned_words_search_hint)
                contentDescription = activity.getString(R.string.learned_words_search_a11y)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                isSingleLine = true
                textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                minHeight = ui.dp(Tokens.TARGET_MIN)
                textSize = Tokens.TEXT_ROW
                setTextColor(ui.text)
                setHintTextColor(ui.muted)
                setPadding(ui.dp(Tokens.SPACE_4), ui.dp(Tokens.SPACE_2), ui.dp(Tokens.SPACE_4), ui.dp(Tokens.SPACE_2))
                background = ui.shape(ui.surface)
                backgroundTintList = null
                filters = arrayOf(InputFilter.LengthFilter(64))
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                isSaveEnabled = false
                if (initialQuery.isNotEmpty()) {
                    setText(initialQuery)
                    setSelection(length())
                }
                addTextChangedListener(
                    object : TextWatcher {
                        override fun beforeTextChanged(
                            s: CharSequence?,
                            start: Int,
                            count: Int,
                            after: Int,
                        ) = Unit

                        override fun onTextChanged(
                            s: CharSequence?,
                            start: Int,
                            before: Int,
                            count: Int,
                        ) = Unit

                        override fun afterTextChanged(s: Editable?) {
                            val raw = s?.toString().orEmpty()
                            onQueryChanged(raw)
                            query = raw.trim()
                            applyFilter()
                        }
                    },
                )
            }
        components.add(column, search)

        statusView =
            ui.label(activity.getString(R.string.learned_words_loading), Tokens.TEXT_BODY, true).apply {
                setPadding(ui.dp(Tokens.SPACE_1), ui.dp(Tokens.SPACE_4), ui.dp(Tokens.SPACE_1), ui.dp(Tokens.SPACE_2))
            }
        column.addView(
            statusView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )

        adapter = WordAdapter()
        listView =
            ListView(activity).apply {
                this.adapter = this@LearnedWordsPage.adapter
                divider = null
                dividerHeight = 0
                clipToPadding = false
                setPadding(0, ui.dp(Tokens.SPACE_2), 0, ui.dp(Tokens.SPACE_4))
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                visibility = View.GONE
            }
        column.addView(
            listView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        loadLanguage(selectedLanguage)
    }

    private fun tabLabel(language: Language): String {
        val count = tabCounts[language]
        return if (count == null) "${language.label} · …" else "${language.label} · $count"
    }

    private fun updateTabs() {
        for (lang in Languages.ALL) {
            val btn = tabButtons[lang] ?: continue
            val active = lang == selectedLanguage
            btn.text = tabLabel(lang)
            btn.isSelected = active
            btn.setTextColor(if (active) ui.onAccent else ui.text)
            btn.typeface = Typeface.create(if (active) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
            btn.background = ui.ripple(if (active) ui.accent else ui.surface)
        }
    }

    private fun loadLanguage(language: Language) {
        val token = ++loadToken
        loading = true
        allEntries = emptyList()
        filteredEntries = emptyList()
        adapter.notifyDataSetChanged()
        updateEmptyState()

        val app = activity.applicationContext
        storeExecutor.execute {
            val store = UserWords.shared(app)
            val counts = Languages.ALL.associateWith { store.count(it) }
            val entries = store.snapshot(language)
            activity.runOnUiThread {
                if (!isAlive() || token != loadToken) return@runOnUiThread
                tabCounts.clear()
                tabCounts.putAll(counts)
                allEntries = entries
                loading = false
                updateTabs()
                applyFilter()
            }
        }
    }

    private fun applyFilter() {
        val needle = query.lowercase(Locale.ROOT)
        filteredEntries =
            if (needle.isEmpty()) {
                allEntries
            } else {
                allEntries.filter { it.word.lowercase(Locale.ROOT).contains(needle) }
            }
        adapter.notifyDataSetChanged()
        updateEmptyState()
    }

    private fun updateEmptyState() {
        when {
            loading -> {
                statusView.text = activity.getString(R.string.learned_words_loading)
                statusView.visibility = View.VISIBLE
                listView.visibility = View.GONE
            }

            allEntries.isEmpty() -> {
                statusView.text = activity.getString(R.string.learned_words_empty, selectedLanguage.label)
                statusView.visibility = View.VISIBLE
                listView.visibility = View.GONE
            }

            filteredEntries.isEmpty() -> {
                statusView.text = activity.getString(R.string.learned_words_no_match, query)
                statusView.visibility = View.VISIBLE
                listView.visibility = View.GONE
            }

            else -> {
                statusView.visibility = View.GONE
                listView.visibility = View.VISIBLE
            }
        }
    }

    private fun deleteWord(entry: UserWords.Entry) {
        confirm(
            activity.getString(R.string.learned_words_delete_title, entry.word),
            activity.getString(R.string.learned_words_delete_body),
        ) {
            val lang = selectedLanguage
            val app = activity.applicationContext
            storeExecutor.execute {
                val store = UserWords.shared(app)
                val removed = store.remove(entry.word, lang)
                if (removed) store.save()
                activity.runOnUiThread {
                    if (!isAlive()) return@runOnUiThread
                    if (removed) {
                        val currentCount = tabCounts[lang]
                        if (currentCount != null) tabCounts[lang] = (currentCount - 1).coerceAtLeast(0)
                        updateTabs()
                        if (lang == selectedLanguage) {
                            allEntries = allEntries.filterNot { it.word == entry.word }
                            applyFilter()
                        }
                    }
                }
            }
        }
    }

    private fun editWord(entry: UserWords.Entry) {
        val input =
            EditText(activity).apply {
                hint = activity.getString(R.string.learned_words_edit_hint)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                isSingleLine = true
                textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                minHeight = ui.dp(Tokens.TARGET_MIN)
                textSize = Tokens.TEXT_ROW
                setTextColor(ui.text)
                setHintTextColor(ui.muted)
                setPadding(ui.dp(Tokens.SPACE_4), ui.dp(Tokens.SPACE_3), ui.dp(Tokens.SPACE_4), ui.dp(Tokens.SPACE_3))
                background = ui.shape(ui.surface)
                backgroundTintList = null
                filters = arrayOf(InputFilter.LengthFilter(32))
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                isSaveEnabled = false
                setText(entry.word)
                setSelection(0, length())
            }
        val helper =
            ui.label("", Tokens.TEXT_CAPTION).apply {
                setTextColor(ui.danger)
                setPadding(ui.dp(Tokens.SPACE_1), ui.dp(Tokens.SPACE_2), ui.dp(Tokens.SPACE_1), 0)
                visibility = View.GONE
            }
        val body =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ui.dp(Tokens.SPACE_5), ui.dp(Tokens.SPACE_3), ui.dp(Tokens.SPACE_5), ui.dp(Tokens.SPACE_2))
                addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                addView(helper, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }

        val dialog =
            AlertDialog
                .Builder(dialogContext())
                .setTitle(R.string.learned_words_edit_title)
                .setView(body)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_save, null)
                .create()
        showDialog(dialog, false)
        val saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        saveButton?.setOnClickListener {
            val newText = input.text.toString().trim()
            if (newText == entry.word) {
                dialog.dismiss()
                return@setOnClickListener
            }
            saveButton.isEnabled = false
            val lang = selectedLanguage
            val app = activity.applicationContext
            storeExecutor.execute {
                val store = UserWords.shared(app)
                val result = store.rename(entry.word, newText, lang)
                if (result == UserWords.RenameResult.RENAMED || result == UserWords.RenameResult.MERGED) {
                    store.save()
                }
                activity.runOnUiThread {
                    if (!isAlive()) return@runOnUiThread
                    saveButton.isEnabled = true
                    when (result) {
                        UserWords.RenameResult.RENAMED -> {
                            dialog.dismiss()
                            loadLanguage(lang)
                        }

                        UserWords.RenameResult.MERGED -> {
                            dialog.dismiss()
                            toast(activity.getString(R.string.learned_words_merged_toast, newText))
                            loadLanguage(lang)
                        }

                        UserWords.RenameResult.INVALID -> {
                            helper.text = activity.getString(R.string.learned_words_edit_invalid)
                            helper.visibility = View.VISIBLE
                        }

                        UserWords.RenameResult.MISSING -> {
                            dialog.dismiss()
                            toast(activity.getString(R.string.learned_words_missing_toast))
                            loadLanguage(lang)
                        }
                    }
                }
            }
        }
    }

    private class RowHolder(
        val row: LinearLayout,
        val wordView: TextView,
        val captionView: TextView,
        val deleteBtn: ImageButton,
    )

    private inner class WordAdapter : BaseAdapter() {
        override fun getCount(): Int = filteredEntries.size

        override fun getItem(position: Int): UserWords.Entry = filteredEntries[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(
            position: Int,
            convertView: View?,
            parent: ViewGroup,
        ): View {
            val container: FrameLayout
            val holder: RowHolder
            if (convertView == null) {
                val wordView =
                    ui.label("", Tokens.TEXT_ROW).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                    }
                val captionView =
                    ui.label("", Tokens.TEXT_CAPTION, true).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                val textColumn =
                    LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(
                            wordView,
                            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
                        )
                        addView(
                            captionView,
                            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
                        )
                    }
                val deleteBtn =
                    ui.icon(R.drawable.ic_delete, "") {}.apply {
                        isFocusable = false
                        isFocusableInTouchMode = false
                    }
                val row =
                    LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = ui.ripple(ui.surface)
                        setPaddingRelative(ui.dp(Tokens.SPACE_4), ui.dp(Tokens.SPACE_2), ui.dp(Tokens.SPACE_1), ui.dp(Tokens.SPACE_2))
                        addView(textColumn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                        addView(deleteBtn, LinearLayout.LayoutParams(ui.dp(Tokens.TARGET_MIN), ui.dp(Tokens.TARGET_MIN)))
                    }
                container =
                    FrameLayout(activity).apply {
                        setPadding(0, 0, 0, ui.dp(Tokens.SPACE_2))
                        layoutParams =
                            AbsListView.LayoutParams(AbsListView.LayoutParams.MATCH_PARENT, AbsListView.LayoutParams.WRAP_CONTENT)
                        addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
                    }
                holder = RowHolder(row, wordView, captionView, deleteBtn)
                container.tag = holder
            } else {
                container = convertView as FrameLayout
                holder = container.tag as RowHolder
            }

            val entry = filteredEntries[position]
            holder.wordView.text = entry.word
            holder.captionView.text =
                if (entry.trusted) {
                    activity.resources.getQuantityString(R.plurals.learned_words_count, entry.count, entry.count)
                } else {
                    activity.getString(R.string.learned_words_not_suggested)
                }
            holder.deleteBtn.contentDescription = activity.getString(R.string.learned_words_delete_a11y, entry.word)
            holder.row.setOnClickListener { editWord(entry) }
            holder.deleteBtn.setOnClickListener { deleteWord(entry) }
            return container
        }
    }
}
