package com.m57.mboard

import android.content.Context
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

data class Clip(
    val text: String,
    val time: Long,
    val pinned: Boolean,
)

/** On-device history. Expiry removes the stored value too, not just its visible row. */
class ClipStore(
    context: Context,
) {
    private val prefs = context.getSharedPreferences("clips", Context.MODE_PRIVATE)
    private val settings = BoardSettings(context)
    var retentionMs: Long
        get() {
            val fallback = RETENTION_OPTIONS[1].second
            val value =
                try {
                    prefs.getLong(KEY_RETENTION, fallback)
                } catch (_: ClassCastException) {
                    fallback
                }
            return value.takeIf { candidate -> RETENTION_OPTIONS.any { it.second == candidate } } ?: fallback
        }
        set(value) {
            require(RETENTION_OPTIONS.any { it.second == value }) { "Unsupported clipboard retention" }
            // Purge against the old deadline before a longer retention can resurrect expired data.
            purgeExpired()
            prefs.edit().putLong(KEY_RETENTION, value).apply()
            purgeExpired()
        }

    fun all(): List<Clip> = purgeExpired().sortedWith(compareByDescending<Clip> { it.pinned }.thenByDescending { it.time })

    fun add(text: String) {
        // Skip oversized clips intact rather than silently pasting a truncated version later.
        if (!settings.clipboardHistory || text.isBlank() || text.length > MAX_TEXT) return
        val current = purgeExpired()
        val existing = current.firstOrNull { it.text == text }
        val clip = Clip(text, System.currentTimeMillis(), existing?.pinned == true)
        write(listOf(clip) + current.filterNot { it.text == text })
    }

    fun togglePin(text: String): Boolean {
        val current = purgeExpired()
        val clip = current.firstOrNull { it.text == text } ?: return false
        if (!clip.pinned && current.count { it.pinned } >= MAX_PINNED) return false
        write(current.map { if (it.text == text) it.copy(pinned = !it.pinned) else it })
        return true
    }

    fun setPinned(
        texts: Set<String>,
        pinned: Boolean,
    ): Boolean {
        if (texts.isEmpty()) return true
        val current = purgeExpired()
        if (pinned) {
            val currentPinned = current.count { it.pinned }
            val newlyPinned = current.count { !it.pinned && it.text in texts }
            if (currentPinned + newlyPinned > MAX_PINNED) return false
        }
        val updated = current.map { if (it.text in texts) it.copy(pinned = pinned) else it }
        if (updated != current) write(updated)
        return true
    }

    fun restore(clip: Clip): Boolean {
        val current = purgeExpired()
        if (!canRestore(clip, current, System.currentTimeMillis(), retentionMs)) return false
        write(listOf(clip) + current)
        return true
    }

    fun restoreAll(clips: List<Clip>): Boolean {
        if (clips.isEmpty()) return true
        val now = System.currentTimeMillis()
        var running = purgeExpired()
        var restored = 0
        for (clip in clips) {
            if (canRestore(clip, running, now, retentionMs)) {
                running = listOf(clip) + running
                restored++
            }
        }
        if (restored > 0) write(running)
        return restored == clips.size
    }

    fun remove(text: String) = write(purgeExpired().filterNot { it.text == text })

    fun removeAll(texts: Set<String>): List<Clip> {
        if (texts.isEmpty()) return emptyList()
        val current = purgeExpired()
        val removed = current.filter { it.text in texts }
        if (removed.isNotEmpty()) write(current.filterNot { it.text in texts })
        return removed
    }

    fun search(query: String): List<Clip> {
        val terms = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val clips = all()
        if (terms.isEmpty()) return clips
        return clips.filter { clip -> terms.all { term -> clip.text.contains(term, ignoreCase = true) } }
    }

    fun clearUnpinned() = write(purgeExpired().filter { it.pinned })

    fun clearAll() = write(emptyList())

    private fun purgeExpired(): List<Clip> {
        val current = readRaw()
        val now = System.currentTimeMillis()
        val valid = limit(current.filter { it.pinned || retentionMs == FOREVER || now - it.time < retentionMs })
        if (valid != current) write(valid)
        return valid
    }

    private fun readRaw(): List<Clip> {
        val raw = prefs.getString(KEY_CLIPS, "[]") ?: "[]"
        return try {
            val array = JSONArray(raw)
            val values =
                buildList {
                    for (index in 0 until array.length()) {
                        val item = array.optJSONObject(index) ?: continue
                        val text = item.opt("t") as? String ?: continue
                        val time = item.optLong("at", 0L)
                        if (text.isNotBlank() && text.length <= MAX_TEXT && time > 0L) add(Clip(text, time, item.optBoolean("p", false)))
                    }
                }
            if (values.size != array.length()) write(values)
            values
        } catch (_: JSONException) {
            write(emptyList())
            emptyList()
        }
    }

    private fun limit(clips: List<Clip>): List<Clip> {
        val unique =
            clips
                .groupBy { it.text }
                .map { (text, duplicates) ->
                    Clip(text, duplicates.maxOf { it.time }, duplicates.any { it.pinned })
                }.sortedByDescending { it.time }
        return unique.filter { it.pinned }.take(MAX_PINNED) + unique.filterNot { it.pinned }.take(MAX_UNPINNED)
    }

    private fun write(clips: List<Clip>) {
        val array = JSONArray()
        limit(clips).forEach { array.put(JSONObject().put("t", it.text).put("at", it.time).put("p", it.pinned)) }
        prefs.edit().putString(KEY_CLIPS, array.toString()).apply()
    }

    companion object {
        /** Pure production admission policy; restore never alters a rejected current record. */
        fun canRestore(
            clip: Clip,
            current: List<Clip>,
            now: Long,
            retention: Long,
        ): Boolean {
            if (clip.text.isBlank() || clip.text.length > MAX_TEXT ||
                (!clip.pinned && retention != FOREVER && now - clip.time >= retention)
            ) {
                return false
            }
            if (current.any { it.text == clip.text }) return false
            if (clip.pinned && current.count { it.pinned } >= MAX_PINNED) return false
            return true
        }

        private const val KEY_CLIPS = "clips"
        private const val KEY_RETENTION = "retention_ms"
        private const val MAX_UNPINNED = 30
        private const val MAX_PINNED = 30
        private const val MAX_TEXT = 20_000
        const val FOREVER = -1L
        val RETENTION_OPTIONS =
            listOf(
                R.string.retention_5m to 5 * 60_000L,
                R.string.retention_1h to 60 * 60_000L,
                R.string.retention_2h to 2 * 60 * 60_000L,
                R.string.retention_1d to 24 * 60 * 60_000L,
                R.string.retention_forever to FOREVER,
            )
    }
}
