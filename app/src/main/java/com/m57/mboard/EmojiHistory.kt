package com.m57.mboard

import android.content.Context
import org.json.JSONArray
import org.json.JSONException

/** Small, defensive on-device history store. */
class EmojiHistory(
    context: Context,
) {
    enum class PinResult { PINNED, UNPINNED, LIMIT_REACHED }

    private val prefs = context.getSharedPreferences("emoji_history", Context.MODE_PRIVATE)

    private fun read(
        key: String,
        max: Int,
    ): MutableList<String> =
        try {
            val a = JSONArray(prefs.getString(key, "[]") ?: "[]")
            (0 until a.length())
                .mapNotNull { (a.opt(it) as? String)?.takeIf { text -> text.isNotBlank() && text.length <= MAX_LENGTH } }
                .distinct()
                .take(max)
                .toMutableList()
        } catch (_: JSONException) {
            mutableListOf()
        }

    private fun write(
        key: String,
        values: List<String>,
    ) = prefs.edit().putString(key, JSONArray(values).toString()).apply()

    fun recent(): List<String> = read(KEY_RECENT, MAX_RECENT)

    fun favorites(): List<String> = read(KEY_FAVORITES, MAX_FAVORITES)

    fun pinned(): List<String> = read(KEY_PINNED, MAX_PINNED)

    /** Pinned emoji stay fixed in leading slots (in pinned order); unpinned recents fill the rest. */
    fun sidePanel(): List<String> = mergePinnedAndRecent(pinned(), recent())

    fun record(text: String) {
        if (text.isBlank() || text.length > MAX_LENGTH) return
        write(KEY_RECENT, (listOf(text) + recent()).distinct().take(MAX_RECENT))
    }

    fun toggleFavorite(text: String) {
        if (text.isBlank() || text.length > MAX_LENGTH) return
        val list = favorites()
        if (text in
            list
        ) {
            write(KEY_FAVORITES, list - text)
        } else {
            write(KEY_FAVORITES, (listOf(text) + list).take(MAX_FAVORITES))
        }
    }

    fun isFavorite(text: String): Boolean = text in favorites()

    fun togglePinned(text: String): PinResult? {
        if (text.isBlank() || text.length > MAX_LENGTH) return null
        val list = pinned()
        return when {
            text in list -> {
                write(KEY_PINNED, list - text)
                PinResult.UNPINNED
            }

            list.size >= MAX_PINNED -> {
                PinResult.LIMIT_REACHED
            }

            else -> {
                write(KEY_PINNED, list + text)
                PinResult.PINNED
            }
        }
    }

    fun isPinned(text: String): Boolean = text in pinned()

    fun clearRecent() = prefs.edit().remove(KEY_RECENT).apply()

    fun clearAll() = prefs.edit().clear().apply()

    companion object {
        const val MAX_PINNED = 8
        private const val MAX_RECENT = 40
        private const val MAX_FAVORITES = 60
        private const val MAX_LENGTH = 64
        private const val KEY_RECENT = "recent"
        private const val KEY_FAVORITES = "favorites"
        private const val KEY_PINNED = "pinned"

        /** Pure ordering policy: pinned emoji stay fixed in leading slots; unpinned recents fill the rest. */
        fun mergePinnedAndRecent(
            pinned: List<String>,
            recent: List<String>,
        ): List<String> = (pinned.distinct().take(MAX_PINNED) + recent).distinct()
    }
}
